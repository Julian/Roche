package com.grayvines.roche.ui.player

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.data.local.upsertItems
import com.grayvines.roche.playback.AudioBackendListener
import com.grayvines.roche.playback.AudioLoadRequest
import com.grayvines.roche.playback.AudioPlayerBackend
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.cast.CastBridgeCommand
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.ui.shell.MainAction
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PlaybackCastConflictControllerTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `playing episode while Chromecast plays external media opens conflict without starting playback`() =
        runTest {
            withHarness(
                initialCastState =
                    connectedCastState(
                        deviceName = "Bedroom Speaker",
                        remoteMedia =
                            CastRemoteMediaState(
                                contentId = "https://other.example.com/spotify-track.mp3",
                                title = "External Track",
                                subtitle = "Other App",
                                isPlaying = true,
                            ),
                    )
            ) { h ->
                h.controller.execute(
                    MainAction.PlayAudioEntry(entryId = "ep-1", openFullscreen = true)
                )

                assertEquals(1, h.openedConflicts.size)
                val conflict = h.openedConflicts.single()
                assertEquals("Bedroom Speaker", conflict.deviceName)
                assertEquals("ep-1", conflict.requestedEntryId)
                assertEquals("Episode One", conflict.requestedTitle)
                assertTrue(h.backend.loadedRequests.isEmpty())
                assertTrue(h.events.isEmpty())
            }
        }

    @Test
    fun `switching episodes while Roche casts its own current episode does not trigger external conflict`() =
        runTest {
            withHarness(initialCastState = ChromecastUiState()) { h ->
                // Start ep-1 first so Roche owns ep-1 locally & remotely.
                h.controller.execute(
                    MainAction.PlayAudioEntry(entryId = "ep-1", openFullscreen = true)
                )
                assertEquals("ep-1", h.playerController.state.value.currentEntryId)
                h.castState =
                    connectedCastState(
                        deviceName = "Living Room Speaker",
                        remoteMedia =
                            CastRemoteMediaState(
                                contentId = "https://pod.example.com/ep1.mp3",
                                mediaId = "ep-1",
                                title = "Episode One",
                                isPlaying = true,
                            ),
                    )

                // Switching to ep-2 must proceed seamlessly without a bogus conflict dialog.
                h.controller.execute(
                    MainAction.PlayAudioEntry(entryId = "ep-2", openFullscreen = true)
                )

                assertTrue(h.openedConflicts.isEmpty())
                assertEquals("ep-2", h.playerController.state.value.currentEntryId)
                assertEquals(
                    listOf("ep-1", "ep-2"),
                    h.backend.loadedRequests.map { it.metadata?.entryId },
                )
            }
        }

    @Test
    fun `confirmReplaceCastAudio sends FORCE_CAST_HANDOFF for castable episode and skips it for local-only episode`() =
        runTest {
            withHarness(
                initialCastState =
                    connectedCastState(
                        deviceName = "Studio Speaker",
                        remoteMedia =
                            CastRemoteMediaState(
                                contentId = "https://other.example.com/external.mp3",
                                title = "External Show",
                                isPlaying = true,
                            ),
                    )
            ) { h ->
                h.controller.execute(
                    MainAction.ConfirmReplaceCastAudio(entryId = "ep-1", openFullscreen = true)
                )

                assertEquals(1, h.closedConflictCount)
                assertEquals(
                    listOf("cmd:FORCE_CAST_HANDOFF", "load:ep-1"),
                    h.events,
                )
                assertEquals("ep-1", h.playerController.state.value.currentEntryId)

                // Now confirm on a local-only episode (no public remote audio URL):
                // must NOT send FORCE_CAST_HANDOFF and must inform the user.
                h.events.clear()
                h.statusMessages.clear()
                h.controller.execute(
                    MainAction.ConfirmReplaceCastAudio(entryId = "ep-local", openFullscreen = false)
                )

                assertFalse(h.events.contains("cmd:FORCE_CAST_HANDOFF"))
                assertTrue(h.statusMessages.any { it.contains("stored locally") })
            }
        }

    @Test
    fun `confirmPlayAudioLocally detaches and disconnects non-destructively before playback without pausing active local audio`() =
        runTest {
            withHarness(initialCastState = ChromecastUiState()) { h ->
                // Start ep-1 playing locally first (simulating connect-time conflict where user
                // was already listening on phone and then tapped a busy Chromecast).
                h.controller.execute(
                    MainAction.PlayAudioEntry(entryId = "ep-1", openFullscreen = false)
                )
                assertTrue(h.playerController.state.value.isPlaying)
                h.events.clear()
                h.backend.pauseCalls = 0
                h.castState =
                    connectedCastState(
                        deviceName = "Kitchen Speaker",
                        remoteMedia =
                            CastRemoteMediaState(
                                contentId = "https://other.example.com/news.mp3",
                                title = "Morning News",
                                isPlaying = true,
                            ),
                    )

                h.controller.execute(
                    MainAction.ConfirmPlayAudioLocally(entryId = "ep-1", openFullscreen = false)
                )

                assertEquals(1, h.closedConflictCount)
                assertEquals(
                    listOf("cmd:DETACH_TO_LOCAL", "disconnect:false"),
                    h.events,
                )
                assertEquals(0, h.backend.pauseCalls)
                assertTrue(h.playerController.state.value.isPlaying)
                assertTrue(
                    h.statusMessages.any {
                        it.contains("Disconnected from Kitchen Speaker") &&
                            it.contains("continues on device")
                    }
                )

                // Now test ConfirmPlayAudioLocally for a different episode: detach + disconnect
                // MUST happen strictly before loading the new episode.
                h.events.clear()
                h.controller.execute(
                    MainAction.ConfirmPlayAudioLocally(entryId = "ep-2", openFullscreen = true)
                )
                assertEquals(
                    listOf("cmd:DETACH_TO_LOCAL", "disconnect:false", "load:ep-2"),
                    h.events,
                )
                assertEquals("ep-2", h.playerController.state.value.currentEntryId)
            }
        }

    @Test
    fun `playing episode that already matches remote Cast media shows status without forcing handoff`() =
        runTest {
            withHarness(
                initialCastState =
                    connectedCastState(
                        deviceName = "Office Speaker",
                        remoteMedia =
                            CastRemoteMediaState(
                                contentId = "https://pod.example.com/ep1.mp3",
                                mediaId = "ep-1",
                                title = "Episode One",
                                isPlaying = true,
                            ),
                    )
            ) { h ->
                h.controller.execute(
                    MainAction.PlayAudioEntry(entryId = "ep-1", openFullscreen = true)
                )

                assertTrue(h.openedConflicts.isEmpty())
                assertTrue(h.events.isEmpty())
                assertEquals(listOf("Already playing on Office Speaker"), h.statusMessages)
            }
        }

    private suspend fun withHarness(
        initialCastState: ChromecastUiState,
        block: suspend (ConflictTestHarness) -> Unit,
    ) {
        val env =
            TestRocheEnv(
                tempDir,
                prefsFileName = "cast_conflict_${System.nanoTime()}.preferences_pb",
            )
        val playerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            seedEpisodes(env)
            val events = mutableListOf<String>()
            val backend = RecordingAudioBackend(events)
            val playerController = PodcastPlayerController(backend = backend, scope = playerScope)
            val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
            val harness =
                ConflictTestHarness(
                    env = env,
                    playerController = playerController,
                    orchestrator = orchestrator,
                    backend = backend,
                    events = events,
                    initialCastState = initialCastState,
                )
            block(harness)
        } finally {
            playerScope.coroutineContext[Job]?.cancelAndJoin()
            env.close()
        }
    }

    private suspend fun seedEpisodes(env: TestRocheEnv) {
        val dao = env.database.dao()
        dao.upsertFeeds(
            listOf(
                FeedRow(
                    id = "f-pod",
                    title = "Deep Tech",
                    url = "https://pod.example.com/rss.xml",
                    siteUrl = "https://pod.example.com",
                    feedType = "podcast",
                    lastPolled = "2099-01-01T00:00:00Z",
                )
            )
        )
        dao.upsertItems(
            listOf(
                sampleRow(
                    id = "ep-1",
                    title = "Episode One",
                    audioUrl = "https://pod.example.com/ep1.mp3",
                ),
                sampleRow(
                    id = "ep-2",
                    title = "Episode Two",
                    audioUrl = "https://pod.example.com/ep2.mp3",
                ),
                sampleRow(
                    id = "ep-local",
                    title = "Local Memo",
                    audioUrl = "file:///data/local/memo.mp3",
                    url = "file:///data/local/memo.mp3",
                ),
            )
        )
    }

    private fun sampleRow(
        id: String,
        title: String,
        audioUrl: String,
        url: String = "https://pod.example.com/$id",
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = "f-pod",
            feedTitle = "Deep Tech",
            title = title,
            url = url,
            author = "Host",
            summary = "Summary",
            contentText = null,
            contentHtml = null,
            contentType = "audio",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = "2026-06-01T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "10:00",
            audioUrl = audioUrl,
        )

    private fun connectedCastState(
        deviceName: String,
        remoteMedia: CastRemoteMediaState,
    ): ChromecastUiState =
        ChromecastUiState(
            connectedDeviceName = deviceName,
            isConnected = true,
            isAvailable = true,
            remoteMedia = remoteMedia,
        )
}

