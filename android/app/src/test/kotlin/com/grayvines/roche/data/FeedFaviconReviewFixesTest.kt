package com.grayvines.roche.data

import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import com.grayvines.roche.core.stampEntryEditedHlc
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.discoverBestRasterFaviconOnDevice
import com.grayvines.roche.data.feeds.resolveFaviconHomepageUrl
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.updateFeedUrlGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.FAVICON_SNIFF_BYTES
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.drainStreamPrefix
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.media.FaviconWinnerCache
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.RocheImageSourcePipeline
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.components.resolvePodcastArtworkFallbackUrl
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FeedFaviconReviewFixesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `resolveFaviconHomepageUrl upgrades cleartext http default port and skips non-default port`() {
        assertEquals(
            "https://blog.example.org/posts",
            resolveFaviconHomepageUrl(
                feedType = "rss",
                feedUrl = "https://feeds.feedburner.com/Blog",
                siteUrl = "http://blog.example.org/posts",
            ),
        )
        assertEquals(
            "https://blog.example.org/",
            resolveFaviconHomepageUrl(
                feedType = "rss",
                feedUrl = "http://blog.example.org:80/rss.xml",
                siteUrl = null,
            ),
        )
        assertEquals(
            "https://fallback.example.org/",
            resolveFaviconHomepageUrl(
                feedType = "rss",
                feedUrl = "https://fallback.example.org/rss.xml",
                siteUrl = "http://badport.example.org:8080/",
            ),
        )
    }

    @Test
    fun `probeRasterFavicon rejects soft-404 and corrupt ICO payloads while accepting large valid PNG`() =
        runTest {
            val largePng =
                ByteArray(600_000).apply {
                    val header =
                        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
                    header.copyInto(this)
                }
            val validIco = byteArrayOf(0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x10, 0x10)
            val corruptTwoByteIco = byteArrayOf(0x00, 0x00)
            val fetcher = PublicWebFetcher { req ->
                when (req.url) {
                    "https://soft404.example.com/text.png" ->
                        HttpResponse(
                            statusCode = 200,
                            body = "",
                            headers = mapOf("Content-Type" to "image/png"),
                            bodyBytes = "Not Found".toByteArray(),
                        )
                    "https://soft404.example.com/json.ico" ->
                        HttpResponse(
                            statusCode = 200,
                            body = "",
                            headers = mapOf("Content-Type" to "application/octet-stream"),
                            bodyBytes = "{}".toByteArray(),
                        )
                    "https://soft404.example.com/comment-html.ico" ->
                        HttpResponse(
                            statusCode = 200,
                            body = "",
                            headers = mapOf("Content-Type" to "image/x-icon"),
                            bodyBytes = "<!-- proxy --><html><body>404</body></html>".toByteArray(),
                        )
                    "https://soft404.example.com/corrupt.ico" ->
                        HttpResponse(
                            statusCode = 200,
                            body = "",
                            headers = mapOf("Content-Type" to "image/x-icon"),
                            bodyBytes = corruptTwoByteIco,
                        )
                    "https://big.example.com/large-icon.png" ->
                        HttpResponse(
                            statusCode = 200,
                            body = "",
                            headers = mapOf("Content-Type" to "image/png"),
                            bodyBytes = largePng,
                        )
                    "https://big.example.com/favicon.ico" ->
                        HttpResponse(
                            statusCode = 200,
                            body = "",
                            headers = mapOf("Content-Type" to "application/ico"),
                            bodyBytes = validIco,
                        )
                    else -> HttpResponse(404, "")
                }
            }

            assertFalse(fetcher.probeRasterFavicon("https://soft404.example.com/text.png"))
            assertFalse(fetcher.probeRasterFavicon("https://soft404.example.com/json.ico"))
            assertFalse(fetcher.probeRasterFavicon("https://soft404.example.com/comment-html.ico"))
            assertFalse(fetcher.probeRasterFavicon("https://soft404.example.com/corrupt.ico"))
            assertTrue(fetcher.probeRasterFavicon("https://big.example.com/large-icon.png"))
            assertTrue(fetcher.probeRasterFavicon("https://big.example.com/favicon.ico"))

            val prefix = drainStreamPrefix(ByteArrayInputStream(largePng), FAVICON_SNIFF_BYTES)
            assertEquals(FAVICON_SNIFF_BYTES, prefix.size)

            val discovered =
                discoverBestRasterFaviconOnDevice(
                    publicWebFetcher = fetcher,
                    feedType = "rss",
                    feedUrl = "https://big.example.com/rss.xml",
                    siteUrl = "https://big.example.com/",
                    preDiscoveredIconUrl = "https://soft404.example.com/comment-html.ico",
                )
            assertEquals("https://big.example.com/favicon.ico", discovered)
        }

    @Test
    fun `LocalFeedPoller does not copy ico or svg feedThumbnailUrl onto individual items`() {
        val atomWithIco =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<feed xmlns="http://www.w3.org/2005/Atom">""",
                    """<title>Audio Blog</title>""",
                    """<icon>https://audioblog.example.com/favicon.ico</icon>""",
                    """<entry>""",
                    """<title>Narrated Post</title>""",
                    """<link rel="alternate" href="https://audioblog.example.com/p1"/>""",
                    """<link rel="enclosure" type="audio/mpeg" href="https://audioblog.example.com/p1.mp3"/>""",
                    """</entry>""",
                    """</feed>""",
                )
                .joinToString("\n")
        val icoBatch =
            LocalFeedPoller.parseFeedXml(
                xml = atomWithIco,
                feedUrl = "https://audioblog.example.com/atom.xml",
                feedType = "rss",
            )
        assertEquals("https://audioblog.example.com/favicon.ico", icoBatch.feedThumbnailUrl)
        assertNull(icoBatch.items.single().thumbnailUrl)

        val atomWithSvg = atomWithIco.replace("favicon.ico", "mark.svg")
        val svgBatch =
            LocalFeedPoller.parseFeedXml(
                xml = atomWithSvg,
                feedUrl = "https://audioblog.example.com/atom.xml",
                feedType = "rss",
            )
        assertEquals("https://audioblog.example.com/mark.svg", svgBatch.feedThumbnailUrl)
        assertNull(svgBatch.items.single().thumbnailUrl)

        val podWithCover =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>""",
                    """<title>Real Pod</title>""",
                    """<itunes:image href="https://cdn.example.com/show-cover.jpg"/>""",
                    """<item>""",
                    """<title>Ep 1</title>""",
                    """<link>https://pod.example.com/ep1</link>""",
                    """<enclosure url="https://cdn.example.com/ep1.mp3" type="audio/mpeg"/>""",
                    """</item></channel></rss>""",
                )
                .joinToString("\n")
        val podBatch =
            LocalFeedPoller.parseFeedXml(
                xml = podWithCover,
                feedUrl = "https://pod.example.com/rss.xml",
                feedType = "podcast",
            )
        assertEquals("https://cdn.example.com/show-cover.jpg", podBatch.items.single().thumbnailUrl)
    }

    @Test
    fun `updateFeedUrlGraph clears stale thumbnailUrl on RSS feed URL edits`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "rss-edit-1",
                    title = "Old Blog",
                    url = "https://old.example.com/rss.xml",
                    siteUrl = "https://old.example.com/",
                    feedType = "rss",
                    thumbnailUrl = "https://old.example.com/favicon.ico",
                )
            )
            assertEquals(
                "https://old.example.com/favicon.ico",
                dao.getEntryById("rss-edit-1")?.thumbnailUrl,
            )

            assertTrue(
                dao.updateFeedUrlGraph(
                    feedId = "rss-edit-1",
                    newFeedUrl = "https://new.example.org/atom.xml",
                )
            )
            assertNull(dao.getEntryById("rss-edit-1")?.thumbnailUrl)
            assertNull(dao.getFeedSourceById("rss-edit-1")?.siteUrl)
        }
    }

    @Test
    fun `PeerSyncInFeeds respects EXISTING_EDIT editedHlc, backfills blank thumb, and preserves on deferred collision`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val hlcBase = "001795000000000-0001-local"
                val hlcEdit = "001797000000000-0001-local"
                val hlcIncoming = "001796000000000-0001-srv"
                val hlcNewer = "001799000000000-0001-srv"

                // 1. EXISTING_EDIT protects non-blank thumbnailUrl while backfilling blank thumb
                dao.upsertFeed(
                    FeedRow(
                        id = "feed-edited-sync",
                        title = "Edited Blog",
                        url = "https://edited.example.com/rss.xml",
                        siteUrl = "https://edited.example.com/",
                        feedType = "rss",
                        thumbnailUrl = "https://edited.example.com/custom.png",
                    ),
                    hlcOverride = hlcBase,
                )
                val entry1 = dao.getEntryById("feed-edited-sync")!!
                dao.upsertEntry(
                    entry1.copy(
                        metadataJson = stampEntryEditedHlc(entry1.metadataJson, hlcEdit),
                        hlc = hlcEdit,
                    )
                )
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "feed-edited-sync",
                                        kind = "publication",
                                        title = "Edited Blog",
                                        thumbnailUrl = "https://edited.example.com/other.png",
                                        hlc = hlcNewer,
                                        feedSource =
                                            SyncFeedSourceDto(
                                                feedUrl = "https://edited.example.com/rss.xml",
                                                sourceType = "rss",
                                                siteUrl = "https://edited.example.com/",
                                                hlc = hlcNewer,
                                            ),
                                    )
                                ),
                        ),
                )
                assertEquals(
                    "https://edited.example.com/custom.png",
                    dao.getEntryById("feed-edited-sync")?.thumbnailUrl,
                )

                // 2. Blank stored thumbnail ("   ") gets backfilled even when incoming HLC is older
                dao.upsertFeed(
                    FeedRow(
                        id = "feed-blank-thumb",
                        title = "Blank Thumb",
                        url = "https://blank.example.com/rss.xml",
                        feedType = "rss",
                    ),
                    hlcOverride = hlcEdit,
                )
                val blankEntry = dao.getEntryById("feed-blank-thumb")!!
                dao.upsertEntry(blankEntry.copy(thumbnailUrl = "   ", hlc = hlcEdit))
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "feed-blank-thumb",
                                        kind = "publication",
                                        title = "Blank Thumb",
                                        thumbnailUrl = "https://blank.example.com/favicon.ico",
                                        hlc = hlcIncoming,
                                        feedSource =
                                            SyncFeedSourceDto(
                                                feedUrl = "https://blank.example.com/rss.xml",
                                                sourceType = "rss",
                                                hlc = hlcIncoming,
                                            ),
                                    )
                                ),
                        ),
                )
                assertEquals(
                    "https://blank.example.com/favicon.ico",
                    dao.getEntryById("feed-blank-thumb")?.thumbnailUrl,
                )

                // 3. Deferred URL collision preserves existing siteUrl and thumbnailUrl
                dao.upsertFeed(
                    FeedRow(
                        id = "feed-owner",
                        title = "Owner",
                        url = "https://target.example.com/rss.xml",
                        siteUrl = "https://target.example.com/",
                        feedType = "rss",
                    ),
                    hlcOverride = hlcBase,
                )
                dao.upsertFeed(
                    FeedRow(
                        id = "feed-mover",
                        title = "Mover",
                        url = "https://mover.example.com/rss.xml",
                        siteUrl = "https://mover.example.com/",
                        feedType = "rss",
                        thumbnailUrl = "https://mover.example.com/icon.png",
                    ),
                    hlcOverride = hlcBase,
                )
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "feed-mover",
                                        kind = "publication",
                                        title = "Mover",
                                        thumbnailUrl = "https://target.example.com/icon.png",
                                        hlc = hlcNewer,
                                        feedSource =
                                            SyncFeedSourceDto(
                                                feedUrl = "https://target.example.com/rss.xml",
                                                sourceType = "rss",
                                                siteUrl = "https://target.example.com/",
                                                hlc = hlcNewer,
                                            ),
                                    )
                                ),
                        ),
                )
                assertEquals(
                    "https://mover.example.com/",
                    dao.getFeedSourceById("feed-mover")?.siteUrl,
                )
                assertEquals(
                    "https://mover.example.com/icon.png",
                    dao.getEntryById("feed-mover")?.thumbnailUrl,
                )
            }
        }

    @Test
    fun `resolvePodcastArtworkFallbackUrl excludes ico, svg, DDG, and non-podcast blog favicons`() {
        fun sampleAudioEntry(
            entryKind: EntryKind,
            thumbnailUrl: String? = null,
            feedThumbnailUrl: String? = null,
        ): InboxEntry =
            InboxEntry(
                id = "ep-1",
                feedId = "f-1",
                feedTitle = "Show",
                title = "Episode",
                url = "https://show.example.com/ep1",
                author = null,
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = ContentType.AUDIO,
                status = ItemStatus.UNREAD,
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = null,
                createdAt = "2026-06-01T10:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = "30m",
                tags = emptyList(),
                thumbnailUrl = thumbnailUrl,
                audioUrl = "https://show.example.com/ep1.mp3",
                entryKind = entryKind,
                feedThumbnailUrl = feedThumbnailUrl,
                feedSiteUrl = "https://show.example.com/",
            )

        assertEquals(
            "https://cdn.example.com/ep-art.jpg",
            resolvePodcastArtworkFallbackUrl(
                sampleAudioEntry(
                    EntryKind.PODCAST_EPISODE,
                    thumbnailUrl = "https://cdn.example.com/ep-art.jpg",
                    feedThumbnailUrl = "https://cdn.example.com/show.jpg",
                )
            ),
        )
        assertEquals(
            "https://cdn.example.com/show.jpg",
            resolvePodcastArtworkFallbackUrl(
                sampleAudioEntry(
                    EntryKind.PODCAST_EPISODE,
                    feedThumbnailUrl = "https://cdn.example.com/show.jpg",
                )
            ),
        )
        assertNull(
            resolvePodcastArtworkFallbackUrl(
                sampleAudioEntry(
                    EntryKind.PODCAST_EPISODE,
                    feedThumbnailUrl = "https://show.example.com/favicon.ico",
                )
            )
        )
        assertNull(
            resolvePodcastArtworkFallbackUrl(
                sampleAudioEntry(
                    EntryKind.PODCAST_EPISODE,
                    feedThumbnailUrl = "https://icons.duckduckgo.com/ip3/show.example.com.ico",
                )
            )
        )
        assertNull(
            resolvePodcastArtworkFallbackUrl(
                sampleAudioEntry(
                    EntryKind.ARTICLE,
                    feedThumbnailUrl = "https://blog.example.com/apple-touch-icon.png",
                )
            )
        )
    }

    @Test
    fun `FaviconWinnerCache reloads winning favicon from Coil DiskCache after RAM eviction without re-probing 404`() =
        runTest {
            val env = TestRocheEnv(tempDir, "favicon_disk_reload.preferences_pb")
            val cacheDir = File(tempDir, "favicon-coil-disk-cache")
            val diskCache =
                DiskCache.Builder()
                    .directory(cacheDir.toOkioPath())
                    .maxSizeBytes(1024L * 1024L)
                    .build()
            val badHits = AtomicInteger(0)
            val goodHits = AtomicInteger(0)
            val badUrl = "https://disksite.example.com/favicon.ico"
            val goodUrl = "https://disksite.example.com/apple-touch-icon.png"
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val winnerCache = FaviconWinnerCache()
            val pipeline =
                RocheImageSourcePipeline(
                    mediaStorageLayout = MediaStorageLayout(null),
                    serverApi = RocheServerApi { HttpResponse(404, "") },
                    settings = env.settings,
                )

            suspend fun loadFromDiskOrNetwork(url: String): String? {
                val model = RocheImageModel.PublicImage(url)
                val res = runCatching {
                    pipeline.fetchPublicImage(model, diskCache) { diskKey ->
                        val bytes =
                            when (url) {
                                badUrl -> {
                                    badHits.incrementAndGet()
                                    null
                                }
                                goodUrl -> {
                                    goodHits.incrementAndGet()
                                    pngBytes
                                }
                                else -> {
                                    null
                                }
                            } ?: throw IOException("HTTP 404")
                        val editor = checkNotNull(diskCache.openEditor(diskKey))
                        diskCache.fileSystem.write(editor.data) { write(bytes) }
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
                pipeline.recordOutcome(model, res.isSuccess, res.exceptionOrNull()) { diskCache }
                val source = (res.getOrNull() as? SourceFetchResult)?.source ?: return null
                return source.use { "bmp:${it.source().readByteArray().size}" }
            }

            suspend fun resolveFirst(candidates: List<String>): String? {
                for (candidate in winnerCache.orderedCandidates(candidates)) {
                    val loaded = loadFromDiskOrNetwork(candidate)
                    if (loaded != null) {
                        winnerCache.rememberWinner(candidates, candidate)
                        return loaded
                    }
                    winnerCache.clearIfMatches(candidates, candidate)
                }
                return null
            }

            try {
                val candidates = listOf(badUrl, goodUrl)
                val first = resolveFirst(candidates)
                assertNotNull(first)
                assertEquals(1, badHits.get())
                assertEquals(1, goodHits.get())

                // Simulating RAM eviction: reloading candidates hits goodUrl directly from Coil's
                // DiskCache with ZERO network calls to badUrl or goodUrl
                val reloaded = resolveFirst(candidates)
                assertEquals(first, reloaded)
                assertEquals(1, badHits.get())
                assertEquals(1, goodHits.get())
            } finally {
                diskCache.shutdown()
                env.close()
            }
        }
}
