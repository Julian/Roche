package com.grayvines.roche.media

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.tailnetServerApi
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OfflineCachePerfTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir, "offline_cache_perf.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `autoDownloadNewEpisodes applies exponential backoff on broken audio and explicit retry clears it`() =
        runTest {
            val dao = env.database.dao()
            seedPodcastFeed(dao, "pod-backoff")
            dao.upsertItem(podcastEpisodeRow("ep-404", "pod-backoff", 1), markDirty = false)

            var nowMs = 1_000_000L
            val audioWorks = AtomicBoolean(false)
            val audioAttempts = AtomicInteger(0)
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        HttpResponse(statusCode = 404, body = "{}")

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        audioAttempts.incrementAndGet()
                        if (!audioWorks.get()) return false
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeBytes(ByteArray(128) { 9 })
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
                    cacheDir = File(tempDir, "backoff_cache"),
                    networkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
                    clockMs = { nowMs },
                )

            // Failure 1 -> 5m cooldown
            manager.autoDownloadNewEpisodes()
            assertEquals(1, audioAttempts.get())
            assertEquals(1, manager.autoDownloadBackoff.backoffFor("ep-404")?.consecutiveFailures)

            // Skipped immediately and 1ms before 5m expires
            manager.autoDownloadNewEpisodes()
            nowMs += 5L * 60_000L - 1L
            manager.autoDownloadNewEpisodes()
            assertEquals(1, audioAttempts.get())

            // Retried at 5m -> Failure 2 -> 15m cooldown
            nowMs += 1L
            manager.autoDownloadNewEpisodes()
            assertEquals(2, audioAttempts.get())
            nowMs += 15L * 60_000L - 1L
            manager.autoDownloadNewEpisodes()
            assertEquals(2, audioAttempts.get())

            // Retried at 15m -> Failure 3 -> 1h cooldown
            nowMs += 1L
            manager.autoDownloadNewEpisodes()
            assertEquals(3, audioAttempts.get())
            nowMs += 60L * 60_000L - 1L
            manager.autoDownloadNewEpisodes()
            assertEquals(3, audioAttempts.get())

            // Retried at 1h -> Failure 4 -> 6h capped cooldown
            nowMs += 1L
            manager.autoDownloadNewEpisodes()
            assertEquals(4, audioAttempts.get())
            nowMs += 6L * 60L * 60_000L - 1L
            manager.autoDownloadNewEpisodes()
            assertEquals(4, audioAttempts.get())

            // Explicit user retry clears backoff immediately and downloads once URL recovers
            audioWorks.set(true)
            assertTrue(manager.setOfflineCacheState("ep-404", enabled = true))
            assertEquals(5, audioAttempts.get())
            assertNull(manager.autoDownloadBackoff.backoffFor("ep-404"))
            assertTrue(dao.getItemById("ep-404")?.isCachedOffline == true)
        }

    @Test
    fun `autoDownloadNewEpisodes and per-item external images run with bounded concurrency`() =
        runTest {
            val dao = env.database.dao()
            seedPodcastFeed(dao, "pod-conc-1")
            seedPodcastFeed(dao, "pod-conc-2")
            for (i in 1..3) {
                dao.upsertItem(podcastEpisodeRow("ep-c1-$i", "pod-conc-1", i), markDirty = false)
                dao.upsertItem(podcastEpisodeRow("ep-c2-$i", "pod-conc-2", i), markDirty = false)
            }

            val epInFlight = AtomicInteger(0)
            val epPeak = AtomicInteger(0)
            val threeEpActive = CompletableDeferred<Unit>()
            val epTransport =
                barrierStreamTransport(
                    inFlight = epInFlight,
                    peak = epPeak,
                    targetConcurrent = 3,
                    gate = threeEpActive,
                    payload = ByteArray(96) { 5 },
                )
            val epManager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi(epTransport),
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(epTransport),
                    cacheDir = File(tempDir, "conc_episodes"),
                    networkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
                )
            epManager.autoDownloadNewEpisodes()
            assertEquals(3, epPeak.get())
            for (i in 1..3) {
                assertTrue(dao.getItemById("ep-c1-$i")?.isCachedOffline == true)
                assertTrue(dao.getItemById("ep-c2-$i")?.isCachedOffline == true)
            }

            // Per-item external images bounded at 4 concurrent fetches
            val imgHtml =
                (1..8).joinToString("") { idx ->
                    """<p><img src="https://cdn.example.com/gallery-$idx.png" /></p>"""
                }
            dao.upsertItem(
                articleRow("art-gallery", contentHtml = imgHtml),
                markDirty = false,
            )
            val imgInFlight = AtomicInteger(0)
            val imgPeak = AtomicInteger(0)
            val fourImgActive = CompletableDeferred<Unit>()
            val imgCacheDir = File(tempDir, "conc_images")
            val layout = MediaStorageLayout(imgCacheDir)
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val imgTransport =
                barrierStreamTransport(
                    inFlight = imgInFlight,
                    peak = imgPeak,
                    targetConcurrent = 4,
                    gate = fourImgActive,
                    payload = pngBytes,
                )
            val imgManager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi(imgTransport),
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(imgTransport),
                    cacheDir = imgCacheDir,
                )
            assertTrue(imgManager.setOfflineCacheState("art-gallery", enabled = true))
            assertEquals(4, imgPeak.get())
            for (idx in 1..8) {
                val imgFile =
                    layout.itemImageFile(
                        "art-gallery",
                        diskCacheKey("https://cdn.example.com/gallery-$idx.png"),
                    )
                assertTrue(imgFile != null && imgFile.isFile)
            }
            val imagesDir = checkNotNull(layout.itemImagesDir("art-gallery"))
            assertTrue(imagesDir.listFiles().orEmpty().none { it.name.endsWith(MEDIA_TMP_SUFFIX) })
        }

    @Test
    fun `cache hits skip external image fetch immutable server media re-download and redundant item detail fetch`() =
        runTest {
            env.settings.update {
                it.copy(serverUrl = "https://roche.tail1234.ts.net", bearerToken = "tok-perf")
            }
            val dao = env.database.dao()
            val cacheDir = File(tempDir, "skip_hits_cache")
            val layout = MediaStorageLayout(cacheDir)
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x01, 0x02, 0x03, 0x04)
            val cachedImgUrl = "https://cdn.example.com/already-cached.png"
            val missedImgUrl = "https://cdn.example.com/needs-download.png"
            checkNotNull(
                    layout.itemImageFile(
                        "art-hydrated",
                        diskCacheKey(cachedImgUrl),
                        createParent = true,
                    )
                )
                .writeBytes(pngBytes)

            // Pre-seed immutable server media file on disk for art-hydrated
            val existingMediaFile =
                checkNotNull(
                    MediaStorageLayout(cacheDir)
                        .itemMediaFile("art-hydrated", "media-immutable-1", createParent = true)
                )
            existingMediaFile.writeBytes(ByteArray(64) { 4 })

            dao.upsertItem(
                articleRow(
                    id = "art-hydrated",
                    contentHtml = """<p><img src="$cachedImgUrl"/><img src="$missedImgUrl"/></p>""",
                ),
                markDirty = false,
            )
            dao.upsertItem(
                podcastEpisodeRow("pod-with-audio", "pod-f", 1),
                markDirty = false,
            )
            dao.upsertItem(
                articleRow(id = "art-blank", contentHtml = null),
                markDirty = false,
            )

            val requestedUrls = CopyOnWriteArrayList<String>()
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse {
                        requestedUrls.add(request.url)
                        return when {
                            request.url.endsWith("/api/v1/items/art-hydrated/media") ->
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"media":[{"id":"media-immutable-1","item_id":"art-hydrated","media_type":"pdf","file_size":64}]}""",
                                )
                            request.url.endsWith("/api/v1/items/art-blank") ->
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"id":"art-blank","title":"Blank","url":"https://example.com/art-blank","content_html":"<p>Server Body</p>","content_type":"article","status":"unread","is_favorite":false,"created_at":"2026-06-01T10:00:00Z"}""",
                                )
                            request.url.endsWith("/media") ->
                                HttpResponse(statusCode = 200, body = """{"media":[]}""")
                            else -> HttpResponse(statusCode = 200, body = "", bodyBytes = pngBytes)
                        }
                    }

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        requestedUrls.add(request.url)
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeBytes(pngBytes)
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

            assertTrue(manager.setOfflineCacheState("art-hydrated", enabled = true))
            assertTrue(manager.setOfflineCacheState("pod-with-audio", enabled = true))
            assertTrue(manager.setOfflineCacheState("art-blank", enabled = true))

            // 1. Pre-cached external image was NEVER fetched; missed image WAS streamed and cached.
            assertFalse(cachedImgUrl in requestedUrls)
            assertTrue(missedImgUrl in requestedUrls)
            val missedFile = layout.itemImageFile("art-hydrated", diskCacheKey(missedImgUrl))
            assertTrue(missedFile != null && missedFile.isFile)

            // 2. Existing non-empty immutable server media file was NEVER re-downloaded.
            assertTrue(requestedUrls.none { it.endsWith("/api/v1/media/media-immutable-1") })

            // 3. fetchItemDetail skipped for article with contentHtml and podcast with audioUrl,
            //    but STILL called for article with blank contentHtml.
            assertTrue(requestedUrls.none { it.endsWith("/api/v1/items/art-hydrated") })
            assertTrue(requestedUrls.none { it.endsWith("/api/v1/items/pod-with-audio") })
            assertTrue(requestedUrls.any { it.endsWith("/api/v1/items/art-blank") })
            assertEquals("<p>Server Body</p>", dao.getItemById("art-blank")?.contentHtml)
        }

    @Test
    fun `incremental disk tracking scans once across batch downloads and quota eviction uses targeted DB queries`() =
        runTest {
            env.settings.update {
                it.copy(serverUrl = "https://roche.tail1234.ts.net", bearerToken = "tok-db")
            }
            val spyDao = SpyRocheDao(env.database.dao())
            val cacheDir = File(tempDir, "incremental_quota_cache")
            val itemsDir = File(cacheDir, ITEMS_SUBDIR).apply { mkdirs() }
            seedPodcastFeed(spyDao, "pod-quota")

            // Seed 2 pre-existing cached items (100B each, archived + older unread) + uncached row
            seedPreExistingCachedItem(spyDao, itemsDir, "old-archived", "archived", 100, 3_000L)
            seedPreExistingCachedItem(spyDao, itemsDir, "old-unread", "unread", 100, 1_000L)
            spyDao.upsertItem(articleRow("uncached-extra", contentHtml = "<p>x</p>"), false)

            // Seed 3 new podcast episodes (100B each -> 500B total > 320B quota -> must evict 2)
            for (i in 1..3) {
                spyDao.upsertItem(podcastEpisodeRow("ep-q-$i", "pod-quota", i), markDirty = false)
            }

            val scannerCalls = AtomicInteger(0)
            val transport =
                object : HttpTransport {
                    override suspend fun execute(request: HttpRequest): HttpResponse =
                        when {
                            request.url.endsWith("/api/v1/items/hyd-no-tags") ->
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"id":"hyd-no-tags","title":"No Tags","url":"https://example.com/nt","content_html":"<p>Body</p>","content_type":"article","status":"unread","is_favorite":false,"created_at":"2026-06-01T10:00:00Z","tag_names":[]}""",
                                )
                            request.url.endsWith("/api/v1/items/hyd-with-tags") ->
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"id":"hyd-with-tags","title":"With Tags","url":"https://example.com/wt","content_html":"<p>Body</p>","content_type":"article","status":"unread","is_favorite":false,"created_at":"2026-06-01T10:00:00Z","tag_names":["systems"]}""",
                                )
                            request.url.endsWith("/media") ->
                                HttpResponse(statusCode = 200, body = """{"media":[]}""")
                            else -> HttpResponse(statusCode = 404, body = "{}")
                        }

                    override suspend fun streamToFile(
                        request: HttpRequest,
                        targetFile: File,
                        maxBytes: Long,
                    ): Boolean {
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeBytes(ByteArray(100) { 3 })
                        return true
                    }
                }
            val manager =
                OfflineCacheManager(
                    dao = spyDao,
                    serverApi = tailnetServerApi(transport),
                    settings = env.settings,
                    writeLock = env.database.writeLock,
                    publicWebFetcher = PublicWebFetcher(transport),
                    cacheDir = cacheDir,
                    maxOfflineCacheBytes = 320L,
                    networkTierProvider = NetworkTierProvider { NetworkTier.WIFI },
                    diskUsageScanner = { root ->
                        scannerCalls.incrementAndGet()
                        scanCachedItemDirectories(root)
                    },
                )

            assertEquals(200L, manager.cachedBytesByEntryId().values.sum())
            assertEquals(1, scannerCalls.get())

            // Batch download 3 episodes -> enforces quota ONCE at end without re-scanning full
            // tree!
            manager.autoDownloadNewEpisodes()
            assertEquals(1, scannerCalls.get())
            assertEquals(300L, manager.cachedBytesByEntryId().values.sum())
            assertEquals(1, scannerCalls.get())
            assertFalse(File(itemsDir, "old-archived").exists())
            assertFalse(File(itemsDir, "old-unread").exists())

            // Quota eviction ran ONCE for the batch and queried targeted getEntryStatesByIds,
            // NEVER getAllEntryStates!
            assertEquals(0, spyDao.getAllEntryStatesCalls.get())
            assertEquals(1, spyDao.getEntryStatesByIdsCalls.get())

            // applyHydratedDetail skips getAllTombstones when tagNames is empty, calls it when
            // non-empty
            spyDao.upsertItem(articleRow("hyd-no-tags", contentHtml = null), markDirty = false)
            spyDao.upsertItem(articleRow("hyd-with-tags", contentHtml = null), markDirty = false)

            assertTrue(manager.setOfflineCacheState("hyd-no-tags", enabled = true))
            assertEquals(0, spyDao.getAllTombstonesCalls.get())

            assertTrue(manager.setOfflineCacheState("hyd-with-tags", enabled = true))
            assertEquals(1, spyDao.getAllTombstonesCalls.get())
        }
}