private data class OpenedConflict(
    val deviceName: String,
    val remoteMedia: CastRemoteMediaState,
    val requestedEntryId: String,
    val requestedTitle: String,
    val openFullscreen: Boolean,
)

private class ConflictTestHarness(
    private val env: TestRocheEnv,
    val playerController: PodcastPlayerController,
    orchestrator: PodcastPlaybackOrchestrator,
    val backend: RecordingAudioBackend,
    val events: MutableList<String>,
    initialCastState: ChromecastUiState,
) {
    var castState: ChromecastUiState = initialCastState
    val openedConflicts = mutableListOf<OpenedConflict>()
    val statusMessages = mutableListOf<String>()
    var closedConflictCount: Int = 0

    val controller =
        PlaybackFeatureController(
            playerController = playerController,
            playbackOrchestrator = orchestrator,
            settingsRepository = env.settings,
            feedsRepository = env.repository.feeds,
            resolveEntryTitle = { entryId -> env.repository.inbox.loadInboxEntry(entryId)?.title },
            resolveEntryRemoteAudioUrl = { entryId ->
                env.repository.inbox.loadInboxEntry(entryId)?.let {
                    env.repository.inbox.resolveRemoteAudioUrl(it)
                }
            },
            castStateProvider = { castState },
            disconnectCastAndAwait = { stopCasting ->
                events.add("disconnect:$stopCasting")
                castState = ChromecastUiState(isAvailable = true)
            },
            callbacks =
                PlaybackHostCallbacks(
                    onOpenFullscreenPlayer = { _, _ -> },
                    onCloseFullscreenPlayer = {},
                    onClearAllModals = {},
                    onClearPlayerModals = {},
                    onCloseReaderForPlayback = {},
                    onShowStatusMessage = { statusMessages.add(it) },
                    onOpenCastAudioConflict = { deviceName, remoteMedia, reqId, reqTitle, full ->
                        openedConflicts.add(
                            OpenedConflict(deviceName, remoteMedia, reqId, reqTitle, full)
                        )
                    },
                    onCloseCastAudioConflict = { closedConflictCount += 1 },
                ),
        )
}

