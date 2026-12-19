package com.grayvines.roche.media

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.feeds.SharedPdfCacheStore
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertItems
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.tailnetServerApi
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OfflineCacheEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir, "offline_cache_edges.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `podcast with non-blank show notes but missing audioUrl still hydrates from server and caches audio`() =
        runTest {
            env.settings.update {
                it.copy(serverUrl = "https://roche.tail1234.ts.net", bearerToken = "tok-pod")
            }
            val dao = env.database.dao()
            val cacheDir = File(tempDir, "pod_shownotes_cache")
            val episode =
                InboxItemRow(
                    id = "pod-shownotes",
                    feedId = null,
                    feedTitle = "Tech Pod",
                    title = "Episode With Show Notes",
                    url = "https://podcasts.example.com/ep-99",
                    author = "Host",
                    summary = "Summary",
                    contentText = "Show notes text",
                    contentHtml = "<p>Rich show notes HTML already present</p>",
                    contentType = "podcast",
                    status = "unread",
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-06-01T10:00:00Z",
                    createdAt = "2026-06-01T10:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = "45:00",
                    audioUrl = null,
                    entryKind = "podcast_episode",
                )
            assertTrue(needsServerDetailHydrationForOfflineCache(episode))
            dao.upsertItem(episode, markDirty = false)

            val requestedUrls = CopyOnWriteArrayList<String>()
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse {
                        requestedUrls.add(request.url)
                        return when {
                            request.url.endsWith("/api/v1/items/pod-shownotes") ->
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"id":"pod-shownotes","title":"Episode With Show Notes","url":"https://podcasts.example.com/ep-99","content_type":"podcast","status":"unread","is_favorite":false,"created_at":"2026-06-01T10:00:00Z","audio_url":"https://cdn.example.com/ep-99.mp3"}""",
                                )
                            request.url.endsWith("/media") ->
                                HttpResponse(statusCode = 200, body = """{"media":[]}""")
                            else -> HttpResponse(statusCode = 404, body = "{}")
                        }
                    }

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        requestedUrls.add(request.url)
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeBytes(ByteArray(256) { 2 })
                        return true
                    }
                }
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi(transport),
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport),
                    cacheDir = cacheDir,
                )

            assertTrue(manager.setOfflineCacheState("pod-shownotes", enabled = true))
            assertTrue(requestedUrls.any { it.endsWith("/api/v1/items/pod-shownotes") })
            assertTrue("https://cdn.example.com/ep-99.mp3" in requestedUrls)
            assertNotNull(resolveCachedAudioFile(cacheDir, "pod-shownotes"))
        }

    @Test
    fun `failing thumbnail commitStagedFile stays best-effort does not abort primary media and cleans up tmp file`() =
        runTest {
            env.settings.update {
                it.copy(serverUrl = "https://roche.tail1234.ts.net", bearerToken = "tok-best")
            }
            val dao = env.database.dao()
            val cacheDir = File(tempDir, "thumb_commit_fail")
            val brokenThumbUrl = "https://cdn.example.com/broken-commit.png"
            // Force ThumbnailDiskCache.commitStagedFile to fail with IOException by placing a
            // non-empty directory at the exact target file key!
            val thumbsDir = File(cacheDir, THUMBNAILS_SUBDIR).apply { mkdirs() }
            val blockingDir = File(thumbsDir, diskCacheKey(brokenThumbUrl)).apply { mkdirs() }
            File(blockingDir, "blocker").writeText("prevent overwrite")

            dao.upsertItem(
                edgeArticleRow(
                    id = "doc-best-effort",
                    contentHtml = """<p><img src="$brokenThumbUrl"/></p>""",
                    contentType = "pdf",
                ),
                markDirty = false,
            )

            val pdfBytes = "%PDF-1.7\nbody".toByteArray(Charsets.UTF_8)
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x01, 0x02, 0x03, 0x04)
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        if (request.url.endsWith("/api/v1/items/doc-best-effort/media")) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"media":[{"id":"primary-pdf-1","item_id":"doc-best-effort","media_type":"pdf","file_size":${pdfBytes.size}}]}""",
                            )
                        } else {
                            HttpResponse(statusCode = 200, body = "{}")
                        }

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        targetFile.parentFile?.mkdirs()
                        val bytes = if (request.url == brokenThumbUrl) pngBytes else pdfBytes
                        targetFile.writeBytes(bytes)
                        return true
                    }
                }
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi(transport),
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport),
                    cacheDir = cacheDir,
                )

            assertTrue(manager.setOfflineCacheState("doc-best-effort", enabled = true))
            val primaryFile =
                checkNotNull(
                    MediaStorageLayout(cacheDir).itemMediaFile("doc-best-effort", "primary-pdf-1")
                )
            assertTrue(primaryFile.isFile)
            assertTrue(thumbsDir.listFiles().orEmpty().none { it.name.endsWith(MEDIA_TMP_SUFFIX) })
        }

    @Test
    fun `OfflineDiskUsageTracker serializes concurrent scan vs refreshItem and tracks SharedPdfCacheStore writes`() =
        runTest {
            val cacheDir = File(tempDir, "tracker_race_cache")
            val layout = MediaStorageLayout(cacheDir)
            val scanEntered = CountDownLatch(1)
            val releaseScan = CountDownLatch(1)
            val scannerCalls = AtomicInteger(0)
            val tracker =
                OfflineDiskUsageTracker(
                    layout = layout,
                    scanner = { root ->
                        scannerCalls.incrementAndGet()
                        scanEntered.countDown()
                        releaseScan.await(5, TimeUnit.SECONDS)
                        scanCachedItemDirectories(root)
                    },
                )

            // Start initial scan (items/ empty at start); concurrently write a new file and call
            // refreshItem() while scan is still blocked inside initMutex!
            val initJob = async(Dispatchers.IO) { tracker.ensureInitialized() }
            assertTrue(withContext(Dispatchers.IO) { scanEntered.await(5, TimeUnit.SECONDS) })

            val newItemFile =
                checkNotNull(layout.itemMediaFile("race-item", "blob.bin", createParent = true))
            newItemFile.writeBytes(ByteArray(150) { 6 })
            val refreshJob = async(Dispatchers.IO) { tracker.refreshItem("race-item") }

            releaseScan.countDown()
            assertTrue(initJob.await())
            refreshJob.await()
            assertEquals(1, scannerCalls.get())
            assertEquals(150L, tracker.cachedBytesByEntryId()["race-item"])

            // End-to-end SharedPdfCacheStore + OfflineCacheManager.notifyItemFilesChanged
            val dao = env.database.dao()
            dao.upsertItem(
                edgeArticleRow("shared-pdf-1", contentHtml = null, contentType = "pdf")
                    .copy(url = "localpdf://shared-pdf-1/book.pdf"),
                markDirty = false,
            )
            val mgrScannerCalls = AtomicInteger(0)
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 200, body = "{}") },
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    cacheDir = cacheDir,
                    diskUsageScanner = { root ->
                        mgrScannerCalls.incrementAndGet()
                        scanCachedItemDirectories(root)
                    },
                )
            // Prime tracker once before SharedPdfCacheStore writes
            assertEquals(150L, manager.cachedBytesByEntryId().values.sum())
            assertEquals(1, mgrScannerCalls.get())

            val pdfPayload =
                listOf("%PDF-1.7", "1 0 obj", "<< /Type /Catalog >>", "endobj", "%%EOF")
                    .joinToString("\n")
                    .toByteArray(Charsets.UTF_8)
            val pdfStore = SharedPdfCacheStore(cacheDir)
            assertTrue(
                pdfStore.copyStreamToCache(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    itemId = "shared-pdf-1",
                    stream = ByteArrayInputStream(pdfPayload),
                )
            )
            manager.notifyItemFilesChanged("shared-pdf-1")

            assertEquals(pdfPayload.size.toLong(), manager.cachedBytesByEntryId()["shared-pdf-1"])
            assertEquals(1, mgrScannerCalls.get())
        }

    @Test
    fun `autoDownloadNewEpisodes cancellation skips failure backoff cleans up partial files and enforces quota`() =
        runTest {
            val dao = env.database.dao()
            val cacheDir = File(tempDir, "cancel_batch_cache")
            val itemsDir = File(cacheDir, ITEMS_SUBDIR).apply { mkdirs() }
            seedEdgePodcastFeed(dao, "pod-cancel")

            // Pre-existing archived item (100B) that MUST be evicted once ep-done (100B) exceeds
            // 150B quota even if the batch is cancelled mid-way through ep-hung!
            dao.upsertItem(
                edgeArticleRow("old-arch", "<p>old</p>")
                    .copy(status = "archived", isCachedOffline = true),
                markDirty = false,
            )
            File(File(itemsDir, "old-arch").apply { mkdirs() }, "blob.bin")
                .writeBytes(ByteArray(100) { 1 })

            dao.upsertItem(edgeEpisodeRow("ep-done", "pod-cancel", 2), markDirty = false)
            dao.upsertItem(edgeEpisodeRow("ep-hung", "pod-cancel", 1), markDirty = false)

            val doneFinished = CompletableDeferred<Unit>()
            val hungStarted = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 200, body = "{}")

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean =
                        if (request.url.contains("ep-done")) {
                            targetFile.parentFile?.mkdirs()
                            targetFile.writeBytes(ByteArray(100) { 7 })
                            doneFinished.complete(Unit)
                            true
                        } else {
                            // Write partial bytes before blocking so we verify NonCancellable
                            // cleanup removes uncommitted files on cancel!
                            targetFile.parentFile?.mkdirs()
                            targetFile.writeBytes(ByteArray(40) { 3 })
                            hungStarted.complete(Unit)
                            neverFinish.await()
                            true
                        }
                }
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi(transport),
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport),
                    cacheDir = cacheDir,
                    maxOfflineCacheBytes = 150L,
                    networkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
                )

            val batchJob = launch { manager.autoDownloadNewEpisodes() }
            doneFinished.await()
            hungStarted.await()
            manager.inFlightEntryIds.first { inFlight ->
                "ep-done" !in inFlight && "ep-hung" in inFlight
            }
            yield()
            batchJob.cancel(CancellationException("user switched screen"))
            batchJob.join()

            // 1. Cancelled ep-hung did NOT record failure backoff and partial files were cleaned up
            assertNull(manager.autoDownloadBackoff.backoffFor("ep-hung"))
            assertNull(resolveCachedAudioFile(cacheDir, "ep-hung"))
            assertFalse(File(itemsDir, "ep-hung").exists())
            // 2. NonCancellable finally STILL enforced quota for completed ep-done -> evicted
            //    old-arch!
            assertFalse(File(itemsDir, "old-arch").exists())
            assertTrue(manager.cachedBytesByEntryId().values.sum() <= 150L)
        }

    @Test
    fun `autoDownloadNewEpisodes stops launching backlog episodes once cumulative batch bytes reach quota`() =
        runTest {
            val dao = env.database.dao()
            val cacheDir = File(tempDir, "batch_overshoot_cache")
            seedEdgePodcastFeed(dao, "pod-backlog-a")
            seedEdgePodcastFeed(dao, "pod-backlog-b")
            for (i in 1..5) {
                dao.upsertItem(edgeEpisodeRow("ep-ba-$i", "pod-backlog-a", i), markDirty = false)
                dao.upsertItem(edgeEpisodeRow("ep-bb-$i", "pod-backlog-b", i), markDirty = false)
            }
            val streamAttempts = AtomicInteger(0)
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 200, body = "{}")

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        streamAttempts.incrementAndGet()
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeBytes(ByteArray(100) { 9 })
                        return true
                    }
                }
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi(transport),
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport),
                    cacheDir = cacheDir,
                    maxOfflineCacheBytes = 250L,
                    networkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
                )

            manager.autoDownloadNewEpisodes()
            // 10 backlog episodes (100B each = 1000B), quota = 250B, concurrency = 3 -> stops
            // before downloading the full 10-episode backlog and ends strictly under quota!
            assertTrue(
                streamAttempts.get() < 10,
                "Expected batch cap to stop early, got ${streamAttempts.get()}",
            )
            assertTrue(manager.cachedBytesByEntryId().values.sum() <= 250L)
        }

    @Test
    fun `loadArchivedEntryIds chunks over 450 items and backoff tracker handles clock jump and 512-entry cap`() =
        runTest {
            val spyDao = ChunkSpyDao(env.database.dao())
            val totalItems = 950
            val rows =
                (1..totalItems).map { idx ->
                    val status = if (idx % 2 == 0) "archived" else "unread"
                    edgeArticleRow("chunk-item-$idx", "<p>x</p>").copy(status = status)
                }
            spyDao.upsertItems(rows, markDirty = false)

            val allIds = rows.map { it.id }
            val archived = loadArchivedEntryIds(spyDao, allIds)
            assertEquals(totalItems / 2, archived.size)
            assertEquals(0, spyDao.getAllEntryStatesCalls.get())
            // 950 items chunked at 450 -> exactly 3 DB queries (450 + 450 + 50)
            assertEquals(3, spyDao.getEntryStatesByIdsCalls.get())
            assertEquals(listOf(450, 450, 50), spyDao.observedChunkSizes.toList())

            // OfflineDownloadBackoffTracker: backward clock jump fails open + 512-entry pruning
            // keeps 6h permanently-broken entries over soonest-expiring 5m entries!
            var nowMs = 10_000_000L
            val tracker = OfflineDownloadBackoffTracker(clockMs = { nowMs })
            tracker.recordFailure("clock-test")
            assertTrue(tracker.isInCooldown("clock-test"))
            nowMs -= 1_000L
            assertFalse(tracker.isInCooldown("clock-test"))
            tracker.clear("clock-test")

            // Seed 1 permanently broken item at 6h backoff (4 consecutive failures)
            nowMs = 20_000_000L
            repeat(4) { tracker.recordFailure("perm-broken") }
            assertEquals(4, tracker.backoffFor("perm-broken")?.consecutiveFailures)

            // Fill remaining 511 slots with fresh 5m entries (soonest-expiring)
            for (i in 1..511) {
                nowMs += 10L
                tracker.recordFailure("short-$i")
            }
            assertEquals(512, tracker.size())

            // Adding 513th entry prunes soonest-expiring ("short-1"), preserving "perm-broken"!
            nowMs += 10L
            tracker.recordFailure("overflow-513")
            assertEquals(512, tracker.size())
            assertNotNull(tracker.backoffFor("perm-broken"))
            assertNull(tracker.backoffFor("short-1"))
            assertNotNull(tracker.backoffFor("overflow-513"))
        }

    @Test
    fun `cold start autoDownloadNewEpisodes enforces mid-batch overshoot with single scan and overflow-safe cap`() =
        runTest {
            assertEquals(150L, computeMidBatchOvershootCap(100L))
            assertEquals(Long.MAX_VALUE, computeMidBatchOvershootCap(Long.MAX_VALUE))
            assertEquals(Long.MAX_VALUE, computeMidBatchOvershootCap(Long.MAX_VALUE - 10L))

            val baseDao = env.database.dao()
            val cacheDir = File(tempDir, "cold_mid_batch_cache")
            val itemsDir = File(cacheDir, ITEMS_SUBDIR).apply { mkdirs() }
            seedEdgePodcastFeed(baseDao, "pod-cold-overshoot")

            // Seed two pre-existing archived cached items totaling 280 bytes (> 200B quota,
            // and 280 + 80 = 360B > 300B mid-batch overshoot cap).
            val pre1 = edgeArticleRow("pre-old-1", "<p>1</p>").copy(status = "archived")
            val pre2 = edgeArticleRow("pre-old-2", "<p>2</p>").copy(status = "archived")
            baseDao.upsertItems(listOf(pre1, pre2), markDirty = false)
            File(itemsDir, "pre-old-1").apply {
                mkdirs()
                File(this, "blob").writeBytes(ByteArray(140) { 1 })
                setLastModified(1_000L)
            }
            File(itemsDir, "pre-old-2").apply {
                mkdirs()
                File(this, "blob").writeBytes(ByteArray(140) { 2 })
                setLastModified(2_000L)
            }

            // Seed two podcast episodes: ep-fast finishes immediately, ep-gated waits on gate.
            baseDao.upsertItems(
                listOf(
                    edgeEpisodeRow("ep-fast", "pod-cold-overshoot", dayIndex = 2),
                    edgeEpisodeRow("ep-gated", "pod-cold-overshoot", dayIndex = 1),
                ),
                markDirty = false,
            )

            val epGatedStarted = CompletableDeferred<Unit>()
            val epGatedRelease = CompletableDeferred<Unit>()
            val preOldEvicted = CompletableDeferred<Unit>()
            val scannerCalls = AtomicInteger(0)
            val signalDao =
                EvictionSignalDao(
                    delegate = baseDao,
                    targetItemId = "pre-old-1",
                    onEvicted = { preOldEvicted.complete(Unit) },
                )
            val webTransport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 404, body = "not found")

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        if ("ep-gated" in request.url) {
                            epGatedStarted.complete(Unit)
                            epGatedRelease.await()
                        }
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeBytes(ByteArray(80) { 7 })
                        return true
                    }
                }
            val manager =
                OfflineCacheManager(
                    dao = signalDao,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 404, body = "") },
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(webTransport),
                    cacheDir = cacheDir,
                    maxOfflineCacheBytes = 200L,
                    networkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
                    diskUsageScanner = { root ->
                        scannerCalls.incrementAndGet()
                        scanCachedItemDirectories(root)
                    },
                )

            // Do NOT prime diskUsageTracker before starting the batch (cold start).
            val batchJob = launch { manager.autoDownloadNewEpisodes() }
            epGatedStarted.await()
            // Mid-batch eviction MUST fire while ep-gated is still paused in flight!
            preOldEvicted.await()
            assertTrue(batchJob.isActive)
            assertFalse(File(itemsDir, "pre-old-1").exists())
            assertEquals(1, scannerCalls.get())

            epGatedRelease.complete(Unit)
            batchJob.join()

            assertEquals(1, scannerCalls.get())
            assertNotNull(resolveCachedAudioFile(cacheDir, "ep-fast"))
            assertNotNull(resolveCachedAudioFile(cacheDir, "ep-gated"))
            assertTrue(manager.cachedBytesByEntryId().values.sum() <= 200L)
        }

    @Test
    fun `OfflineDiskUsageTracker normalizes non-UUID item keys and notifyItemFilesChanged serializes with eviction`() =
        runTest {
            val cacheDir = File(tempDir, "non_uuid_key_cache")
            val layout = MediaStorageLayout(cacheDir)
            val tracker = OfflineDiskUsageTracker(layout)
            val nonUuidId = "urn:podcast:ep.1"
            val dir = checkNotNull(layout.itemDir(nonUuidId, create = true))
            val sanitizedName = dir.name
            assertEquals("urn_podcast_ep_1", sanitizedName)
            val blob = File(dir, "audio_enclosure")
            blob.writeBytes(ByteArray(40) { 3 })

            // Initial scan keys by sanitized directory name; lookup by raw non-UUID id finds it.
            val initialMap = tracker.cachedBytesByEntryId()
            assertEquals(mapOf(sanitizedName to 40L), initialMap)
            assertEquals(40L, tracker.cachedBytesForItem(nonUuidId))

            // Refresh by raw non-UUID id updates the SAME normalized key (no double-counting).
            blob.writeBytes(ByteArray(75) { 4 })
            tracker.refreshItem(nonUuidId)
            val updatedMap = tracker.cachedBytesByEntryId()
            assertEquals(mapOf(sanitizedName to 75L), updatedMap)
            assertEquals(75L, tracker.totalCachedBytes())
            assertEquals(75L, tracker.cachedBytesForItem(nonUuidId))

            // Evict by raw non-UUID id removes the normalized key cleanly.
            dir.deleteRecursively()
            tracker.recordEvicted(nonUuidId)
            assertTrue(tracker.cachedBytesByEntryId().isEmpty())
            assertEquals(0L, tracker.cachedBytesForItem(nonUuidId))

            // OfflineCacheManager.notifyItemFilesChanged + evictCachedItemFiles stay consistent
            // for non-UUID IDs too.
            val manager =
                OfflineCacheManager(
                    dao = env.database.dao(),
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 404, body = "") },
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher =
                        PublicWebFetcher { HttpResponse(statusCode = 404, body = "") },
                    cacheDir = cacheDir,
                )
            assertTrue(manager.cachedBytesByEntryId().isEmpty())
            val recreated = checkNotNull(layout.itemDir(nonUuidId, create = true))
            File(recreated, "media.bin").writeBytes(ByteArray(64) { 5 })
            manager.notifyItemFilesChanged(nonUuidId)
            assertEquals(mapOf(sanitizedName to 64L), manager.cachedBytesByEntryId())

            manager.evictCachedItemFiles(nonUuidId)
            assertTrue(manager.cachedBytesByEntryId().isEmpty())
        }
}

