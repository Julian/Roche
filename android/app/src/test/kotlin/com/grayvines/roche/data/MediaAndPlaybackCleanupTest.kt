package com.grayvines.roche.data

import androidx.media3.common.Player
import com.google.common.util.concurrent.Futures
import com.grayvines.roche.core.hasPdfMagicHeader
import com.grayvines.roche.core.isNonThumbnailUrl
import com.grayvines.roche.data.feeds.writeSharedPdfToItemDir
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.isAllowedImageContentType
import com.grayvines.roche.data.remote.looksLikeMarkupPayload
import com.grayvines.roche.media.ITEMS_SUBDIR
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.PdfDocumentSession
import com.grayvines.roche.media.PdfPageBackend
import com.grayvines.roche.media.RenderedPage
import com.grayvines.roche.media.resolveCachedAudioFile
import com.grayvines.roche.model.VolumeBoost
import com.grayvines.roche.playback.AudioBackendListener
import com.grayvines.roche.playback.AudioLoadRequest
import com.grayvines.roche.playback.AudioPlayerBackend
import com.grayvines.roche.playback.Media3AudioBackend
import com.grayvines.roche.playback.Media3SessionClient
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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

class MediaAndPlaybackCleanupTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir)
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `OfflineCacheManager coalesces concurrent enable calls into a single download flight`() =
        runTest {
            val cacheRoot = File(tempDir, "offline_coalesce")
            val streamStarted = CompletableDeferred<Unit>()
            val releaseStream = CompletableDeferred<Unit>()
            val streamCalls = AtomicInteger(0)
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 200, body = "{}")

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        streamCalls.incrementAndGet()
                        streamStarted.complete(Unit)
                        releaseStream.await()
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeBytes(ByteArray(128) { 7 })
                        return true
                    }
                }
            val manager =
                OfflineCacheManager(
                    dao = env.database.dao(),
                    serverApi = tailnetServerApi(transport),
                    publicWebFetcher = PublicWebFetcher(transport),
                    settings = env.settings,
                    cacheDir = cacheRoot,
                    writeLock = env.database.writeLock,
                )
            env.database.dao().upsertItem(audioTestItem("ep-coalesce"))

            val first = async { manager.setOfflineCacheState("ep-coalesce", enabled = true) }
            streamStarted.await()
            val second = async { manager.setOfflineCacheState("ep-coalesce", enabled = true) }
            releaseStream.complete(Unit)

            val results = awaitAll(first, second)
            assertEquals(listOf(true, true), results)
            assertEquals(1, streamCalls.get())
            assertNotNull(resolveCachedAudioFile(cacheRoot, "ep-coalesce"))
            assertTrue(env.database.dao().getItemStateById("ep-coalesce")?.isCachedOffline == true)
            assertTrue(manager.inFlightEntryIds.value.isEmpty())
        }

    @Test
    fun `OfflineCacheManager disable cancels active flight and cleans up files`() = runTest {
        val cacheRoot = File(tempDir, "offline_cancel")
        val streamStarted = CompletableDeferred<Unit>()
        val releaseStream = CompletableDeferred<Unit>()
        val transport =
            object : HttpTransport {
                override suspend fun execute(request: HttpRequest): HttpResponse =
                    HttpResponse(statusCode = 200, body = "{}")

                override suspend fun streamToFile(
                    request: HttpRequest,
                    targetFile: File,
                    maxBytes: Long,
                ): Boolean {
                    streamStarted.complete(Unit)
                    releaseStream.await()
                    targetFile.parentFile?.mkdirs()
                    targetFile.writeBytes(ByteArray(64) { 3 })
                    return true
                }
            }
        val manager =
            OfflineCacheManager(
                dao = env.database.dao(),
                serverApi = tailnetServerApi(transport),
                publicWebFetcher = PublicWebFetcher(transport),
                settings = env.settings,
                cacheDir = cacheRoot,
                writeLock = env.database.writeLock,
            )
        env.database.dao().upsertItem(audioTestItem("ep-cancel"))

        val enableJob = async { manager.setOfflineCacheState("ep-cancel", enabled = true) }
        streamStarted.await()
        // Notice releaseStream is never completed: disable must cancel the in-flight stream
        // immediately rather than deadlocking waiting for the blocked network read.
        assertFalse(manager.setOfflineCacheState("ep-cancel", enabled = false))
        assertFalse(enableJob.await())
        assertNull(resolveCachedAudioFile(cacheRoot, "ep-cancel"))
        assertFalse(env.database.dao().getItemStateById("ep-cancel")?.isCachedOffline == true)
    }

    @Test
    fun `PublicWebFetcher image MIME check, unified PDF magic, emoji URLs, and layout work`() =
        runTest {
            assertTrue(isAllowedImageContentType(null))
            assertTrue(isAllowedImageContentType("image/webp; charset=binary"))
            assertFalse(isAllowedImageContentType("text/html; charset=utf-8"))
            assertFalse(isAllowedImageContentType("image/svg+xml"))
            assertTrue(looksLikeMarkupPayload("  <!DOCTYPE html><html>".toByteArray()))
            assertTrue(looksLikeMarkupPayload("<svg xmlns='x'>".toByteArray()))
            assertFalse(looksLikeMarkupPayload(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))

            val htmlFetcher = PublicWebFetcher {
                HttpResponse(
                    statusCode = 200,
                    body = "<html>error</html>",
                    headers = mapOf("Content-Type" to "text/html"),
                    bodyBytes = "<html>error</html>".toByteArray(),
                )
            }

            val leadingJunkPdf = ByteArray(16) { 0x20 }
            "%PDF-".toByteArray().copyInto(leadingJunkPdf, destinationOffset = 8)
            assertFalse(hasPdfMagicHeader(leadingJunkPdf))
            assertFalse(hasPdfMagicHeader(leadingJunkPdf, length = Int.MIN_VALUE))
            assertTrue(hasPdfMagicHeader(leadingJunkPdf, maxLeadingOffset = 32))
            assertTrue(isNonThumbnailUrl("https://s.w.org/images/core/emoji/15/72x72/1f600.png"))

            val bomHtml =
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                    "<!DOCTYPE html><html>err</html>".toByteArray()
            assertTrue(looksLikeMarkupPayload(bomHtml))
            val stagedBomTarget = File(tempDir, "staged_bom.img")
            val bomFetcher = PublicWebFetcher {
                HttpResponse(statusCode = 200, body = "", bodyBytes = bomHtml)
            }
            assertFalse(bomFetcher.streamImageToFile("https://example.com/a.png", stagedBomTarget))
            assertFalse(stagedBomTarget.exists())

            val stagedHtmlTarget = File(tempDir, "staged_html.img")
            assertFalse(
                htmlFetcher.streamImageToFile("https://example.com/b.png", stagedHtmlTarget)
            )
            assertFalse(stagedHtmlTarget.exists())

            val traversalRoot = File(tempDir, "shared_pdf_traversal")
            assertFalse(
                writeSharedPdfToItemDir(
                    rootDir = traversalRoot,
                    itemId = "../escape",
                    stream = ByteArrayInputStream("%PDF-1.7\n".toByteArray()),
                )
            )
            assertFalse(File(traversalRoot, ITEMS_SUBDIR).exists())

            val layout = MediaStorageLayout(File(tempDir, "layout_root"))
            assertNull(layout.strictItemDir("../escape"))
            assertNotNull(layout.audioEnclosureFile("ep-1", createParent = true))
            assertEquals(1, layout.allowedAudioDirs().size)
        }

    @Test
    fun `OfflineCacheManager external evictCachedItemFiles cancels active download flight`() =
        runTest {
            val cacheRoot = File(tempDir, "offline_evict_cancel")
            val streamStarted = CompletableDeferred<Unit>()
            val releaseStream = CompletableDeferred<Unit>()
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 200, body = "{}")

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        streamStarted.complete(Unit)
                        releaseStream.await()
                        return true
                    }
                }
            val manager =
                OfflineCacheManager(
                    dao = env.database.dao(),
                    serverApi = tailnetServerApi(transport),
                    publicWebFetcher = PublicWebFetcher(transport),
                    settings = env.settings,
                    cacheDir = cacheRoot,
                    writeLock = env.database.writeLock,
                )
            env.database.dao().upsertItem(audioTestItem("ep-evict"))

            val enableJob = async { manager.setOfflineCacheState("ep-evict", enabled = true) }
            streamStarted.await()
            manager.evictCachedItemFiles("ep-evict")
            assertFalse(enableJob.await())
            assertNull(resolveCachedAudioFile(cacheRoot, "ep-evict"))
            assertTrue(manager.inFlightEntryIds.value.isEmpty())
        }

    @Test
    fun `PdfDocumentSession close closes backend cleanly without external scope`() {
        val closedCount = AtomicInteger(0)
        val backend =
            object : PdfPageBackend<String> {
                override val totalPageCount: Int = 1

                override fun renderPage(
                    pageIndex: Int,
                    widthPx: Int,
                    maxHeightPx: Int,
                ): RenderedPage<String> = RenderedPage("p", 1f)

                override fun close() {
                    closedCount.incrementAndGet()
                }
            }
        val session = PdfDocumentSession(backend = backend)
        session.close()
        val deadline = System.currentTimeMillis() + 2_000L
        while (closedCount.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertEquals(1, closedCount.get())
    }

    @Test
    fun `PodcastPlaybackOrchestrator stays fresh after prewarm without full snapshot loads`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "pod-feed-1",
                    title = "Tech Pod",
                    url = "https://example.com/pod.xml",
                    siteUrl = "https://example.com",
                    feedType = "podcast",
                    lastPolled = null,
                    customPlaybackSpeed = 1.75f,
                )
            )
            dao.upsertItem(audioTestItem("ep-1", feedId = "pod-feed-1"))
            env.repository.prewarmColdStart()

            // Mutate DB directly after prewarm so playback must always read fresh SQLite rows.
            env.repository.feeds.setFeedPlaybackSpeed("pod-feed-1", null)
            env.repository.inbox.updateReadProgress("ep-1", progress = 0.5, syncRemote = false)
            dao.upsertItem(audioTestItem("ep-2", feedId = null))
            env.repository.audioQueue.enqueue("ep-1")
            env.repository.audioQueue.enqueue("ep-2")
            env.settings.update { it.copy(defaultPlaybackSpeed = 1.25f) }

            val backend = CountingAudioBackend()
            val controller = PodcastPlayerController(scope = backgroundScope, backend = backend)
            val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)

            assertTrue(orchestrator.playAudioEntry(controller, "ep-1"))
            assertEquals(1.25f, controller.state.value.playbackSpeed)
            assertEquals(900_000L, controller.state.value.positionMs)
            assertTrue(controller.state.value.hasNextQueuedAudio)

            orchestrator.performSetPlaybackSpeed(controller, 2.0f, applyToCurrentPodcast = true)
            assertEquals(
                2.0f,
                env.repository.feeds.loadFeedPlaybackTarget("pod-feed-1")?.customPlaybackSpeed,
            )

            // Removing the feed source makes speed updates fall back to defaultPlaybackSpeed.
            dao.deleteFeedSourceById("pod-feed-1")
            orchestrator.performSetPlaybackSpeed(controller, 1.5f, applyToCurrentPodcast = true)
            assertEquals(1.5f, env.settings.settings.first().defaultPlaybackSpeed)

            assertTrue(orchestrator.performSkipToNextQueuedAudio(controller))
            assertEquals("ep-2", controller.state.value.currentEntryId)

            val releasesBefore = backend.releaseCalls.get()
            controller.clearStateAfterExternalStop()
            assertNull(controller.state.value.currentEntryId)
            assertEquals(releasesBefore, backend.releaseCalls.get())
            assertEquals(1, backend.detachCalls.get())
        }

    @Test
    fun `syncPlayerFromLatestSettings and syncActivePlayerQueueState preserve per-feed overrides`() =
        runTest {
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "pod-override",
                    title = "Override Pod",
                    url = "https://example.com/override.xml",
                    siteUrl = "https://example.com",
                    feedType = "podcast",
                    lastPolled = null,
                    skipSilence = true,
                    volumeBoost = VolumeBoost.HEAVY_BOOST.wireValue,
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "pod-follow-global",
                    title = "Follow Global Pod",
                    url = "https://example.com/global.xml",
                    siteUrl = "https://example.com",
                    feedType = "podcast",
                    lastPolled = null,
                    skipSilence = null,
                    volumeBoost = null,
                )
            )
            // Archived episode: playAudioEntry does NOT enqueue it, exercising non-queued playback.
            dao.upsertItem(
                audioTestItem("ep-override-archived", feedId = "pod-override")
                    .copy(status = "archived", inboxState = "dismissed")
            )
            dao.upsertItem(audioTestItem("ep-queued-other", feedId = "pod-follow-global"))
            env.repository.audioQueue.enqueue("ep-queued-other")
            env.settings.update {
                it.copy(
                    skipSilenceEnabled = false,
                    defaultVolumeBoost = VolumeBoost.OFF,
                    smartRewindEnabled = false,
                )
            }
            env.settings.prewarm()

            val backend = CountingAudioBackend()
            val controller = PodcastPlayerController(scope = backgroundScope, backend = backend)
            val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)

            assertTrue(orchestrator.playAudioEntry(controller, "ep-override-archived"))
            assertTrue(controller.state.value.skipSilenceEnabled)
            assertEquals(VolumeBoost.HEAVY_BOOST, controller.state.value.volumeBoost)

            // 1. Cold cache (latestPlaybackAudio == null): config-change / settings sync with null
            // fallbacks must NOT clobber per-feed skipSilence or volumeBoost overrides.
            assertNull(env.repository.domainStreams.latestPlaybackAudio)
            orchestrator.syncPlayerFromLatestSettings(
                playerController = controller,
                fallbackSmartRewind = true,
                fallbackSkipSilence = false,
                fallbackVolumeBoost = VolumeBoost.LIGHT_BOOST,
            )
            assertTrue(controller.state.value.skipSilenceEnabled)
            assertEquals(VolumeBoost.HEAVY_BOOST, controller.state.value.volumeBoost)

            // 2. Queue sync while active episode is NOT in the queue and cache is cold preserves
            // overrides and still updates hasNextQueuedAudio.
            orchestrator.syncActivePlayerQueueState(controller)
            assertTrue(controller.state.value.hasNextQueuedAudio)
            assertTrue(controller.state.value.skipSilenceEnabled)
            assertEquals(VolumeBoost.HEAVY_BOOST, controller.state.value.volumeBoost)

            // 3. Warm cache (latestPlaybackAudio populated): sync with null fallbacks and queue
            // sync continue resolving the active feed override from latestPlaybackAudio.
            env.repository.domainStreams.playbackAudio(flowOf("ep-override-archived")).first()
            assertNotNull(env.repository.domainStreams.latestPlaybackAudio)
            orchestrator.syncPlayerFromLatestSettings(controller)
            orchestrator.syncActivePlayerQueueState(controller)
            assertTrue(controller.state.value.skipSilenceEnabled)
            assertEquals(VolumeBoost.HEAVY_BOOST, controller.state.value.volumeBoost)

            // 4. For a feed following global defaults, toggling global settings updates effective
            // playback settings once latestPlaybackAudio is warm.
            assertTrue(orchestrator.playAudioEntry(controller, "ep-queued-other"))
            env.repository.domainStreams.playbackAudio(flowOf("ep-queued-other")).first()
            env.settings.update {
                it.copy(skipSilenceEnabled = true, defaultVolumeBoost = VolumeBoost.MEDIUM_BOOST)
            }
            orchestrator.syncPlayerFromLatestSettings(controller)
            assertTrue(controller.state.value.skipSilenceEnabled)
            assertEquals(VolumeBoost.MEDIUM_BOOST, controller.state.value.volumeBoost)
        }

    @Test
    fun `Media3AudioBackend detachAfterExternalStop clears state without stop IPC`() = runTest {
        val client = SimpleMedia3SessionClient()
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
                callbackExecutor = Executor(Runnable::run),
            )
        val controller = PodcastPlayerController(scope = backgroundScope, backend = backend)
        env.database.dao().upsertItem(audioTestItem("ep-detach"))
        val entry = checkNotNull(env.repository.inbox.loadInboxEntry("ep-detach"))

        controller.playEntry(entry, "https://cdn.example.com/ep-detach.mp3", 1.0f, false)
        assertTrue(backend.activeLoadId != 0L)
        assertNotNull(backend.lastLoadRequest)
        assertNotNull(backend.connectedClient)

        controller.clearStateAfterExternalStop()
        assertNull(controller.state.value.currentEntryId)
        assertEquals(0L, backend.activeLoadId)
        assertNull(backend.lastLoadRequest)
        assertFalse(backend.desiredPlayWhenReady)
        assertNull(backend.connectedClient)
        assertEquals(1, client.disconnectCalls.get())
        assertEquals(0, client.stopAndReleaseCalls.get())
    }
}