private class RecordingAudioBackend(private val events: MutableList<String>) : AudioPlayerBackend {
    private var listener: AudioBackendListener? = null
    private var positionMs: Long = 0L
    private var durationMs: Long = 600_000L
    val loadedRequests = mutableListOf<AudioLoadRequest>()
    var pauseCalls: Int = 0

    override fun bindListener(listener: AudioBackendListener?) {
        this.listener = listener
    }

    override fun loadAndPlay(request: AudioLoadRequest) {
        loadedRequests.add(request)
        events.add("load:${request.metadata?.entryId}")
        positionMs = request.initialPositionMs
        durationMs = request.fallbackDurationMs
        listener?.onPlayStateChanged(
            isPlaying = request.playWhenReady,
            isBuffering = false,
            positionMs = positionMs,
            durationMs = durationMs,
        )
    }

    override fun play() {
        listener?.onPlayStateChanged(
            isPlaying = true,
            isBuffering = false,
            positionMs = positionMs,
            durationMs = durationMs,
        )
    }

    override fun pause() {
        pauseCalls += 1
        listener?.onPlayStateChanged(
            isPlaying = false,
            isBuffering = false,
            positionMs = positionMs,
            durationMs = durationMs,
        )
    }

    override fun seekTo(positionMs: Long) {
        this.positionMs = positionMs
    }

    override fun setSpeed(speed: Float) = Unit

    override fun currentPositionMs(): Long = positionMs

    override suspend fun sendCastBridgeCommand(command: CastBridgeCommand) {
        events.add("cmd:${command.name}")
    }

    override fun release() = Unit
}
