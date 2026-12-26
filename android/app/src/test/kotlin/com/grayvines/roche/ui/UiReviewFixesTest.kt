package com.grayvines.roche.ui

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import com.grayvines.roche.data.ReaderItemContent
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PublicPinnedDns
import com.grayvines.roche.data.tailnetServerApi
import com.grayvines.roche.media.FAILED_RETRY_COOLDOWN_MS
import com.grayvines.roche.media.ImageCooldownException
import com.grayvines.roche.media.ImageFailureTracker
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.RocheImageSourcePipeline
import com.grayvines.roche.media.normalizeFaviconCandidates
import com.grayvines.roche.media.openSessionCancellably
import com.grayvines.roche.media.resolveImageModel
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.AUDIO_HTTP_CONNECT_TIMEOUT_MS
import com.grayvines.roche.playback.AUDIO_HTTP_READ_TIMEOUT_MS
import com.grayvines.roche.playback.AudioPlaybackMetadata
import com.grayvines.roche.playback.ROCHE_AUDIO_USER_AGENT
import com.grayvines.roche.playback.buildMedia3Metadata
import com.grayvines.roche.playback.createAudioOkHttpClient
import com.grayvines.roche.playback.parseChaptersFromEpisodeNotes
import com.grayvines.roche.reader.ArticleBlock
import com.grayvines.roche.reader.parseHtmlArticleDocument
import com.grayvines.roche.ui.player.computeSliderThumbCenterX
import com.grayvines.roche.ui.reader.ReaderFeatureModel
import com.grayvines.roche.ui.reader.ReaderFeatureState
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.reader.resolveActivePlayerEntry
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScrollStateHolder
import com.grayvines.roche.ui.shell.RocheNavController
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SEARCH_SCROLL_STATE_KEY
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.dispatchNavigationTransition
import com.grayvines.roche.ui.shell.reduceUiAction
import com.grayvines.roche.ui.shell.scopeOriginTab
import com.grayvines.roche.ui.shell.selectedFeedId
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@androidx.annotation.OptIn(UnstableApi::class)
class UiReviewFixesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `Audio OkHttpDataSource factory uses hardened public client and preserves Range headers across redirects`() {
        val audioClient = createAudioOkHttpClient()
        assertEquals(Proxy.NO_PROXY, audioClient.proxy)
        assertFalse(audioClient.followRedirects)
        assertFalse(audioClient.followSslRedirects)
        assertTrue(audioClient.dns is PublicPinnedDns)
        assertEquals(AUDIO_HTTP_CONNECT_TIMEOUT_MS, audioClient.connectTimeoutMillis)
        assertEquals(AUDIO_HTTP_READ_TIMEOUT_MS, audioClient.readTimeoutMillis)

        val dataSource =
            OkHttpDataSource.Factory(audioClient)
                .setUserAgent(ROCHE_AUDIO_USER_AGENT)
                .createDataSource()
        assertNotNull(dataSource)

