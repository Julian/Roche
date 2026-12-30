package com.grayvines.roche.data

import android.content.Intent
import com.grayvines.roche.ShareReceiveActivity
import com.grayvines.roche.ShareTarget
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.convergeEarlierCreatedAtIso
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.parseSqliteOrRfc3339Instant
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.ParsedFeedBatch
import com.grayvines.roche.data.feeds.PodcastChapterFetchCooldown
import com.grayvines.roche.data.feeds.commitAntennaPodBackupWithOutcome
import com.grayvines.roche.data.feeds.fetchAndCachePodcastChaptersIfNeeded
import com.grayvines.roche.data.feeds.parseOpmlDocument
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.updateFeedTypeGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.isAllowedOpmlFilePath
import com.grayvines.roche.playback.extractPodcastTranscriptUrl
import com.grayvines.roche.playback.parseMetadataJsonChapters
import com.grayvines.roche.readBoundedOpmlText
import com.grayvines.roche.resolveShareTarget
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ConnectException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PodcastParitySyncAndOpmlImportTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `AntennaPod import promotes existing RSS feed and playable episodes to Podcast while keeping media-less articles`() =
        runTest {
            val env = TestRocheEnv(tempDir, "antennapod_rss_promote.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://legacy.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                dao.upsertFeed(
                    FeedRow(
                        id = feedId,
                        title = "Legacy Cast",
                        url = feedUrl,
                        feedType = "rss",
                        fetchFullContent = true,
                    ),
                    markDirty = false,
                )
                // Existing playable episode previously classified as article
                dao.upsertItem(
                    sampleItemRow(
                        id = "ep-playable",
                        feedId = feedId,
                        feedTitle = "Legacy Cast",
                        title = "Legacy Episode 1",
                        url = "https://legacy.example.com/ep1",
                        contentType = "article",
                        entryKind = "article",
                        audioUrl = "https://cdn.legacy.example.com/ep1.mp3",
                    ),
                    markDirty = false,
                )
                // Existing media-less RSS article in the same feed
                dao.upsertItem(
                    sampleItemRow(
                        id = "rss-article",
                        feedId = feedId,
                        feedTitle = "Legacy Cast",
                        title = "Show Announcement Post",
                        url = "https://legacy.example.com/post",
                        contentType = "article",
                        entryKind = "article",
                        audioUrl = null,
                    ),
                    markDirty = false,
                )

                val backupFile = buildLegacyMinimalAntennaPodFixture(File(tempDir, "legacy.db"))
                commitAntennaPodBackupWithOutcome(
                    database = env.database,
                    backupFile = backupFile,
                    nodeId = "phone-1",
                )

                val promotedFeed = requireNotNull(dao.getFeedById(feedId))
                assertEquals("podcast", promotedFeed.feedType)
                assertFalse(promotedFeed.fetchFullContent)
                assertEquals("podcast", dao.getEntryById(feedId)?.kind)

                val promotedEp = requireNotNull(dao.getItemById("ep-playable"))
                assertEquals("podcast_episode", promotedEp.entryKind)
                assertEquals("audio", promotedEp.contentType)

                val plainArticle = requireNotNull(dao.getItemById("rss-article"))
                assertEquals("article", plainArticle.entryKind)
                assertEquals("article", plainArticle.contentType)

                // Re-importing the same AntennaPod backup is idempotent (0 updates)
                val secondImport =
                    commitAntennaPodBackupWithOutcome(
                        database = env.database,
                        backupFile = backupFile,
                        nodeId = "phone-1",
                    )
                assertEquals(0, secondImport.report.feedsUpdated)
                assertEquals(0, secondImport.report.episodesUpdated)
            } finally {
                env.close()
            }
        }

    @Test
    fun `updateFeedTypeGraph and incoming peer-sync feed type change clear fetchFullContent and reclassify items`() =
        runTest {
            val env = TestRocheEnv(tempDir, "feed_type_parity.preferences_pb")
            try {
                val dao = env.database.dao()

                // 1. Local updateFeedTypeGraph RSS -> Podcast clears fetchFullContent &
                // reclassifies
                val localFeedId = deterministicFeedId("https://local.example.com/rss.xml")
                dao.upsertFeed(
                    FeedRow(
                        id = localFeedId,
                        title = "Local Feed",
                        url = "https://local.example.com/rss.xml",
                        feedType = "rss",
                        fetchFullContent = true,
                    )
                )
                dao.upsertItem(
                    sampleItemRow(
                        id = "local-ep",
                        feedId = localFeedId,
                        feedTitle = "Local Feed",
                        title = "Audio Post",
                        url = "https://local.example.com/ep1",
                        contentType = "article",
                        entryKind = "article",
                        audioUrl = "https://cdn.local.example.com/ep1.mp3",
                    )
                )
                // Shared-URL episode whose urlMatchKey was deliberately nulled must keep null!
                dao.upsertEntryPreservingMatchKey(
                    dao.getEntryById("local-ep")!!.copy(urlMatchKey = null)
                )

                dao.updateFeedTypeGraph(localFeedId, "podcast")
                val localAfter = requireNotNull(dao.getFeedById(localFeedId))
                assertEquals("podcast", localAfter.feedType)
                assertFalse(localAfter.fetchFullContent)
                assertEquals("podcast_episode", dao.getItemById("local-ep")?.entryKind)
                assertEquals("audio", dao.getItemById("local-ep")?.contentType)
                assertNull(dao.getEntryById("local-ep")?.urlMatchKey)

                // 2. Incoming peer-sync RSS -> Podcast clears fetchFullContent & reclassifies
                // without
                // marking local items dirty
                val syncUrl = "https://sync-pod.example.com/rss.xml"
                val syncFeedId = deterministicFeedId(syncUrl)
                val baseHlc = HlcTimestamp.create(1_780_000_000_000L, 1, "server").encode()
                val newerHlc = HlcTimestamp.create(1_780_000_060_000L, 1, "server").encode()
                dao.upsertFeed(
                    FeedRow(
                        id = syncFeedId,
                        title = "Synced Feed",
                        url = syncUrl,
                        feedType = "rss",
                        fetchFullContent = true,
                    ),
                    markDirty = false,
                    hlcOverride = baseHlc,
                )
                dao.upsertItem(
                    sampleItemRow(
                        id = "sync-ep",
                        feedId = syncFeedId,
                        feedTitle = "Synced Feed",
                        title = "Synced Ep",
                        url = "https://sync-pod.example.com/ep1",
                        contentType = "article",
                        entryKind = "article",
                        audioUrl = "https://cdn.sync-pod.example.com/ep1.mp3",
                    ),
                    markDirty = false,
                    hlcOverride = baseHlc,
                )

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server",
                            syncSeq = 1,
                            serverHlc = newerHlc,
                            syncTimestamp = "2026-11-20T00:01:00Z",
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = syncFeedId,
                                        kind = "podcast",
                                        title = "Synced Feed",
                                        hlc = newerHlc,
                                        feedSource =
                                            SyncFeedSourceDto(
                                                feedUrl = syncUrl,
                                                sourceType = "podcast",
                                                feedTitle = "Synced Feed",
                                                fetchFullContent = true,
                                                isActive = true,
                                                hlc = newerHlc,
                                            ),
                                    )
                                ),
                        ),
                )

                val syncedFeed = requireNotNull(dao.getFeedById(syncFeedId))
                assertEquals("podcast", syncedFeed.feedType)
                assertFalse(syncedFeed.fetchFullContent)
                val syncedEp = requireNotNull(dao.getItemById("sync-ep"))
                assertEquals("podcast_episode", syncedEp.entryKind)
                assertEquals("audio", syncedEp.contentType)
                assertFalse(dao.getEntryById("sync-ep")!!.isLocalDirty)
            } finally {
                env.close()
            }
        }

    @Test
    fun `podcast poll upgrades stale site favicon to itunes cover art while respecting user edit and blank cover`() {
        val podcastFeed =
            FeedRow(
                id = "pod-art",
                title = "Art Cast",
                url = "https://art.example.com/rss.xml",
                siteUrl = "https://art.example.com",
                feedType = "podcast",
                thumbnailUrl = "https://art.example.com/favicon.png",
            )
        val batchWithCover =
            ParsedFeedBatch(
                title = "Art Cast",
                description = null,
                language = null,
                siteUrl = "https://art.example.com",
                items = emptyList(),
                feedThumbnailUrl = "https://cdn.example.com/cover.jpg",
            )
        val upgraded =
            LocalFeedPoller.buildUpdatedPolledFeed(
                feed = podcastFeed,
                batch = batchWithCover,
                nowIso = "2026-06-01T12:00:00Z",
                localPeerId = "phone-1",
                syncableFeed = true,
                allowAutoThumbnail = true,
            )
        assertEquals("https://cdn.example.com/cover.jpg", upgraded.thumbnailUrl)

        val preservedWhenUserEdited =
            LocalFeedPoller.buildUpdatedPolledFeed(
                feed = podcastFeed,
                batch = batchWithCover,
                nowIso = "2026-06-01T12:00:00Z",
                localPeerId = "phone-1",
                syncableFeed = true,
                allowAutoThumbnail = false,
            )
        assertEquals("https://art.example.com/favicon.png", preservedWhenUserEdited.thumbnailUrl)

        val preservedWhenBlankCover =
            LocalFeedPoller.buildUpdatedPolledFeed(
                feed = podcastFeed,
                batch = batchWithCover.copy(feedThumbnailUrl = null),
                nowIso = "2026-06-01T12:00:00Z",
                localPeerId = "phone-1",
                syncableFeed = true,
                allowAutoThumbnail = true,
            )
        assertEquals("https://art.example.com/favicon.png", preservedWhenBlankCover.thumbnailUrl)
    }

    @Test
    fun `OPML ACTION_VIEW routing, non-UTF-8 bounded decoding, private path blocking, and local-first paired export`() =
        runTest {
            assertEquals(
                ShareTarget.IMPORT_OPML,
                resolveShareTarget(
                    action = Intent.ACTION_VIEW,
                    componentClass =
                        "com.grayvines.roche${ShareReceiveActivity.VIEW_IMPORT_OPML_ALIAS_SUFFIX}",
                ),
            )
            assertFalse(
                isAllowedOpmlFilePath(
                    canonicalPath = "/data/user/0/com.grayvines.roche/databases/roche.db",
                    blockedPrivateDirs = listOf("/data/user/0/com.grayvines.roche"),
                )
            )
            assertFalse(
                isAllowedOpmlFilePath(
                    canonicalPath = "/proc/self/environ",
                    blockedPrivateDirs = emptyList(),
                )
            )
            assertFalse(
                isAllowedOpmlFilePath(
                    canonicalPath = "/sys/kernel/notes",
                    blockedPrivateDirs = emptyList(),
                )
            )
            assertTrue(
                isAllowedOpmlFilePath(
                    canonicalPath = "/storage/emulated/0/Download/subs.opml",
                    blockedPrivateDirs = listOf("/data/user/0/com.grayvines.roche"),
                )
            )

            // Strict OPML validation rejects plain text, RSS XML, and truncated OPML cleanly
            assertThrows(IllegalArgumentException::class.java) {
                parseOpmlDocument("plain text is not opml")
            }
            assertThrows(IllegalArgumentException::class.java) {
                parseOpmlDocument(
                    """<rss version="2.0"><channel><title>Not OPML</title></channel></rss>"""
                )
            }
            assertThrows(IllegalArgumentException::class.java) {
                parseOpmlDocument("""<opml version="2.0"><body><outline text="Unclosed""")
            }

            // UTF-16 LE with BOM decodes cleanly
            val utf16Xml =
                """<?xml version="1.0" encoding="UTF-16"?><opml version="2.0"><body><outline text="Café" xmlUrl="https://cafe.example.com/rss.xml"/></body></opml>"""
            val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
            val utf16Bytes = bom + utf16Xml.toByteArray(StandardCharsets.UTF_16LE)
            val decodedUtf16 = readBoundedOpmlText(ByteArrayInputStream(utf16Bytes)).getOrThrow()
            assertTrue(decodedUtf16.contains("Café"))

            // ISO-8859-1 XML prolog decodes cleanly
            val latin1Xml =
                """<?xml version="1.0" encoding="ISO-8859-1"?><opml version="2.0"><body><outline text="Über" xmlUrl="https://uber.example.com/rss.xml"/></body></opml>"""
            val latin1Bytes = latin1Xml.toByteArray(StandardCharsets.ISO_8859_1)
            val decodedLatin1 = readBoundedOpmlText(ByteArrayInputStream(latin1Bytes)).getOrThrow()
            assertTrue(decodedLatin1.contains("Über"))

            // Empty and oversized OPML streams fail cleanly
            assertTrue(readBoundedOpmlText(ByteArrayInputStream(ByteArray(0))).isFailure)
            assertTrue(
                readBoundedOpmlText(
                        ByteArrayInputStream("x".repeat(256).toByteArray()),
                        maxBytes = 64,
                    )
                    .isFailure
            )

            // Paired exportOpml exports directly from Room DB (including unsynced & local-only
            // feeds)
            val env = TestRocheEnv(tempDir, "opml_export_paired.preferences_pb")
            try {
                val serverHits = AtomicInteger(0)
                env.settings.update {
                    it.copy(
                        serverUrl = "https://roche.tail1234.ts.net",
                        bearerToken = "secret-token",
                    )
                }
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport =
                            HttpTransport {
                                serverHits.incrementAndGet()
                                HttpResponse(statusCode = 500, body = "should not be called")
                            },
                    )
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = deterministicFeedId("https://unsynced.example.com/rss.xml"),
                        title = "Unsynced Local Edit",
                        url = "https://unsynced.example.com/rss.xml",
                        feedType = "podcast",
                    ),
                    markDirty = true,
                )
                val exportedXml = repo.feeds.exportOpml().getOrThrow()
                assertEquals(0, serverHits.get())
                assertTrue(exportedXml.contains("https://unsynced.example.com/rss.xml"))
                assertTrue(exportedXml.contains("Unsynced Local Edit"))
            } finally {
                env.close()
            }
        }

    @Test
    fun `Podcasting 2_0 JSON chapters lazy-fetch caches into metadataJson with SSRF guard, cooldown, and transcript extraction`() =
        runTest {
            assertEquals(
                "https://cdn.example.com/transcript.vtt",
                extractPodcastTranscriptUrl(
                    """{"podcastindex_transcript_url":"https://cdn.example.com/transcript.vtt"}"""
                ),
            )
            assertNull(
                extractPodcastTranscriptUrl(
                    """{"podcastindex_transcript_url":"javascript:alert(1)"}"""
                )
            )
            assertNull(
                extractPodcastTranscriptUrl(
                    """{"podcastindex_transcript_url":"file:///etc/passwd"}"""
                )
            )
            assertNull(
                extractPodcastTranscriptUrl(
                    """{"podcastindex_transcript_url":"https://user:pass@cdn.example.com/t.vtt"}"""
                )
            )

            val env = TestRocheEnv(tempDir, "p2_chapters.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedId = deterministicFeedId("https://p2.example.com/rss.xml")
                dao.upsertFeed(
                    FeedRow(
                        id = feedId,
                        title = "P2 Show",
                        url = "https://p2.example.com/rss.xml",
                        feedType = "podcast",
                    )
                )
                val validChapterUrl = "https://cdn.example.com/ep1.chapters.json"
                val brokenChapterUrl = "https://cdn.example.com/broken.chapters.json"
                val ssrfChapterUrl = "http://127.0.0.1/internal.json"

                dao.upsertItem(
                    sampleItemRow(
                        id = "ep-p2",
                        feedId = feedId,
                        feedTitle = "P2 Show",
                        title = "Chapters Ep",
                        url = "https://p2.example.com/ep1",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                        audioUrl = "https://cdn.example.com/ep1.mp3",
                        metadataJson =
                            """{"custom_key":"keep_me","podcastindex_chapter_url":"$validChapterUrl"}""",
                    )
                )
                dao.upsertItem(
                    sampleItemRow(
                        id = "ep-broken",
                        feedId = feedId,
                        feedTitle = "P2 Show",
                        title = "Broken Chapters",
                        url = "https://p2.example.com/ep2",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                        audioUrl = "https://cdn.example.com/ep2.mp3",
                        metadataJson = """{"podcastindex_chapter_url":"$brokenChapterUrl"}""",
                    )
                )
                dao.upsertItem(
                    sampleItemRow(
                        id = "ep-ssrf",
                        feedId = feedId,
                        feedTitle = "P2 Show",
                        title = "SSRF Chapters",
                        url = "https://p2.example.com/ep3",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                        audioUrl = "https://cdn.example.com/ep3.mp3",
                        metadataJson = """{"podcastindex_chapter_url":"$ssrfChapterUrl"}""",
                    )
                )

                val hits = AtomicInteger(0)
                val fetcher =
                    PublicWebFetcher(
                        transport =
                            HttpTransport { req ->
                                hits.incrementAndGet()
                                if (req.url == validChapterUrl) {
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            """{"version":"1.2.0","chapters":[{"startTime":0,"title":"Intro"},{"startTime":90,"title":"Deep Dive"}]}""",
                                    )
                                } else {
                                    HttpResponse(statusCode = 500, body = "err")
                                }
                            }
                    )
                val clock = AtomicLong(1_000L)
                val cooldown = PodcastChapterFetchCooldown(clockMs = { clock.get() })

                // 1. Valid fetch caches chapters in metadataJson; second call skips network
                assertTrue(
                    fetchAndCachePodcastChaptersIfNeeded(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = fetcher,
                        entryId = "ep-p2",
                        nodeId = "phone-1",
                        cooldown = cooldown,
                    )
                )
                val chapters = parseMetadataJsonChapters(dao.getEntryById("ep-p2")?.metadataJson)
                assertEquals(listOf("Intro", "Deep Dive"), chapters.map { it.title })
                assertEquals(listOf(0L, 90_000L), chapters.map { it.startMs })
                assertTrue(dao.getEntryById("ep-p2")?.metadataJson?.contains("keep_me") == true)
                assertEquals(1, hits.get())

                assertFalse(
                    fetchAndCachePodcastChaptersIfNeeded(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = fetcher,
                        entryId = "ep-p2",
                        nodeId = "phone-1",
                        cooldown = cooldown,
                    )
                )
                assertEquals(1, hits.get())

                // 2. Broken URL records negative cooldown so immediate retry skips network
                assertFalse(
                    fetchAndCachePodcastChaptersIfNeeded(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = fetcher,
                        entryId = "ep-broken",
                        nodeId = "phone-1",
                        cooldown = cooldown,
                    )
                )
                assertEquals(2, hits.get())
                assertFalse(
                    fetchAndCachePodcastChaptersIfNeeded(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = fetcher,
                        entryId = "ep-broken",
                        nodeId = "phone-1",
                        cooldown = cooldown,
                    )
                )
                assertEquals(2, hits.get())

                // 3. SSRF URL is rejected before any HTTP call
                assertFalse(
                    fetchAndCachePodcastChaptersIfNeeded(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = fetcher,
                        entryId = "ep-ssrf",
                        nodeId = "phone-1",
                        cooldown = cooldown,
                    )
                )
                assertEquals(2, hits.get())

                // 4. Offline & transient connectivity failures must NOT poison cooldown
                val transientUrl = "https://cdn.example.com/transient.chapters.json"
                dao.upsertItem(
                    sampleItemRow(
                        id = "ep-transient",
                        feedId = feedId,
                        feedTitle = "P2 Show",
                        title = "Transient Ep",
                        url = "https://p2.example.com/ep-transient",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                        audioUrl = "https://cdn.example.com/ep-transient.mp3",
                        metadataJson = """{"podcastindex_chapter_url":"$transientUrl"}""",
                    )
                )
                val transientAttempt = AtomicInteger(0)
                val flakyFetcher =
                    PublicWebFetcher(
                        transport =
                            HttpTransport {
                                when (transientAttempt.incrementAndGet()) {
                                    1 -> throw UnknownHostException("offline dns")
                                    2 -> throw ConnectException("network unreachable")
                                    else ->
                                        HttpResponse(
                                            statusCode = 200,
                                            body =
                                                """{"version":"1.2.0","chapters":[{"startTime":0,"title":"Recovered"}]}""",
                                        )
                                }
                            }
                    )
                // Offline short-circuit performs zero fetches and records no cooldown
                assertFalse(
                    fetchAndCachePodcastChaptersIfNeeded(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = flakyFetcher,
                        entryId = "ep-transient",
                        nodeId = "phone-1",
                        cooldown = cooldown,
                        isOffline = { true },
                    )
                )
                assertEquals(0, transientAttempt.get())
                assertFalse(cooldown.isCoolingDown("ep-transient", transientUrl))

                // UnknownHostException & ConnectException do not record cooldown; next retry
                // succeeds!
                assertFalse(
                    fetchAndCachePodcastChaptersIfNeeded(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = flakyFetcher,
                        entryId = "ep-transient",
                        nodeId = "phone-1",
                        cooldown = cooldown,
                    )
                )
                assertFalse(cooldown.isCoolingDown("ep-transient", transientUrl))
                assertFalse(
                    fetchAndCachePodcastChaptersIfNeeded(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = flakyFetcher,
                        entryId = "ep-transient",
                        nodeId = "phone-1",
                        cooldown = cooldown,
                    )
                )
                assertFalse(cooldown.isCoolingDown("ep-transient", transientUrl))
                assertTrue(
                    fetchAndCachePodcastChaptersIfNeeded(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = flakyFetcher,
                        entryId = "ep-transient",
                        nodeId = "phone-1",
                        cooldown = cooldown,
                    )
                )
                assertEquals(
                    listOf("Recovered"),
                    parseMetadataJsonChapters(dao.getEntryById("ep-transient")?.metadataJson).map {
                        it.title
                    },
                )

                // 5. Concurrent OfflineCacheManager.hydratePodcastChaptersIfNeeded coalesces to 1
                // HTTP GET
                val gate = CompletableDeferred<Unit>()
                val entered = CompletableDeferred<Unit>()
                val concurrentHits = AtomicInteger(0)
                val gatedRepo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport =
                            HttpTransport {
                                concurrentHits.incrementAndGet()
                                entered.complete(Unit)
                                gate.await()
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"version":"1.2.0","chapters":[{"startTime":0,"title":"SingleFlight"}]}""",
                                )
                            },
                    )
                dao.upsertItem(
                    sampleItemRow(
                        id = "ep-coalesce",
                        feedId = feedId,
                        feedTitle = "P2 Show",
                        title = "Concurrent Ep",
                        url = "https://p2.example.com/ep-coalesce",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                        audioUrl = "https://cdn.example.com/ep-coalesce.mp3",
                        metadataJson = """{"podcastindex_chapter_url":"$validChapterUrl"}""",
                    )
                )
                val firstCall = async {
                    gatedRepo.inbox.hydratePodcastChaptersIfNeeded("ep-coalesce")
                }
                entered.await()
                val secondCall = async {
                    gatedRepo.inbox.hydratePodcastChaptersIfNeeded("ep-coalesce")
                }
                gate.complete(Unit)
                assertTrue(firstCall.await() || secondCall.await())
                assertEquals(1, concurrentHits.get())

                // 6. OfflineCacheManager.hydrateItemForReader hydrates chapters even when HTML
                // exists
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = fetcher.transport,
                    )
                dao.upsertItem(
                    sampleItemRow(
                        id = "ep-reader-hydrate",
                        feedId = feedId,
                        feedTitle = "P2 Show",
                        title = "Already Has HTML",
                        url = "https://p2.example.com/ep4",
                        contentType = "audio",
                        entryKind = "podcast_episode",
                        audioUrl = "https://cdn.example.com/ep4.mp3",
                        metadataJson = """{"podcastindex_chapter_url":"$validChapterUrl"}""",
                    )
                )
                repo.inbox.hydrateItemContentIfNeeded("ep-reader-hydrate")
                val hydratedChapters =
                    parseMetadataJsonChapters(dao.getEntryById("ep-reader-hydrate")?.metadataJson)
                assertEquals(2, hydratedChapters.size)
            } finally {
                env.close()
            }
        }

    @Test
    fun `podcast thumbnail prefers channel artwork over inline show-notes img and createdAt converges to earlier instant`() =
        runTest {
            // 1. Podcast episode thumbnail precedence
            val podcastXml =
                """<?xml version="1.0" encoding="UTF-8"?>""" +
                    """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">""" +
                    """<channel><title>Cover Priority Pod</title><link>https://pod.example.com</link>""" +
                    """<itunes:image href="https://cdn.example.com/show-cover.jpg"/>""" +
                    """<item><title>Ep 1</title><link>https://pod.example.com/ep1</link>""" +
                    """<description><![CDATA[<p>Notes</p><img src="https://ads.example.com/banner.jpg"/>]]></description>""" +
                    """<enclosure url="https://cdn.example.com/ep1.mp3" type="audio/mpeg" length="1024"/>""" +
                    """</item></channel></rss>"""
            val parsed =
                LocalFeedPoller.parseFeedXml(
                    xml = podcastXml,
                    feedUrl = "https://pod.example.com/rss.xml",
                    feedType = "podcast",
                )
            assertEquals(
                "https://cdn.example.com/show-cover.jpg",
                parsed.items.single().thumbnailUrl,
            )

            // 2. parseSqliteOrRfc3339Instant & convergeEarlierCreatedAtIso (clamping + canonical Z)
            assertEquals(
                Instant.parse("2026-01-01T02:03:04Z"),
                parseSqliteOrRfc3339Instant("2026-01-01 02:03:04"),
            )
            assertEquals(
                Instant.parse("2026-01-01T02:03:04.500Z"),
                parseSqliteOrRfc3339Instant("2026-01-01 02:03:04.500"),
            )
            assertEquals(
                Instant.parse("2026-01-01T00:03:04Z"),
                parseSqliteOrRfc3339Instant("2026-01-01T02:03:04+02:00"),
            )
            assertNull(parseSqliteOrRfc3339Instant("2026-01-0112:30"))
            assertNull(parseSqliteOrRfc3339Instant("2026-01-01 T12:30"))
            assertNull(parseSqliteOrRfc3339Instant("not-a-timestamp"))

            val nowMs = Instant.parse("2026-06-01T00:00:00Z").toEpochMilli()
            assertEquals(
                "2026-01-02T08:30:00Z",
                convergeEarlierCreatedAtIso(
                    existingRaw = "2026-01-05T10:00:00Z",
                    incomingRaw = "2026-01-02 08:30:00",
                    nowMs = nowMs,
                    fallbackIso = "2026-06-01T00:00:00Z",
                ),
            )
            assertEquals(
                "1970-01-01T00:00:00Z",
                convergeEarlierCreatedAtIso(
                    existingRaw = "2026-01-05T10:00:00Z",
                    incomingRaw = "1960-01-01 09:00:00",
                    nowMs = nowMs,
                    fallbackIso = "2026-06-01T00:00:00Z",
                ),
            )
            assertEquals(
                "2026-01-05T10:00:00Z",
                convergeEarlierCreatedAtIso(
                    existingRaw = "2026-01-05T10:00:00Z",
                    incomingRaw = "2099-01-01 09:00:00",
                    nowMs = nowMs,
                    fallbackIso = "2026-06-01T00:00:00Z",
                ),
            )

            val env = TestRocheEnv(tempDir, "created_at_convergence.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedId = deterministicFeedId("https://time.example.com/rss.xml")
                val ancientLastPolled = "2020-01-01T00:00:00Z"
                dao.upsertFeed(
                    FeedRow(
                        id = feedId,
                        title = "Time Feed",
                        url = "https://time.example.com/rss.xml",
                        feedType = "rss",
                        lastPolled = ancientLastPolled,
                    )
                )
                assertNotEquals(ancientLastPolled, dao.getEntryById(feedId)?.createdAt)

                // Peer-sync merge converges entries.createdAt to the earlier valid instant
                val itemId = "entry-converge-1"
                val hlc1 = HlcTimestamp.create(1_780_000_000_000L, 1, "phone-a").encode()
                val hlc2 = HlcTimestamp.create(1_780_000_060_000L, 1, "server").encode()
                dao.upsertItem(
                    sampleItemRow(
                        id = itemId,
                        feedId = feedId,
                        feedTitle = "Time Feed",
                        title = "Essay",
                        url = "https://time.example.com/essay-1",
                        contentType = "article",
                        entryKind = "article",
                        createdAt = "2026-05-10T12:00:00Z",
                    ),
                    markDirty = false,
                    hlcOverride = hlc1,
                )
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server",
                            syncSeq = 1,
                            serverHlc = hlc2,
                            syncTimestamp = "2026-06-01T00:00:00Z",
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = itemId,
                                        kind = "article",
                                        title = "Essay Updated",
                                        url = "https://time.example.com/essay-1",
                                        createdAt = "2026-05-01 09:00:00",
                                        hlc = hlc2,
                                    )
                                ),
                        ),
                )
                assertEquals("2026-05-01T09:00:00Z", dao.getEntryById(itemId)?.createdAt)
            } finally {
                env.close()
            }
        }

    private fun sampleItemRow(
        id: String,
        feedId: String,
        feedTitle: String,
        title: String,
        url: String,
        contentType: String,
        entryKind: String,
        audioUrl: String? = null,
        metadataJson: String? = null,
        createdAt: String = "2026-06-01T12:00:00Z",
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = title,
            url = url,
            author = "Host",
            summary = "Summary",
            contentText = null,
            contentHtml = "<p>Show notes</p>",
            contentType = contentType,
            entryKind = entryKind,
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = createdAt,
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "15:00",
            audioUrl = audioUrl,
            metadataJson = metadataJson ?: "{}",
        )
}
