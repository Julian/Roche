package com.grayvines.roche.media

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.StreamFailureReason
import com.grayvines.roche.data.remote.StreamProgressListener
import com.grayvines.roche.data.remote.StreamToFileResult
import com.grayvines.roche.data.tailnetServerApi
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.AudioBackendListener
import com.grayvines.roche.playback.AudioLoadRequest
import com.grayvines.roche.playback.AudioPlayerBackend
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.isLocalAudioSource
import com.grayvines.roche.ui.components.formatCompactDownloadActionLabel
import com.grayvines.roche.ui.components.formatOfflineDownloadBytesDetail
import com.grayvines.roche.ui.components.formatOfflineDownloadStatusLabel
import com.grayvines.roche.ui.player.PlaybackFeatureController
import com.grayvines.roche.ui.player.PlaybackHostCallbacks
import com.grayvines.roche.ui.shell.MainAction
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PodcastDownloadProgressAndErrorsTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir, "podcast_progress_errors.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `OfflineCacheManager publishes live download progress and clears on completion or cancel`() =
        runTest {
            val dao = env.database.dao()
            val ep = testPodcastRow(id = "ep-progress", audioUrl = "https://cdn.example.com/ep.mp3")
            dao.upsertItem(ep, markDirty = false)

            val midwayReached = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 404, body = "")

                    override suspend fun streamToFileDetailed(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                        onProgress: StreamProgressListener?,
                    ): StreamToFileResult {
                        onProgress?.onProgress(5_000_000L, 10_000_000L)
                        midwayReached.complete(Unit)
                        allowFinish.await()
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeBytes(ByteArray(128) { 7 })
                        onProgress?.onProgress(10_000_000L, 10_000_000L)
                        return StreamToFileResult.Success(128L)
                    }
                }
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 404, body = "") },
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport = transport),
                    cacheDir = File(tempDir, "progress_cache"),
                )

            val downloadJob = async { manager.setOfflineCacheStateDetailed("ep-progress", true) }
            midwayReached.await()
            val live =
                manager.downloadProgressByEntryId.first { map ->
                    map["ep-progress"]?.bytesDownloaded == 5_000_000L
                }
            assertEquals(50, live["ep-progress"]?.percent)
            assertEquals(0.5f, live["ep-progress"]?.fraction)

            allowFinish.complete(Unit)
            val result = downloadJob.await()
            assertTrue(result.isCached)
            assertFalse(result.wasCancelled)
            assertNull(result.failureReason)
            assertTrue(manager.downloadProgressByEntryId.value.isEmpty())

            // Cancelling an in-flight download marks wasCancelled = true and clears progress.
            val epCancel =
                testPodcastRow(id = "ep-cancel", audioUrl = "https://cdn.example.com/cancel.mp3")
            dao.upsertItem(epCancel, markDirty = false)
            val cancelStarted = CompletableDeferred<Unit>()
            val neverFinishes = CompletableDeferred<Unit>()
            val stallingTransport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 404, body = "")

                    override suspend fun streamToFileDetailed(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                        onProgress: StreamProgressListener?,
                    ): StreamToFileResult {
                        onProgress?.onProgress(1_048_576L, 4_194_304L)
                        cancelStarted.complete(Unit)
                        neverFinishes.await()
                        return StreamToFileResult.Failure(StreamFailureReason.UNKNOWN)
                    }
                }
            val cancelManager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 404, body = "") },
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport = stallingTransport),
                    cacheDir = File(tempDir, "cancel_cache"),
                )
            val startedJob = async { cancelManager.setOfflineCacheStateDetailed("ep-cancel", true) }
            cancelStarted.await()
            assertEquals(25, cancelManager.downloadProgressByEntryId.value["ep-cancel"]?.percent)
            val cancelActionResult = cancelManager.setOfflineCacheStateDetailed("ep-cancel", false)
            assertTrue(cancelActionResult.wasCancelled)
            val originalOutcome = startedJob.await()
            assertFalse(originalOutcome.isCached)
            assertTrue(originalOutcome.wasCancelled)
            assertTrue(cancelManager.downloadProgressByEntryId.value.isEmpty())
        }

    @Test
    fun `OfflineCacheManager surfaces specific failure reasons for HTTP redirect and missing audio`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertItem(
                testPodcastRow("ep-403", "https://cdn.example.com/403.mp3"),
                markDirty = false,
            )
            dao.upsertItem(
                testPodcastRow("ep-redir", "https://cdn.example.com/redir.mp3"),
                markDirty = false,
            )
            dao.upsertItem(testPodcastRow("ep-no-audio", null), markDirty = false)

            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 404, body = "")

                    override suspend fun streamToFileDetailed(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                        onProgress: StreamProgressListener?,
                    ): StreamToFileResult =
                        when {
                            request.url.endsWith("/403.mp3") ->
                                StreamToFileResult.Failure(
                                    reason = StreamFailureReason.HTTP_ERROR,
                                    httpStatusCode = 403,
                                )
                            request.url.endsWith("/redir.mp3") ->
                                StreamToFileResult.Failure(StreamFailureReason.TOO_MANY_REDIRECTS)
                            else -> StreamToFileResult.Failure(StreamFailureReason.NETWORK_ERROR)
                        }
                }
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 404, body = "") },
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport = transport),
                    cacheDir = File(tempDir, "errors_cache"),
                )

            val r403 = manager.setOfflineCacheStateDetailed("ep-403", true)
            assertFalse(r403.isCached)
            assertEquals("HTTP 403", r403.failureReason)

            val rRedir = manager.setOfflineCacheStateDetailed("ep-redir", true)
            assertFalse(rRedir.isCached)
            assertEquals("too many redirects", rRedir.failureReason)

            val rMissing = manager.setOfflineCacheStateDetailed("ep-no-audio", true)
            assertFalse(rMissing.isCached)
            assertEquals("no audio URL", rMissing.failureReason)
        }

    @Test
    fun `PodcastPlayerController formats context-aware playback errors without bogus download prompt`() =
        runTest {
            val messages = CopyOnWriteArrayList<String>()
            var downloading = false
            val fakeBackend = RecordingPlaybackBackend()
            val controller =
                PodcastPlayerController(
                    scope = this,
                    backend = fakeBackend,
                    onPlaybackError = { messages.add(it) },
                    isEntryDownloading = { downloading },
                )
            val entry = testAudioEntry("ep-msg")

            // 1. Local downloaded file error must never suggest downloading the episode.
            controller.playEntry(
                entry = entry.copy(isCachedOffline = true),
                sourceUriOrPath =
                    "/data/user/0/com.grayvines.roche/files/offline_media/items/ep-msg/audio_enclosure",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            fakeBackend.emitError("unsupported audio format")
            assertEquals(
                "Playback failed for downloaded episode (unsupported audio format)",
                messages.last(),
            )
            assertFalse(messages.last().contains("download episode", ignoreCase = true))

            // 2. Streaming failure while episode is already downloading must not suggest
            // downloading.
            downloading = true
            controller.playEntry(
                entry = entry,
                sourceUriOrPath = "https://cdn.example.com/ep.mp3",
                speed = 1.0f,
                skipSilenceEnabled = false,
            )
            fakeBackend.emitError("HTTP 503")
            assertEquals("Streaming failed (HTTP 503) — episode is downloading", messages.last())
            assertFalse(messages.last().contains("download episode", ignoreCase = true))

            // 3. Streaming uncached episode suggests download only for transient/unknown errors.
            downloading = false
            fakeBackend.emitError("connection timed out")
            assertEquals(
                "Playback failed (connection timed out) — check connection or download episode",
                messages.last(),
            )
            fakeBackend.emitError("HTTP 503")
            assertEquals(
                "Playback failed (HTTP 503) — check connection or download episode",
                messages.last(),
            )
            // Non-transient streaming errors must not suggest downloading.
            fakeBackend.emitError("HTTP 403")
            assertEquals("Playback failed (HTTP 403)", messages.last())
            fakeBackend.emitError("too many redirects")
            assertEquals("Playback failed (too many redirects)", messages.last())
            fakeBackend.emitError("host blocked")
            assertEquals("Playback failed (host blocked)", messages.last())
            fakeBackend.emitError(null)
            assertEquals(PodcastPlayerController.DEFAULT_PLAYBACK_ERROR_MESSAGE, messages.last())

            // Single-slash and double-slash file URIs are both recognized as local sources.
            assertTrue(isLocalAudioSource("/data/user/0/app/files/ep.mp3"))
            assertTrue(isLocalAudioSource("file:///data/user/0/app/files/ep.mp3"))
            assertTrue(isLocalAudioSource("file:/data/user/0/app/files/ep.mp3"))
            assertFalse(isLocalAudioSource("https://cdn.example.com/ep.mp3"))

            controller.stopAndClear()
        }

    @Test
    fun `OfflineDownloadProgress formatting covers determinate indeterminate and connecting states`() {
        assertEquals("Downloading…", formatOfflineDownloadStatusLabel(null))
        assertEquals("Downloading…", formatCompactDownloadActionLabel(OfflineDownloadProgress()))
        assertNull(formatOfflineDownloadBytesDetail(OfflineDownloadProgress()))
        // Zero downloaded bytes with known total must still display "Downloading…", not "0 B / 10
        // MB".
        val zeroOfTotal = OfflineDownloadProgress(bytesDownloaded = 0L, totalBytes = 10_000_000L)
        assertNull(formatOfflineDownloadBytesDetail(zeroOfTotal))
        assertEquals("Downloading…", formatOfflineDownloadStatusLabel(zeroOfTotal))
        assertEquals("Downloading…", formatCompactDownloadActionLabel(zeroOfTotal))

        val half =
            OfflineDownloadProgress(
                bytesDownloaded = 5L * 1024L * 1024L,
                totalBytes = 10L * 1024L * 1024L,
            )
        assertEquals(50, half.percent)
        assertEquals("5.0 MB / 10.0 MB", formatOfflineDownloadBytesDetail(half))
        assertEquals("Downloading 50% · 5.0 MB / 10.0 MB", formatOfflineDownloadStatusLabel(half))
        assertEquals("Downloading 50%", formatCompactDownloadActionLabel(half))

        val unknownTotal =
            OfflineDownloadProgress(bytesDownloaded = 3L * 1024L * 1024L, totalBytes = null)
        assertNull(unknownTotal.fraction)
        assertNull(unknownTotal.percent)
        assertEquals("3.0 MB", formatOfflineDownloadBytesDetail(unknownTotal))
        assertEquals("Downloading · 3.0 MB", formatOfflineDownloadStatusLabel(unknownTotal))
        assertEquals("Downloading 3.0 MB", formatCompactDownloadActionLabel(unknownTotal))

        // PodcastPlayerState remaining duration handles unknown duration and sub-second ceiling.
        val unknownDuration = PodcastPlayerState(currentEntryId = "ep", durationMs = 0L)
        assertEquals("--:--", unknownDuration.formattedRemainingDuration)
        assertEquals("--:--", unknownDuration.formattedRemaining)

        val subSecondLeft =
            PodcastPlayerState(
                currentEntryId = "ep",
                positionMs = 59_500L,
                durationMs = 60_000L,
                playbackSpeed = 1.0f,
            )
        assertEquals("00:01", subSecondLeft.formattedRemainingDuration)
        assertEquals("-00:01", subSecondLeft.formattedRemaining)
    }

    @Test
    fun `cancelInFlightDownload preserves completed downloads and coalesced callers receive wasCancelled`() =
        runTest {
            val dao = env.database.dao()
            val cacheDir = File(tempDir, "safe_cancel_cache")
            dao.upsertItem(
                testPodcastRow("ep-done", "https://cdn.example.com/done.mp3"),
                markDirty = false,
            )
            dao.upsertItem(
                testPodcastRow("ep-coal", "https://cdn.example.com/coal.mp3"),
                markDirty = false,
            )

            val coalStarted = CompletableDeferred<Unit>()
            val neverFinishes = CompletableDeferred<Unit>()
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 404, body = "")

                    override suspend fun streamToFileDetailed(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                        onProgress: StreamProgressListener?,
                    ): StreamToFileResult =
                        if (request.url.endsWith("/done.mp3")) {
                            targetFile.parentFile?.mkdirs()
                            targetFile.writeBytes(ByteArray(256) { 3 })
                            onProgress?.onProgress(256L, 256L)
                            StreamToFileResult.Success(256L)
                        } else {
                            onProgress?.onProgress(512L, 2048L)
                            coalStarted.complete(Unit)
                            neverFinishes.await()
                            StreamToFileResult.Failure(StreamFailureReason.UNKNOWN)
                        }
                }
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 404, body = "") },
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport = transport),
                    cacheDir = cacheDir,
                )

            // Sweep orphaned .part files before starting a fresh download.
            val itemDir = File(cacheDir, "items/ep-done").apply { mkdirs() }
            val stalePart = File(itemDir, "audio_enclosure.12345.part").apply { writeText("junk") }

            val completed = manager.setOfflineCacheStateDetailed("ep-done", true)
            assertTrue(completed.isCached)
            assertFalse(stalePart.exists())

            // Cancelling an already-completed or idle entry must be a safe no-op.
            assertFalse(manager.cancelInFlightDownload("ep-done"))
            assertFalse(manager.cancelInFlightDownload("ep-nonexistent"))
            assertTrue(dao.getItemStateById("ep-done")?.isCachedOffline == true)
            assertNotNull(resolveCachedAudioFile(cacheDir, "ep-done"))

            // Two callers sharing a single flight both see wasCancelled = true on cancel.
            val firstCaller = async { manager.setOfflineCacheStateDetailed("ep-coal", true) }
            coalStarted.await()
            val secondCaller =
                async(start = CoroutineStart.UNDISPATCHED) {
                    manager.setOfflineCacheStateDetailed("ep-coal", true)
                }
            assertTrue(manager.cancelInFlightDownload("ep-coal"))
            val outcomes = awaitAll(firstCaller, secondCaller)
            assertTrue(outcomes.all { !it.isCached && it.wasCancelled })
            assertTrue(manager.inFlightEntryIds.value.isEmpty())
            assertTrue(manager.downloadProgressByEntryId.value.isEmpty())
        }

    @Test
    fun `OfflineCacheManager tracks concurrent downloads and direct PDF failure reasons`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertItem(
                testPodcastRow("ep-a", "https://cdn.example.com/a.mp3"),
                markDirty = false,
            )
            dao.upsertItem(
                testPodcastRow("ep-b", "https://cdn.example.com/b.mp3"),
                markDirty = false,
            )
            dao.upsertItem(
                testPdfRow("pdf-404", "https://arxiv.org/pdf/2401.00001.pdf"),
                markDirty = false,
            )
            dao.upsertItem(
                testPdfRow("pdf-bad", "https://arxiv.org/pdf/2401.00002.pdf"),
                markDirty = false,
            )

            val bothActive = CompletableDeferred<Unit>()
            val aReady = CompletableDeferred<Unit>()
            val bReady = CompletableDeferred<Unit>()
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 404, body = "")

                    override suspend fun streamToFileDetailed(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                        onProgress: StreamProgressListener?,
                    ): StreamToFileResult =
                        when {
                            request.url.endsWith("/a.mp3") -> {
                                onProgress?.onProgress(2_000L, 10_000L)
                                aReady.complete(Unit)
                                bothActive.await()
                                targetFile.parentFile?.mkdirs()
                                targetFile.writeBytes(ByteArray(64) { 1 })
                                StreamToFileResult.Success(64L)
                            }
                            request.url.endsWith("/b.mp3") -> {
                                onProgress?.onProgress(8_000L, 10_000L)
                                bReady.complete(Unit)
                                bothActive.await()
                                targetFile.parentFile?.mkdirs()
                                targetFile.writeBytes(ByteArray(64) { 2 })
                                StreamToFileResult.Success(64L)
                            }
                            request.url.endsWith("2401.00001.pdf") -> {
                                StreamToFileResult.Failure(
                                    reason = StreamFailureReason.HTTP_ERROR,
                                    httpStatusCode = 404,
                                )
                            }
                            else -> {
                                targetFile.parentFile?.mkdirs()
                                targetFile.writeBytes("NOT-A-PDF-HEADER".toByteArray())
                                StreamToFileResult.Success(16L)
                            }
                        }
                }
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 404, body = "") },
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport = transport),
                    cacheDir = File(tempDir, "concurrent_cache"),
                )

            val jobA = async { manager.setOfflineCacheStateDetailed("ep-a", true) }
            val jobB = async { manager.setOfflineCacheStateDetailed("ep-b", true) }
            aReady.await()
            bReady.await()
            val snapshot =
                manager.downloadProgressByEntryId.first { map ->
                    map["ep-a"]?.percent == 20 && map["ep-b"]?.percent == 80
                }
            assertEquals(setOf("ep-a", "ep-b"), snapshot.keys)
            assertEquals(setOf("ep-a", "ep-b"), manager.inFlightEntryIds.value)
            bothActive.complete(Unit)
            assertTrue(jobA.await().isCached)
            assertTrue(jobB.await().isCached)
            assertTrue(manager.downloadProgressByEntryId.value.isEmpty())

            // Direct PDF failure reasons surface cleanly.
            val pdf404 = manager.setOfflineCacheStateDetailed("pdf-404", true)
            assertFalse(pdf404.isCached)
            assertEquals("HTTP 404", pdf404.failureReason)

            val pdfBad = manager.setOfflineCacheStateDetailed("pdf-bad", true)
            assertFalse(pdfBad.isCached)
            assertEquals("not a valid PDF", pdfBad.failureReason)
        }

    @Test
    fun `PodcastPlaybackOrchestrator switches failed episode to newly downloaded local file on replay`() =
        runTest {
            val cacheDir = File(tempDir, "orchestrator_cache")
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(statusCode = 404, body = "") },
                    cacheDir = cacheDir,
                )
            env.database
                .dao()
                .upsertItem(
                    testPodcastRow("ep-reload", "https://cdn.example.com/reload.mp3"),
                    markDirty = false,
                )
            val backend = RecordingPlaybackBackend()
            val controller = PodcastPlayerController(scope = this, backend = backend)
            val orchestrator =
                PodcastPlaybackOrchestrator(
                    repository = repo,
                    settingsRepository = env.settings,
                )

            // Initial play loads remote URL, then streaming fails.
            assertTrue(orchestrator.playAudioEntry(controller, "ep-reload"))
            assertEquals("https://cdn.example.com/reload.mp3", backend.loadedRequests.last().source)
            backend.emitError("connection timed out")
            assertTrue(controller.isBackendFailed)

            // Episode is now downloaded locally on disk.
            val localFile =
                MediaStorageLayout(cacheDir).audioEnclosureFile("ep-reload", createParent = true)!!
            localFile.writeBytes(ByteArray(128) { 9 })
            env.database.dao().updateItemCachedOffline("ep-reload", true)

            // Replaying the same entry reloads from the local file instead of retrying remote URL.
            assertTrue(orchestrator.playAudioEntry(controller, "ep-reload", toggleIfCurrent = true))
            assertEquals(localFile.absolutePath, backend.loadedRequests.last().source)
            assertFalse(controller.isBackendFailed)
            controller.stopAndClear()
        }

    @Test
    fun `TogglePlayPause switches paused source on download or delete and preserves exact position`() =
        runTest {
            val cacheDir = File(tempDir, "paused_switch_cache")
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(statusCode = 404, body = "") },
                    cacheDir = cacheDir,
                )
            env.settings.update { it.copy(smartRewindEnabled = false) }
            env.database
                .dao()
                .upsertItem(
                    testPodcastRow("ep-paused", "https://cdn.example.com/paused.mp3"),
                    markDirty = false,
                )
            val backend = RecordingPlaybackBackend()
            val controller = PodcastPlayerController(scope = this, backend = backend)
            val orchestrator =
                PodcastPlaybackOrchestrator(
                    repository = repo,
                    settingsRepository = env.settings,
                )
            val feature =
                PlaybackFeatureController(
                    playerController = controller,
                    playbackOrchestrator = orchestrator,
                    settingsRepository = env.settings,
                    feedsRepository = repo.feeds,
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

            // Start streaming, prepare with real DAI duration 60:00 (differs from 48:00 RSS),
            // seek to 59:10 (>98%), and pause without error.
            feature.execute(MainAction.PlayAudioEntry("ep-paused", openFullscreen = false))
            backend.emitPrepared(3_600_000L)
            controller.seekToMs(3_550_000L)
            feature.execute(MainAction.TogglePlayPause)
            assertFalse(controller.state.value.isPlaying)
            assertFalse(controller.isBackendFailed)

            // Download episode while paused, then tap Play (TogglePlayPause).
            val localFile =
                MediaStorageLayout(cacheDir).audioEnclosureFile("ep-paused", createParent = true)!!
            localFile.writeBytes(ByteArray(128) { 4 })
            env.database.dao().updateItemCachedOffline("ep-paused", true)

            feature.execute(MainAction.TogglePlayPause)
            assertEquals(localFile.absolutePath, backend.loadedRequests.last().source)
            assertEquals(3_550_000L, backend.loadedRequests.last().initialPositionMs)
            assertEquals(3_600_000L, backend.loadedRequests.last().fallbackDurationMs)

            // Seek to 0:20 (<1%), pause, delete local file, then resume -> switches back to remote
            // URL without resetting to 0:00.
            backend.emitPrepared(3_600_000L)
            controller.seekToMs(20_000L)
            feature.execute(MainAction.TogglePlayPause)
            localFile.delete()
            env.database.dao().updateItemCachedOffline("ep-paused", false)

            feature.execute(MainAction.TogglePlayPause)
            assertEquals("https://cdn.example.com/paused.mp3", backend.loadedRequests.last().source)
            assertEquals(20_000L, backend.loadedRequests.last().initialPositionMs)
            controller.stopAndClear()
        }

    @Test
    fun `immediate retry after cancel and background scope cancel preserve interactive download`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertItem(
                testPodcastRow("ep-retry", "https://cdn.example.com/retry.mp3"),
                markDirty = false,
            )
            dao.upsertItem(
                testPodcastRow("ep-bg-abort", "https://cdn.example.com/bg.mp3"),
                markDirty = false,
            )

            val retryAttempt = AtomicInteger(0)
            val retry1Started = CompletableDeferred<Unit>()
            val retry1Release = CompletableDeferred<Unit>()
            var staleProgressCallback: StreamProgressListener? = null
            val retry2Midway = CompletableDeferred<Unit>()
            val retry2Finish = CompletableDeferred<Unit>()

            val bgAttempt = AtomicInteger(0)
            val bg1Started = CompletableDeferred<Unit>()
            val bg1Stall = CompletableDeferred<Unit>()

            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 404, body = "")

                    override suspend fun streamToFileDetailed(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                        onProgress: StreamProgressListener?,
                    ): StreamToFileResult =
                        if (request.url.endsWith("/retry.mp3")) {
                            if (retryAttempt.incrementAndGet() == 1) {
                                staleProgressCallback = onProgress
                                onProgress?.onProgress(1_000L, 10_000L)
                                retry1Started.complete(Unit)
                                retry1Release.await()
                                StreamToFileResult.Failure(StreamFailureReason.UNKNOWN)
                            } else {
                                onProgress?.onProgress(7_500L, 10_000L)
                                retry2Midway.complete(Unit)
                                retry2Finish.await()
                                targetFile.parentFile?.mkdirs()
                                targetFile.writeBytes(ByteArray(128) { 5 })
                                StreamToFileResult.Success(128L)
                            }
                        } else {
                            if (bgAttempt.incrementAndGet() == 1) {
                                bg1Started.complete(Unit)
                                bg1Stall.await()
                                StreamToFileResult.Failure(StreamFailureReason.UNKNOWN)
                            } else {
                                targetFile.parentFile?.mkdirs()
                                targetFile.writeBytes(ByteArray(128) { 6 })
                                StreamToFileResult.Success(128L)
                            }
                        }
                }
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 404, body = "") },
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport = transport),
                    cacheDir = File(tempDir, "retry_and_bg_cache"),
                )

            // 1. Cancel flight 1 and immediately start flight 2; stale flight 1 progress must not
            // overwrite flight 2's 75% progress.
            val flight1 = async { manager.setOfflineCacheStateDetailed("ep-retry", true) }
            retry1Started.await()
            assertTrue(manager.cancelInFlightDownload("ep-retry"))
            val flight2 = async { manager.setOfflineCacheStateDetailed("ep-retry", true) }
            retry2Midway.await()
            staleProgressCallback?.onProgress(1_000L, 10_000L)
            assertEquals(75, manager.downloadProgressByEntryId.value["ep-retry"]?.percent)
            retry2Finish.complete(Unit)
            assertTrue(flight2.await().isCached)
            assertTrue(flight1.await().wasCancelled)
            assertTrue(dao.getItemStateById("ep-retry")?.isCachedOffline == true)

            // 2. Background caller 1 is cancelled by its own scope while interactive caller 2 is
            // coalesced -> caller 2 transparently retries and completes the download.
            val bgJob = launch { manager.setOfflineCacheStateDetailed("ep-bg-abort", true) }
            bg1Started.await()
            val interactiveCaller =
                async(start = CoroutineStart.UNDISPATCHED) {
                    manager.setOfflineCacheStateDetailed("ep-bg-abort", true)
                }
            bgJob.cancel()
            val interactiveResult = interactiveCaller.await()
            assertTrue(interactiveResult.isCached)
            assertFalse(interactiveResult.wasCancelled)
        }
}