        val seenRanges = mutableListOf<String?>()
        val rangedBase =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    seenRanges += req.header("Range")
                    if (req.url.toString() == "https://pod.example.com/ep.mp3") {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://cdn.example.com/ep.mp3")
                            .body(ResponseBody.EMPTY)
                            .build()
                    } else {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(416)
                            .message("Range Not Satisfiable")
                            .header("Content-Range", "bytes */1024")
                            .body(ResponseBody.EMPTY)
                            .build()
                    }
                }
                .build()
        val rangedClient =
            createAudioOkHttpClient(baseClient = rangedBase, isCleartextPermitted = { false })
        val req =
            Request.Builder()
                .url("https://pod.example.com/ep.mp3")
                .header("Range", "bytes=1024-1535")
                .build()
        rangedClient.newCall(req).execute().use { res ->
            assertEquals(416, res.code)
            assertEquals("bytes */1024", res.header("Content-Range"))
            assertEquals("https://cdn.example.com/ep.mp3", res.request.url.toString())
        }
        assertEquals(listOf("bytes=1024-1535", "bytes=1024-1535"), seenRanges)
    }

    @Test
    fun `Audio OkHttp client closes intermediate redirect response bodies and blocks private redirect hops pre-connect`() {
        val publicAddr = InetAddress.getByAddress("pod.example.com", byteArrayOf(93, -72, -40, 34))
        val privateAddr = InetAddress.getByAddress("internal.local", byteArrayOf(127, 0, 0, 1))
        val connectedUrls = mutableListOf<String>()
        val closedRedirectBodies = AtomicInteger(0)
        val dns =
            PublicPinnedDns(
                resolveAddresses = { host ->
                    if (host == "internal.local") arrayOf(privateAddr) else arrayOf(publicAddr)
                }
            )
        val base =
            OkHttpClient.Builder()
                .addInterceptor(
                    Interceptor { chain ->
                        val req = chain.request()
                        dns.lookup(req.url.host)
                        connectedUrls += req.url.toString()
                        val trackingBody =
                            object : ResponseBody() {
                                override fun contentType() = null

                                override fun contentLength(): Long = 0L

                                override fun source(): BufferedSource = Buffer()

                                override fun close() {
                                    closedRedirectBodies.incrementAndGet()
                                }
                            }
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://internal.local/secret.mp3")
                            .body(trackingBody)
                            .build()
                    }
                )
                .build()
        val audioClient =
            createAudioOkHttpClient(baseClient = base, dns = dns, isCleartextPermitted = { false })

        val err = runCatching {
            audioClient
                .newCall(Request.Builder().url("https://pod.example.com/start.mp3").build())
                .execute()
                .close()
        }
            .exceptionOrNull()
        assertTrue(err is IOException)
        assertEquals(listOf("https://pod.example.com/start.mp3"), connectedUrls)
        assertEquals(1, closedRedirectBodies.get())
    }

    @Test
    fun `computeSliderThumbCenterX handles zero and narrow widths without throwing`() {
        assertEquals(0f, computeSliderThumbCenterX(width = 0f, fraction = 0.5f, thumbRadius = 7f))
        assertEquals(0f, computeSliderThumbCenterX(width = -10f, fraction = 0.5f, thumbRadius = 7f))
        assertEquals(5f, computeSliderThumbCenterX(width = 10f, fraction = 0.2f, thumbRadius = 7f))
        assertEquals(7f, computeSliderThumbCenterX(width = 100f, fraction = 0f, thumbRadius = 7f))
        assertEquals(93f, computeSliderThumbCenterX(width = 100f, fraction = 1f, thumbRadius = 7f))
        assertEquals(
            50f,
            computeSliderThumbCenterX(width = 100f, fraction = 0.5f, thumbRadius = 7f),
        )
    }

    @Test
    fun `readerContent and activePlayerNotesContent stay isolated`() {
        val article =
            sampleInboxEntry(
                id = "article-1",
                feedId = "feed-1",
                title = "Deep Dive Article",
                url = "https://example.com/article",
                contentHtml = "<p>Short preview</p>",
                contentType = ContentType.ARTICLE,
                feedTitle = "Tech Blog",
            )
        val podcast =
            sampleInboxEntry(
                id = "pod-1",
                feedId = "feed-2",
                title = "Episode 42",
                url = "https://example.com/ep42",
                contentHtml = "<p>Short notes</p>",
                contentType = ContentType.AUDIO,
                duration = "45:00",
                feedTitle = "Systems Pod",
            )
        val articleFull =
            ReaderItemContent(
                itemId = "article-1",
                contentHtml = "<p>Full hydrated article body with lots of text</p>",
                contentText = "Full hydrated article body",
            )
        val podcastFull =
            ReaderItemContent(
                itemId = "pod-1",
                contentHtml = "<p>Full hydrated episode show notes with timestamps</p>",
                contentText = "Full hydrated episode show notes",
            )

        val state =
            ReaderUiState(
                selectedReaderEntryId = "article-1",
                readerContent = articleFull,
                activePlayerNotesContent = podcastFull,
                entryById = listOf(article, podcast).associateBy { it.id },
            )

        assertEquals(articleFull.contentHtml, state.activeReaderEntry?.contentHtml)
        assertEquals(podcastFull.contentHtml, state.resolveActivePlayerEntry("pod-1")?.contentHtml)
    }

    @Test
    fun `ReaderFeatureModel closeReader preserves activePlayerNotesContent`(
        @TempDir tempDir: File
    ) = runTest {
        val env = TestRocheEnv(tempDir)
        try {
            val articleFull = ReaderItemContent("article-1", "<p>Full body</p>", "Full body")
            val podcastFull = ReaderItemContent("pod-1", "<p>Show notes</p>", "Show notes")
            val readerFeature =
                ReaderFeatureModel(
                    scope = backgroundScope,
                    inbox = env.repository.inbox,
                    activePlayerIdProvider = { "pod-1" },
                    onActivePlayerNotesUpdated = { _, _ -> },
                    initialState =
                        ReaderFeatureState(
                            selectedReaderEntryId = "article-1",
                            readerContent = articleFull,
                            activePlayerNotesContent = podcastFull,
                        ),
                )
            readerFeature.closeReader()
            assertNull(readerFeature.state.value.readerContent)
            assertEquals(podcastFull, readerFeature.state.value.activePlayerNotesContent)
        } finally {
            env.close()
        }
    }

    private fun sampleInboxEntry(
        id: String,
        feedId: String,
        title: String,
        url: String,
        contentHtml: String,
        contentType: ContentType,
        feedTitle: String,
        duration: String? = null,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = feedId,
            title = title,
            url = url,
            author = null,
            summary = null,
            contentHtml = contentHtml,
            contentText = null,
            contentType = contentType,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-01-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = duration,
            feedTitle = feedTitle,
            tags = emptyList(),
        )

    @Test
    fun `SelectFilter preserves feed and tag scope`() {
        val nav = RocheNavController()
        nav.selectTab(AppTab.FEEDS)
        nav.filterByFeed("feed-1")
        val action = MainAction.SelectFilter(InboxFilter.ARCHIVED)
        dispatchNavigationTransition(action, nav, activeAudioEntryId = null)
        val updated = reduceUiAction(TransientUiState(activeFilter = InboxFilter.ALL), action)
        assertEquals(InboxFilter.ARCHIVED, updated.activeFilter)
        assertEquals("feed-1", nav.current().selectedFeedId)
        assertEquals(AppTab.FEEDS, nav.current().scopeOriginTab)
    }

    @Test
    fun `MainScrollStateHolder excludes search keys from SavedScrollStateSnapshot`() {
        val holder = MainScrollStateHolder()
        holder.lazyListState("inbox")
        holder.lazyListState(SEARCH_SCROLL_STATE_KEY)
        holder.lazyListState("search:kotlin")

        val snapshot = holder.toSavedSnapshot()
        assertTrue("inbox" in snapshot.lazyPositions)
        assertFalse(SEARCH_SCROLL_STATE_KEY in snapshot.lazyPositions)
        assertFalse("search:kotlin" in snapshot.lazyPositions)
    }

    @Test
    fun `parseHtmlArticleDocument renders latex alt via roche-core and strips noscript template object embed`() {
        val latexBlocks =
            parseHtmlArticleDocument(
                    """<p><img class="latex" src="https://example.com/eq1.png" """ +
                        """alt="\left( \int_0^1 x^\top \alpha \le \textbf{M} \in \mathbb{R} \right)"></p>""" +
                        """<p><img class="latex" src="https://example.com/eq2.png" alt="a &lt; b &amp; c &gt; d"></p>""",
                    "https://example.com",
                )
                .blocks
        val latex = (latexBlocks[0] as ArticleBlock.Paragraph).html
        assertEquals(
            "(∫<sub>0</sub><sup>1</sup><i>x</i><sup>⊤</sup><i>α</i> ≤ <b>M</b> ∈ ℝ)",
            latex,
        )
        assertFalse(latex.contains("≤ft"))
        assertFalse(latex.contains("∈t"))
        assertFalse(latex.contains("→p"))
        assertFalse(latex.contains("bf"))
        assertEquals(
            "<i>a</i>&lt;<i>b</i>&amp;<i>c</i>&gt;<i>d</i>",
            (latexBlocks[1] as ArticleBlock.Paragraph).html,
        )

        val cleanedBlocks =
            parseHtmlArticleDocument(
                    "<p>Visible</p>" +
                        "<noscript><p>Hidden noscript</p></noscript>" +
                        "<template><p>Hidden template</p></template>" +
                        "<object data='x'>Hidden object</object>" +
                        "<embed src='y'/>",
                    "https://example.com",
                )
                .blocks
        val text =
            cleanedBlocks.filterIsInstance<ArticleBlock.Paragraph>().joinToString(" ") { it.html }
        assertTrue("Visible" in text)
        assertFalse("Hidden noscript" in text)
        assertFalse("Hidden template" in text)
        assertFalse("Hidden object" in text)
    }

    @Test
    fun `parseChaptersFromEpisodeNotes decodes HTML entities`() {
        val notes =
            "<p>00:00 Intro &amp; Welcome</p>" +
                "<p>05:30 Bob&#39;s &quot;Big&quot; Idea &mdash; Deep Dive</p>"
        val chapters = parseChaptersFromEpisodeNotes(notes)
        assertEquals(2, chapters.size)
        assertEquals("Intro & Welcome", chapters[0].title)
        assertEquals("Bob's \"Big\" Idea — Deep Dive", chapters[1].title)
    }

    @Test
    fun `buildMedia3Metadata omits artworkUri to prevent unvalidated fetches`() {
        val metadataSnapshot =
            AudioPlaybackMetadata(
                entryId = "ep-1",
                episodeTitle = "Ep 1",
                podcastTitle = "Pod",
                artworkUrl = "http://127.0.0.1/private.png",
                durationMs = 60_000L,
            )
        val metadata = buildMedia3Metadata(metadataSnapshot, null)
        assertNull(metadata.artworkUri)
    }

    @Test
    fun `resolveImageModel enforces HTTPS for external images and blocks non-HTTP inline fallthrough`() {
        assertNull(resolveImageModel("http://example.com/cleartext.png", allowServerMedia = false))
        assertNull(resolveImageModel("media-id-should-not-hit-server", allowServerMedia = false))
        assertTrue(normalizeFaviconCandidates(listOf("http://example.com/favicon.ico")).isEmpty())
        assertTrue(normalizeFaviconCandidates(listOf("not-a-url")).isEmpty())
        assertNull(
            resolveImageModel("http://example.com/cleartext-thumb.jpg", allowServerMedia = true)
        )
        assertNull(resolveImageModel("file:///etc/passwd", allowServerMedia = true))
        assertEquals(
            RocheImageModel.PublicImage("https://example.com/ok.png"),
            resolveImageModel("https://example.com/ok.png", allowServerMedia = false),
        )
        assertEquals(
            RocheImageModel.ServerMediaImage("media-123"),
            resolveImageModel("media-123", allowServerMedia = true),
        )
    }

    @Test
    fun `RocheImageSourcePipeline evicts corrupt cached files enforces cooldown and recovers after cooldown`() =
        runTest {
            val env = TestRocheEnv(tempDir, "thumb_corrupt_test.preferences_pb")
            val diskCache =
                DiskCache.Builder()
                    .directory(File(tempDir, "coil_corrupt_cache").toOkioPath())
                    .maxSizeBytes(1024L * 1024L)
                    .build()
            try {
                val imageUrl = "https://cdn.example.com/corrupt-then-ok.png"
                val model = RocheImageModel.PublicImage(imageUrl)
                var nowMs = 1_000_000L
                var networkCalls = 0
                var decodeCalls = 0
                var serveValid = false

                val failureTracker = ImageFailureTracker(clockMs = { nowMs })
                val pipeline =
                    RocheImageSourcePipeline(
                        mediaStorageLayout = MediaStorageLayout(null),
                        serverApi = tailnetServerApi(HttpTransport { HttpResponse(500, "") }),
                        settings = env.settings,
                        failureTracker = failureTracker,
                    )

                suspend fun runAttempt(): Boolean {
                    val fetchResult = runCatching {
                        pipeline.fetchPublicImage(model, diskCache) { diskKey ->
                            networkCalls++
                            val payload =
                                if (serveValid) {
                                    "VALID_IMG".encodeToByteArray()
                                } else {
                                    byteArrayOf(
                                        0x89.toByte(),
                                        0x50,
                                        0x4E,
                                        0x47,
                                        0x0D,
                                        0x0A,
                                        0x1A,
                                        0x0A,
                                        0,
                                    )
                                }
                            val editor = checkNotNull(diskCache.openEditor(diskKey))
                            diskCache.fileSystem.write(editor.data) { write(payload) }
                            val snapshot = checkNotNull(editor.commitAndOpenSnapshot())
                            SourceFetchResult(
                                source =
                                    ImageSource(
                                        file = snapshot.data,
                                        fileSystem = diskCache.fileSystem,
                                        diskCacheKey = diskKey,
                                        closeable = snapshot,
                                    ),
                                mimeType = "image/png",
                                dataSource = DataSource.NETWORK,
                            )
                        }
                    }
                    val sourceResult = fetchResult.getOrNull() as? SourceFetchResult
                    val decoded =
                        sourceResult?.source?.use { src ->
                            decodeCalls++
                            src.source().readByteArray().decodeToString() == "VALID_IMG"
                        } == true
                    val err =
                        fetchResult.exceptionOrNull()
                            ?: if (!decoded) IOException("Corrupt image bytes") else null
                    pipeline.recordOutcome(model, decoded, err) { diskCache }
                    return decoded
                }

                assertFalse(runAttempt())
                assertEquals(1, networkCalls)
                assertEquals(1, decodeCalls)
                assertNull(diskCache.openSnapshot(model.diskCacheKey))
                assertTrue(failureTracker.isRecentlyFailed(imageUrl))

                assertFalse(runAttempt())
                assertEquals(1, networkCalls)
                assertEquals(1, decodeCalls)

                serveValid = true
                nowMs += FAILED_RETRY_COOLDOWN_MS + 1L
                assertTrue(runAttempt())
                assertEquals(2, networkCalls)
                assertEquals(2, decodeCalls)
                diskCache.openSnapshot(model.diskCacheKey).use { assertNotNull(it) }
                assertFalse(failureTracker.isRecentlyFailed(imageUrl))
            } finally {
                diskCache.shutdown()
                env.close()
            }
        }

    @Test
    fun `RocheImageSourcePipeline evicts pre-existing corrupt DiskCache entry so cooldown suppresses retries`() =
        runTest {
            val env = TestRocheEnv(tempDir, "thumb_precorrupt_test.preferences_pb")
            val diskCache =
                DiskCache.Builder()
                    .directory(File(tempDir, "coil_precorrupt_cache").toOkioPath())
                    .maxSizeBytes(1024L * 1024L)
                    .build()
            try {
                val preCorruptUrl = "https://cdn.example.com/preexisting-corrupt.png"
                val model = RocheImageModel.PublicImage(preCorruptUrl)
                checkNotNull(diskCache.openEditor(model.diskCacheKey)).let { editor ->
                    diskCache.fileSystem.write(editor.data) { write("CORRUPT".encodeToByteArray()) }
                    editor.commit()
                }
                var decodeCalls = 0
                val failureTracker = ImageFailureTracker(clockMs = { 5_000_000L })
                val pipeline =
                    RocheImageSourcePipeline(
                        mediaStorageLayout = MediaStorageLayout(null),
                        serverApi = tailnetServerApi(HttpTransport { HttpResponse(500, "") }),
                        settings = env.settings,
                        failureTracker = failureTracker,
                    )

                // First fetch hits pre-existing corrupt disk entry; decode fails -> evicted +
                // cooldown recorded
                val first =
                    pipeline.fetchPublicImage(model, diskCache) {
                        error("should hit disk cache first")
                    } as SourceFetchResult
                first.source.use { decodeCalls++ }
                pipeline.recordOutcome(
                    model = model,
                    succeeded = false,
                    throwable = IOException("Corrupt decode"),
                    diskCacheProvider = { diskCache },
                )
                assertEquals(1, decodeCalls)
                assertNull(diskCache.openSnapshot(model.diskCacheKey))
                assertTrue(failureTracker.isRecentlyFailed(preCorruptUrl))

                // Second attempt is immediately suppressed by cooldown without network or decode
                val blocked = runCatching {
                    pipeline.fetchPublicImage(model, diskCache) { error("no network") }
                }
                    .exceptionOrNull()
                assertTrue(blocked is ImageCooldownException)
                assertEquals(1, decodeCalls)
            } finally {
                diskCache.shutdown()
                env.close()
            }
        }

    @Test
    fun `openSessionCancellably closes opened resource when cancelled at withContext resume boundary`() {
        val callerDispatcher = QueuedTestDispatcher()
        val ioDispatcher = QueuedTestDispatcher()
        val scope = CoroutineScope(SupervisorJob() + callerDispatcher)
        try {
            val closed = AtomicBoolean(false)
            val published = AtomicBoolean(false)
            var caughtCancellation = false
            val fakeResource = AutoCloseable { closed.set(true) }

            val job = scope.launch {
                try {
                    openSessionCancellably(
                        ioDispatcher = ioDispatcher,
                        openOnIo = { fakeResource },
                        publishOnCaller = { published.set(true) },
                    )
                } catch (ce: CancellationException) {
                    caughtCancellation = true
                    throw ce
                }
            }

            // Start coroutine on caller -> dispatches openOnIo to ioDispatcher.
            callerDispatcher.drain()
            // Run openOnIo on ioDispatcher -> creates fakeResource and queues resume onto
            // callerDispatcher.
            ioDispatcher.drain()
            assertFalse(closed.get())
            assertFalse(published.get())

            // Cancel right at the withContext resume boundary before callerDispatcher resumes.
            job.cancel()
            callerDispatcher.drain()

            assertTrue(caughtCancellation)
            assertTrue(closed.get())
            assertFalse(published.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `CloseSearch clears query and removes Search key from navigation back stack`(
        @TempDir tempDir: File
    ) = runTest {
        val env = TestRocheEnv(tempDir)
        try {
            val navController = RocheNavController()
            navController.openSearch()
            assertTrue(RocheNavKey.Search in navController.current())

            val searchFeature =
                SearchFeatureModel(
                    scope = backgroundScope,
                    inbox = env.repository.inbox,
                    catalog = env.repository.catalog,
                    initialState =
                        SearchFeatureState(
                            isSearchOpen = true,
                            searchQuery = "distributed systems",
                        ),
                )
            searchFeature.closeSearch()
            navController.closeSearch()
            assertFalse(searchFeature.state.value.isSearchOpen)
            assertEquals("", searchFeature.state.value.searchQuery)
            assertFalse(RocheNavKey.Search in navController.current())
        } finally {
            env.close()
        }
    }

    private class QueuedTestDispatcher : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        fun drain() {
            while (true) {
                val next = queue.poll() ?: break
                next.run()
            }
        }
    }
}