private class SimpleMedia3SessionClient : Media3SessionClient {
    val disconnectCalls = AtomicInteger(0)
    val stopAndReleaseCalls = AtomicInteger(0)

    override val player: Player =
        Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) {
            proxy,
            method,
            args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "SimpleFakePlayer"
                else -> defaultStubValue(method.returnType)
            }
        } as Player

    override fun sendSkipSilence(enabled: Boolean) = Unit

    override fun sendHasNextQueued(hasNext: Boolean) = Unit

    override fun sendStopAndRelease() {
        stopAndReleaseCalls.incrementAndGet()
    }

    override fun disconnect() {
        disconnectCalls.incrementAndGet()
    }
}

private fun defaultStubValue(type: Class<*>): Any? =
    when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        else -> null
    }

private class CountingAudioBackend : AudioPlayerBackend {
    val releaseCalls = AtomicInteger(0)
    val detachCalls = AtomicInteger(0)
    private var listener: AudioBackendListener? = null

    override fun bindListener(listener: AudioBackendListener?) {
        this.listener = listener
    }

    override fun loadAndPlay(request: AudioLoadRequest) {
        listener?.onPrepared(request.fallbackDurationMs)
    }

    override fun play() = Unit

    override fun pause() = Unit

    override fun seekTo(positionMs: Long) = Unit

    override fun setSpeed(speed: Float) = Unit

    override fun currentPositionMs(): Long = 0L

    override fun durationMs(): Long = 60_000L

    override fun isPlaying(): Boolean = true

    override fun release() {
        releaseCalls.incrementAndGet()
    }

    override fun detachAfterExternalStop() {
        detachCalls.incrementAndGet()
    }
}

private fun audioTestItem(id: String, feedId: String? = null): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = feedId,
        feedTitle = "Podcast",
        title = "Episode $id",
        url = "https://example.com/$id",
        author = "Host",
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = "audio",
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-01-01T00:00:00Z",
        createdAt = "2026-01-01T00:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = "30:00",
        audioUrl = "https://cdn.example.com/$id.mp3",
        inboxState = "unread",
        entryKind = "podcast_episode",
    )