private class EvictionSignalDao(
    private val delegate: RocheDao,
    private val targetItemId: String,
    private val onEvicted: () -> Unit,
) : RocheDao by delegate {
    override suspend fun updateItemCachedOffline(itemId: String, isCachedOffline: Boolean) {
        delegate.updateItemCachedOffline(itemId, isCachedOffline)
        if (itemId == targetItemId && !isCachedOffline) {
            onEvicted()
        }
    }
}

private class ChunkSpyDao(private val delegate: RocheDao) : RocheDao by delegate {
    val getAllEntryStatesCalls = AtomicInteger(0)
    val getEntryStatesByIdsCalls = AtomicInteger(0)
    val observedChunkSizes = CopyOnWriteArrayList<Int>()

    override suspend fun getAllEntryStates(): List<EntryStateEntity> {
        getAllEntryStatesCalls.incrementAndGet()
        return delegate.getAllEntryStates()
    }

    override suspend fun getEntryStatesByIds(ids: List<String>): List<EntryStateEntity> {
        getEntryStatesByIdsCalls.incrementAndGet()
        observedChunkSizes.add(ids.size)
        return delegate.getEntryStatesByIds(ids)
    }
}

private suspend fun seedEdgePodcastFeed(dao: RocheDao, id: String) {
    dao.upsertFeed(
        FeedRow(
            id = id,
            title = "Pod $id",
            url = "https://pod.example.com/$id.xml",
            feedType = "podcast",
            autoDownloadEpisodes = true,
            isActive = true,
        ),
        markDirty = false,
    )
}

private fun edgeEpisodeRow(id: String, feedId: String, dayIndex: Int): InboxItemRow {
    val day = dayIndex.toString().padStart(2, '0')
    return InboxItemRow(
        id = id,
        feedId = feedId,
        feedUrl = "https://pod.example.com/$feedId.xml",
        feedTitle = "Pod $feedId",
        title = "Episode $id",
        url = "https://pod.example.com/$id",
        author = "Host",
        summary = "Notes",
        contentText = null,
        contentHtml = null,
        contentType = "audio",
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-08-${day}T00:00:00Z",
        createdAt = "2026-08-${day}T00:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = "30:00",
        audioUrl = "https://cdn.example.com/$id.mp3",
        entryKind = "podcast_episode",
    )
}

private fun edgeArticleRow(
    id: String,
    contentHtml: String?,
    contentType: String = "article",
): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = null,
        feedTitle = "Saved",
        title = "Article $id",
        url = "https://example.com/$id",
        author = "Author",
        summary = "Summary",
        contentText = "Body",
        contentHtml = contentHtml,
        contentType = contentType,
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-06-01T10:00:00Z",
        createdAt = "2026-06-01T10:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
    )