private class RecordingPlaybackBackend : AudioPlayerBackend {
    private var listener: AudioBackendListener? = null
    val loadedRequests = CopyOnWriteArrayList<AudioLoadRequest>()

    override fun bindListener(listener: AudioBackendListener?) {
        this.listener = listener
    }

    override fun loadAndPlay(request: AudioLoadRequest) {
        loadedRequests.add(request)
    }

    override fun play() = Unit

    override fun pause() = Unit

    override fun seekTo(positionMs: Long) = Unit

    override fun setSpeed(speed: Float) = Unit

    override fun currentPositionMs(): Long = 0L

    override fun release() = Unit

    fun emitPrepared(durationMs: Long) {
        listener?.onPrepared(durationMs)
    }

    fun emitError(detail: String?) {
        listener?.onError(detail)
    }
}

private fun testPdfRow(id: String, url: String): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = null,
        feedTitle = "arXiv",
        title = "Paper $id",
        url = url,
        author = "Author",
        summary = "Abstract",
        contentText = null,
        contentHtml = null,
        contentType = "pdf",
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-06-01T10:00:00Z",
        createdAt = "2026-06-01T10:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
        audioUrl = null,
        entryKind = "paper",
    )

private fun testPodcastRow(id: String, audioUrl: String?): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = null,
        feedTitle = "Search Engine",
        title = "Airport Luggage",
        url = "https://www.searchengine.show/$id",
        author = "PJ Vogt",
        summary = "Episode summary",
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
        duration = "48:00",
        audioUrl = audioUrl,
        entryKind = "podcast_episode",
    )

private fun testAudioEntry(id: String): InboxEntry =
    InboxEntry(
        id = id,
        feedId = "f-pod",
        feedTitle = "Search Engine",
        title = "Airport Luggage",
        url = "https://www.searchengine.show/$id",
        author = "PJ Vogt",
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = ContentType.AUDIO,
        status = ItemStatus.UNREAD,
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-06-01T10:00:00Z",
        createdAt = "2026-06-01T10:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = "48:00",
        audioUrl = "https://cdn.example.com/ep.mp3",
        tags = emptyList(),
    )