private class SpyRocheDao(private val delegate: RocheDao) : RocheDao by delegate {
    val getAllEntryStatesCalls = AtomicInteger(0)
    val getEntryStatesByIdsCalls = AtomicInteger(0)
    val getAllTombstonesCalls = AtomicInteger(0)

    override suspend fun getAllEntryStates(): List<EntryStateEntity> {
        getAllEntryStatesCalls.incrementAndGet()
        return delegate.getAllEntryStates()
    }

    override suspend fun getEntryStatesByIds(ids: List<String>): List<EntryStateEntity> {
        getEntryStatesByIdsCalls.incrementAndGet()
        return delegate.getEntryStatesByIds(ids)
    }

    override suspend fun getAllTombstones(): List<TombstoneEntity> {
        getAllTombstonesCalls.incrementAndGet()
        return delegate.getAllTombstones()
    }
}

private fun barrierStreamTransport(
    inFlight: AtomicInteger,
    peak: AtomicInteger,
    targetConcurrent: Int,
    gate: CompletableDeferred<Unit>,
    payload: ByteArray,
): HttpTransport =
    object : HttpTransport {
        override suspend fun execute(request: HttpRequest): HttpResponse =
            HttpResponse(statusCode = 200, body = "{}")

        override suspend fun streamToFile(
            request: HttpRequest,
            targetFile: File,
            maxBytes: Long,
        ): Boolean {
            val active = inFlight.incrementAndGet()
            peak.accumulateAndGet(active, ::maxOf)
            try {
                if (active >= targetConcurrent) {
                    gate.complete(Unit)
                }
                gate.await()
                targetFile.parentFile?.mkdirs()
                targetFile.writeBytes(payload)
                return true
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

private suspend fun seedPodcastFeed(dao: RocheDao, id: String) {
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

private fun podcastEpisodeRow(id: String, feedId: String, dayIndex: Int): InboxItemRow {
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

private fun articleRow(id: String, contentHtml: String?): InboxItemRow =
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
        contentType = "article",
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = "2026-06-01T10:00:00Z",
        createdAt = "2026-06-01T10:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
    )

private suspend fun seedPreExistingCachedItem(
    dao: RocheDao,
    itemsDir: File,
    id: String,
    status: String,
    sizeBytes: Int,
    mtimeMs: Long,
) {
    dao.upsertItem(
        articleRow(id = id, contentHtml = "<p>Cached</p>")
            .copy(
                status = status,
                isCachedOffline = true,
                readAt = if (status == "archived") "2026-06-02T00:00:00Z" else null,
            ),
        markDirty = false,
    )
    val dir = File(itemsDir, id).apply { mkdirs() }
    val file = File(dir, "blob.bin")
    file.writeBytes(ByteArray(sizeBytes) { 7 })
    file.setLastModified(mtimeMs)
    dir.setLastModified(mtimeMs)
}
