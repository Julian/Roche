package com.grayvines.roche.data

import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import com.grayvines.roche.core.stampEntryEditedHlc
import com.grayvines.roche.data.feeds.FeedFaviconDiscoveryCooldown
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.media.FAILED_RETRY_COOLDOWN_MS
import com.grayvines.roche.media.FaviconWinnerCache
import com.grayvines.roche.media.ImageFailureTracker
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.RocheImageSourcePipeline
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FeedFaviconDiscoveryAndLoaderTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `discoverFeedFromUrl and discoverAndSubscribeFeed persist siteUrl and verified siteFaviconUrl`() =
        runTest {
            val env = TestRocheEnv(tempDir, "favicon_disc.preferences_pb")
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val blogHtml =
                listOf(
                        """<html><head>""",
                        """<title>Systems Notes</title>""",
                        """<link rel="icon" type="image/svg+xml" href="/mark.svg">""",
                        """<link rel="apple-touch-icon" sizes="128x128" href="/dead-128.png">""",
                        """<link rel="apple-touch-icon" sizes="180x180" href="/apple-180.png">""",
                        """<link rel="alternate" type="application/rss+xml" href="/feed.xml">""",
                        """</head><body></body></html>""",
                    )
                    .joinToString("\n")
            val rssXml =
                listOf(
                        """<?xml version="1.0" encoding="UTF-8"?>""",
                        """<rss version="2.0"><channel>""",
                        """<title>Systems Notes</title>""",
                        """<link>https://systems.example.com/</link>""",
                        """<item><title>Post 1</title><link>https://systems.example.com/p1</link></item>""",
                        """</channel></rss>""",
                    )
                    .joinToString("\n")
            val fetcher = PublicWebFetcher { req ->
                when (req.url) {
                    "https://systems.example.com" -> HttpResponse(200, blogHtml)
                    "https://systems.example.com/feed.xml" -> HttpResponse(200, rssXml)
                    "https://systems.example.com/apple-180.png" ->
                        HttpResponse(
                            statusCode = 200,
                            body = "",
                            headers = mapOf("Content-Type" to "image/png"),
                            bodyBytes = pngBytes,
                        )
                    else -> HttpResponse(404, "")
                }
            }
            try {
                val discovered = discoverFeedFromUrl(fetcher, "systems.example.com").getOrThrow()
                assertEquals("https://systems.example.com/feed.xml", discovered.feedUrl)
                assertEquals("https://systems.example.com/", discovered.siteUrl)
                assertEquals("https://systems.example.com/apple-180.png", discovered.thumbnailUrl)

                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = fetcher.transport,
                    )
                assertTrue(repo.feeds.discoverAndSubscribeFeed("systems.example.com").isSuccess)
                val feed = env.database.dao().getAllFeeds().single()
                assertEquals("https://systems.example.com/", feed.siteUrl)
                assertEquals("https://systems.example.com/apple-180.png", feed.thumbnailUrl)
            } finally {
                env.close()
            }
        }

    @Test
    fun `LocalFeedPoller persists feedThumbnailUrl from XML and respects user editedHlc`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val xmlWithIcon =
                    listOf(
                            """<?xml version="1.0" encoding="UTF-8"?>""",
                            """<feed xmlns="http://www.w3.org/2005/Atom">""",
                            """<title>Notes</title>""",
                            """<link rel="alternate" href="https://notes.example.com/"/>""",
                            """<icon>https://notes.example.com/favicon.ico</icon>""",
                            """<entry><title>First</title><link href="https://notes.example.com/first"/></entry>""",
                            """</feed>""",
                        )
                        .joinToString("\n")
                val fetcher = PublicWebFetcher { req ->
                    if (req.url == "https://notes.example.com/atom.xml") {
                        HttpResponse(200, xmlWithIcon)
                    } else {
                        HttpResponse(404, "")
                    }
                }

                val feed1 =
                    FeedRow(
                        id = "feed-unedited",
                        title = "Notes",
                        url = "https://notes.example.com/atom.xml",
                        siteUrl = null,
                        feedType = "rss",
                    )
                dao.upsertFeed(feed1, markDirty = false)

                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = feed1,
                            localPeerId = "peer-1",
                            writeLock = managed.database.writeLock,
                            faviconCooldown = FeedFaviconDiscoveryCooldown(),
                        )
                        .isSuccess
                )

                val after = dao.getFeedById("feed-unedited")!!
                assertEquals("https://notes.example.com/", after.siteUrl)
                assertEquals("https://notes.example.com/favicon.ico", after.thumbnailUrl)
                assertTrue(dao.getEntryById("feed-unedited")!!.isLocalDirty)

                // User-edited feed entry must NOT have thumbnailUrl overwritten by polling
                val feed2 =
                    FeedRow(
                        id = "feed-edited",
                        title = "Custom Notes",
                        url = "https://notes.example.com/atom.xml",
                        siteUrl = "https://notes.example.com/",
                        feedType = "rss",
                    )
                dao.deleteFeedSourceById("feed-unedited")
                dao.upsertFeed(feed2, markDirty = false)
                val editedEntry = dao.getEntryById("feed-edited")!!
                dao.upsertEntry(
                    editedEntry.copy(
                        metadataJson =
                            stampEntryEditedHlc(
                                editedEntry.metadataJson,
                                "001799000000000-0001-peer-1",
                            )
                    )
                )

                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = feed2,
                            localPeerId = "peer-1",
                            writeLock = managed.database.writeLock,
                            faviconCooldown = FeedFaviconDiscoveryCooldown(),
                        )
                        .isSuccess
                )

                assertNull(dao.getEntryById("feed-edited")?.thumbnailUrl)
            }
        }

    @Test
    fun `LocalFeedPoller discovers homepage raster favicon and caches misses in cooldown`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val rssNoIcon =
                    listOf(
                            """<?xml version="1.0" encoding="UTF-8"?>""",
                            """<rss version="2.0"><channel>""",
                            """<title>Essay Site</title>""",
                            """<link>http://essays.example.org/</link>""",
                            """<item><title>E1</title><link>https://essays.example.org/e1</link></item>""",
                            """</channel></rss>""",
                        )
                        .joinToString("\n")
                val homepageHtml =
                    listOf(
                            """<html><head>""",
                            """<link rel="icon" type="image/svg+xml" href="/mark.svg">""",
                            """<link rel="icon" sizes="96x96" href="http://essays.example.org/icon-96.png">""",
                            """</head><body></body></html>""",
                        )
                        .joinToString("\n")
                val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
                val fetcher = PublicWebFetcher { req ->
                    when (req.url) {
                        "https://essays.example.org/rss.xml" -> HttpResponse(200, rssNoIcon)
                        "https://essays.example.org/" -> HttpResponse(200, homepageHtml)
                        "https://essays.example.org/icon-96.png" ->
                            HttpResponse(
                                statusCode = 200,
                                body = "",
                                headers = mapOf("Content-Type" to "image/png"),
                                bodyBytes = pngBytes,
                            )
                        else -> HttpResponse(404, "")
                    }
                }

                val feed =
                    FeedRow(
                        id = "feed-home-disc",
                        title = "Essay Site",
                        url = "https://essays.example.org/rss.xml",
                        siteUrl = null,
                        feedType = "rss",
                    )
                dao.upsertFeed(feed, markDirty = false)

                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = feed,
                            localPeerId = "peer-1",
                            writeLock = managed.database.writeLock,
                            faviconCooldown = FeedFaviconDiscoveryCooldown(),
                        )
                        .isSuccess
                )

                assertEquals(
                    "https://essays.example.org/icon-96.png",
                    dao.getEntryById("feed-home-disc")?.thumbnailUrl,
                )

                // Feed with no working favicon records a miss so second poll does not re-probe
                val homeHits = AtomicInteger(0)
                val emptyFetcher = PublicWebFetcher { req ->
                    when (req.url) {
                        "https://noicon.example.org/rss.xml" -> {
                            HttpResponse(
                                200,
                                """<rss version="2.0"><channel><title>Plain</title>""" +
                                    """<link>https://noicon.example.org/</link></channel></rss>""",
                            )
                        }
                        "https://noicon.example.org/" -> {
                            homeHits.incrementAndGet()
                            HttpResponse(200, "<html><head></head><body>Hi</body></html>")
                        }
                        else -> {
                            HttpResponse(404, "")
                        }
                    }
                }
                val cooldown = FeedFaviconDiscoveryCooldown()
                val noIconFeed =
                    FeedRow(
                        id = "feed-no-icon",
                        title = "Plain",
                        url = "https://noicon.example.org/rss.xml",
                        siteUrl = "https://noicon.example.org/",
                        feedType = "rss",
                    )
                dao.upsertFeed(noIconFeed, markDirty = false)

                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = emptyFetcher,
                            feed = noIconFeed,
                            localPeerId = "peer-1",
                            writeLock = managed.database.writeLock,
                            faviconCooldown = cooldown,
                        )
                        .isSuccess
                )
                assertEquals(1, homeHits.get())
                assertNull(dao.getEntryById("feed-no-icon")?.thumbnailUrl)

                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = emptyFetcher,
                            feed = dao.getFeedById("feed-no-icon")!!,
                            localPeerId = "peer-1",
                            writeLock = managed.database.writeLock,
                            faviconCooldown = cooldown,
                        )
                        .isSuccess
                )
                assertEquals(1, homeHits.get(), "cooldown must suppress repeated homepage probes")
            }
        }

    @Test
    fun `FaviconWinnerCache walks multi-candidate favicons and prevents 404 retry storms once cached`() =
        runTest {
            val env = TestRocheEnv(tempDir, "favicon_loader.preferences_pb")
            var nowMs = 1_000_000L
            val badHits = AtomicInteger(0)
            val goodHits = AtomicInteger(0)
            val upgradedHits = AtomicInteger(0)
            val goodUrl = "https://blog.example.com/apple-touch-icon.png"
            val badUrl = "https://blog.example.com/favicon.ico"
            val ddgUrl = "https://icons.duckduckgo.com/ip3/blog.example.com.ico"
            val upgradedUrl = "https://blog.example.com/icon-180.png"
            val fakeImageBytes = byteArrayOf(0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x10, 0x10)
            val diskCache =
                DiskCache.Builder()
                    .directory(File(tempDir, "favicon_coil_cache").toOkioPath())
                    .maxSizeBytes(1024L * 1024L)
                    .build()
            val failureTracker = ImageFailureTracker(clockMs = { nowMs })
            val winnerCache = FaviconWinnerCache()
            val pipeline =
                RocheImageSourcePipeline(
                    mediaStorageLayout = MediaStorageLayout(null),
                    serverApi = RocheServerApi { HttpResponse(404, "") },
                    settings = env.settings,
                    failureTracker = failureTracker,
                )

            suspend fun loadFaviconCandidate(url: String): String? {
                val model = RocheImageModel.PublicImage(url)
                val result = runCatching {
                    pipeline.fetchPublicImage(model, diskCache) { diskKey ->
                        val payload =
                            when (url) {
                                badUrl -> {
                                    badHits.incrementAndGet()
                                    null
                                }
                                goodUrl -> {
                                    goodHits.incrementAndGet()
                                    fakeImageBytes
                                }
                                upgradedUrl -> {
                                    upgradedHits.incrementAndGet()
                                    fakeImageBytes
                                }
                                else -> {
                                    null
                                }
                            } ?: throw IOException("HTTP 404")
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
                pipeline.recordOutcome(model, result.isSuccess, result.exceptionOrNull()) {
                    diskCache
                }
                val src = (result.getOrNull() as? SourceFetchResult)?.source ?: return null
                return src.use { "bmp:${it.source().readByteArray().size}" }
            }

            suspend fun resolveFirst(candidates: List<String>): String? {
                for (candidate in winnerCache.orderedCandidates(candidates)) {
                    val loaded = loadFaviconCandidate(candidate)
                    if (loaded != null) {
                        winnerCache.rememberWinner(candidates, candidate)
                        return loaded
                    }
                    winnerCache.clearIfMatches(candidates, candidate)
                }
                return null
            }

            try {
                val candidates = listOf(badUrl, goodUrl, ddgUrl)
                val first = resolveFirst(candidates)
                assertNotNull(first)
                assertEquals(1, badHits.get())
                assertEquals(1, goodHits.get())
                assertEquals(goodUrl, winnerCache.orderedCandidates(candidates).first())

                // Immediate cache hit reloads winner without re-probing 404
                assertEquals(first, resolveFirst(candidates))
                assertEquals(1, badHits.get())
                assertEquals(1, goodHits.get())

                // Even after FAILED_RETRY_COOLDOWN_MS elapses, winner stays memorized -> ZERO 404
                // retry storm
                nowMs += FAILED_RETRY_COOLDOWN_MS + 10_000L
                assertEquals(first, resolveFirst(candidates))
                assertEquals(
                    1,
                    badHits.get(),
                    "must never re-fetch 404 candidate once winner cached",
                )
                assertEquals(1, goodHits.get())

                // Prepending a newly discovered stored icon tries it once without re-hitting badUrl
                val upgradedCandidates = listOf(upgradedUrl, badUrl, goodUrl, ddgUrl)
                assertNotNull(resolveFirst(upgradedCandidates))
                assertEquals(1, upgradedHits.get())
                assertEquals(1, badHits.get())
                assertEquals(upgradedUrl, winnerCache.orderedCandidates(upgradedCandidates).first())
            } finally {
                diskCache.shutdown()
                env.close()
            }
        }
}
