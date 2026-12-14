package com.grayvines.roche.data

import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.MAX_AUTO_QUEUE_PER_POLL
import com.grayvines.roche.data.feeds.ParsedFeedBatch
import com.grayvines.roche.data.feeds.ParsedFeedCandidateItem
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.setItemStatusAndReadAt
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.media.MAX_AUTO_DOWNLOAD_PER_FEED
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.media.resolveOfflineAudioUrl
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import java.io.File
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PodcastPollerAutomationAndCacheTest {
    @TempDir lateinit var tempDir: File
    private val fetcher = PublicWebFetcher()

    @Test
    fun `poller skips filtered new podcast episodes but still updates existing ones`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val feed =
                buildPodcastFeed(
                    id = "pod-f",
                    settings =
                        PodcastFeedSettings(
                            includeFilter = "deep dive, interview",
                            excludeFilter = "trailer",
                            minDurationSecs = 600,
                        ),
                    lastPolled = "2026-08-01T00:00:00Z",
                )
            dao.upsertFeed(feed, markDirty = false)
            // Existing episode that does NOT match the current includeFilter should still update
            dao.upsertItem(
                buildAudioRow(
                        "ep-existing",
                        feed.id,
                        "Old Bonus Chat",
                        "https://pod.example.com/old",
                    )
                    .copy(summary = "Short"),
                markDirty = false,
            )

            val items =
                listOf(
                    candidate(
                        "Old Bonus Chat",
                        "https://pod.example.com/old",
                        "30:00",
                        summary = "Updated richer show notes",
                    ),
                    candidate("Deep Dive: Storage", "https://pod.example.com/ok", "45:00"),
                    candidate("Deep Dive Trailer", "https://pod.example.com/trailer", "20:00"),
                    candidate("Interview Short Clip", "https://pod.example.com/short", "05:00"),
                    candidate("Weekly News", "https://pod.example.com/news", "40:00"),
                )
            assertTrue(pollPodcastBatch(managed, feed, items, "2026-08-02T00:00:00Z").isSuccess)
            val titles = dao.getItemsForFeed(feed.id, feed.url).map { it.title }.toSet()
            assertEquals(setOf("Old Bonus Chat", "Deep Dive: Storage"), titles)
            assertEquals("Updated richer show notes", dao.getItemById("ep-existing")!!.summary)
        }
    }

    @Test
    fun `first-poll guard prevents auto-queueing back catalog while subsequent poll honors QUEUE_TOP`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val feed =
                    buildPodcastFeed(
                        id = "pod-top",
                        settings =
                            PodcastFeedSettings(newEpisodesAction = NewEpisodesAction.QUEUE_TOP),
                        lastPolled = null,
                    )
                dao.upsertFeed(feed, markDirty = false)

                // First poll: lastPolled is null -> back catalog must NOT be auto-queued
                pollPodcastBatch(
                    managed,
                    feed,
                    listOf(
                        candidate(
                            "Ep 001",
                            "https://pod.example.com/1",
                            "30:00",
                            "2026-08-01T00:00:00Z",
                        ),
                        candidate(
                            "Ep 002",
                            "https://pod.example.com/2",
                            "30:00",
                            "2026-08-02T00:00:00Z",
                        ),
                    ),
                    "2026-08-03T00:00:00Z",
                )
                assertEquals(emptyList<String>(), dao.getAudioQueueEntryIds())

                val existingId =
                    dao.getItemsForFeed(feed.id, feed.url).first { it.title == "Ep 001" }.id
                dao.enqueueAudioEntryInTx(existingId, AudioQueuePlacement.END)
                pollPodcastBatch(
                    managed,
                    dao.getFeedById(feed.id)!!,
                    listOf(
                        candidate(
                            "Ep 004",
                            "https://pod.example.com/4",
                            "30:00",
                            "2026-08-05T00:00:00Z",
                        ),
                        candidate(
                            "Ep 003",
                            "https://pod.example.com/3",
                            "30:00",
                            "2026-08-04T00:00:00Z",
                        ),
                    ),
                    "2026-08-06T00:00:00Z",
                )
                val queuedTitles = dao.getAudioQueueEntryIds().map { dao.getItemById(it)!!.title }
                assertEquals(listOf("Ep 003", "Ep 004", "Ep 001"), queuedTitles)
            }
        }

    @Test
    fun `QUEUE_BOTTOM enqueues chronologically at end and caps burst to 25 newest`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val feed =
                buildPodcastFeed(
                    id = "pod-bot",
                    settings =
                        PodcastFeedSettings(newEpisodesAction = NewEpisodesAction.QUEUE_BOTTOM),
                    lastPolled = "2026-08-01T00:00:00Z",
                )
            dao.upsertFeed(feed, markDirty = false)
            dao.upsertItem(
                buildAudioRow("ep-0", feed.id, "Ep 00", "https://pod.example.com/0"),
                markDirty = false,
            )
            dao.enqueueAudioEntryInTx("ep-0", AudioQueuePlacement.END)

            val thirtyCandidates =
                (1..30).map { n ->
                    val day = n.toString().padStart(2, '0')
                    candidate(
                        title = "Ep $day",
                        url = "https://pod.example.com/ep-$day",
                        duration = "30:00",
                        publishedAt = "2026-08-${day}T00:00:00Z",
                    )
                }
            pollPodcastBatch(managed, feed, thirtyCandidates, "2026-09-01T00:00:00Z")
            val queuedTitles = dao.getAudioQueueEntryIds().map { dao.getItemById(it)!!.title }
            assertEquals(1 + MAX_AUTO_QUEUE_PER_POLL, queuedTitles.size)
            assertEquals("Ep 00", queuedTitles.first())
            assertEquals("Ep 06", queuedTitles[1])
            assertEquals("Ep 30", queuedTitles.last())
        }
    }

    @Test
    fun `auto-download query caps to 5 newest unread per feed excludes finished and supports video`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val feed =
                    buildPodcastFeed(
                        id = "pod-dl",
                        settings = PodcastFeedSettings(autoDownloadEpisodes = true),
                    )
                dao.upsertFeed(feed, markDirty = false)
                for (i in 1..8) {
                    val day = i.toString().padStart(2, '0')
                    val row =
                        if (i == 8) {
                            buildAudioRow("ep-$i", feed.id, "Vid $i", "https://pod.example.com/$i")
                                .copy(
                                    contentType = "video",
                                    audioUrl = null,
                                    videoUrl = "https://cdn.example.com/$i.mp4",
                                    publishedAt = "2026-08-${day}T00:00:00Z",
                                )
                        } else {
                            buildAudioRow("ep-$i", feed.id, "Ep $i", "https://pod.example.com/$i")
                                .copy(publishedAt = "2026-08-${day}T00:00:00Z")
                        }
                    dao.upsertItem(row, markDirty = false)
                }
                // Archive ep-7 and finish ep-6 -> should be excluded
                dao.setItemStatusAndReadAt("ep-7", "archived", "2026-08-10T00:00:00Z")
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        "log-6",
                        "ep-6",
                        "2026-08-10T00:00:00Z",
                        "consumed",
                        null,
                        "2026-08-10T00:00:00Z",
                    )
                )

                val firstPass = dao.getUncachedAudioIdsForFeed(feed.id, MAX_AUTO_DOWNLOAD_PER_FEED)
                assertEquals(listOf("ep-8", "ep-5", "ep-4", "ep-3", "ep-2"), firstPass)

                // Marking those 5 cached must NOT crawl into older back-catalog ep-1 on next pass!
                firstPass.forEach { dao.updateItemCachedOffline(it, true) }
                val secondPass = dao.getUncachedAudioIdsForFeed(feed.id, MAX_AUTO_DOWNLOAD_PER_FEED)
                assertEquals(emptyList<String>(), secondPass)

                // Video podcast episode resolves videoUrl for offline enclosure caching
                val videoRow = dao.getItemById("ep-8")!!
                assertEquals(
                    "https://cdn.example.com/8.mp4",
                    resolveOfflineAudioUrl(null, videoRow),
                )
            }
        }

    @Test
    fun `autoDownloadNewEpisodes skips cellular and offline networks but downloads on Wi-Fi`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                val feed =
                    buildPodcastFeed(
                        id = "pod-wifi",
                        settings = PodcastFeedSettings(autoDownloadEpisodes = true),
                    )
                dao.upsertFeed(feed, markDirty = false)
                dao.upsertItem(
                    buildAudioRow("ep-wifi", feed.id, "Ep WiFi", "https://pod.example.com/w"),
                    markDirty = false,
                )
                var currentTier = NetworkTier.CELLULAR
                val fakeFetcher =
                    PublicWebFetcher(
                        transport = {
                            HttpResponse(
                                statusCode = 200,
                                body = "",
                                bodyBytes = ByteArray(128) { 1 },
                            )
                        }
                    )
                val cacheMgr =
                    OfflineCacheManager(
                        dao = dao,
                        serverApi =
                            tailnetServerApi { HttpResponse(statusCode = 200, body = "{}") },
                        settings = env.settings,
                        writeLock = env.database.writeLock,
                        publicWebFetcher = fakeFetcher,
                        cacheDir = tempDir,
                        networkTierProvider = NetworkTierProvider { currentTier },
                    )
                cacheMgr.autoDownloadNewEpisodes()
                assertFalse(dao.getItemById("ep-wifi")!!.isCachedOffline)

                currentTier = NetworkTier.OFFLINE
                cacheMgr.autoDownloadNewEpisodes()
                assertFalse(dao.getItemById("ep-wifi")!!.isCachedOffline)

                currentTier = NetworkTier.WIFI
                cacheMgr.autoDownloadNewEpisodes()
                assertTrue(dao.getItemById("ep-wifi")!!.isCachedOffline)
                assertTrue(MediaStorageLayout(tempDir).audioEnclosureFile("ep-wifi")!!.isFile)
            } finally {
                env.close()
            }
        }

    @Test
    fun `finishing or dismissing a cached video-only podcast episode evicts its offline file`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = { HttpResponse(statusCode = 200, body = "{}") },
                        cacheDir = tempDir,
                    )
                val dao = env.database.dao()
                dao.upsertFeed(buildPodcastFeed(id = "pod-vid"), markDirty = false)
                for (id in listOf("vid-fin", "vid-arch")) {
                    dao.upsertItem(
                        buildAudioRow(id, "pod-vid", "Video $id", "https://pod.example.com/$id")
                            .copy(
                                contentType = "video",
                                audioUrl = null,
                                videoUrl = "https://cdn.example.com/$id.mp4",
                                isCachedOffline = true,
                            ),
                        markDirty = false,
                    )
                    MediaStorageLayout(tempDir)
                        .audioEnclosureFile(id, createParent = true)!!
                        .writeBytes(ByteArray(64) { 7 })
                }

                repo.inbox.markFeedItemFinished("vid-fin")
                assertFalse(dao.getItemById("vid-fin")!!.isCachedOffline)
                assertFalse(MediaStorageLayout(tempDir).audioEnclosureFile("vid-fin")!!.exists())

                repo.inbox.setArchiveStateWithSnapshot("vid-arch", archived = true)
                assertFalse(dao.getItemById("vid-arch")!!.isCachedOffline)
                assertFalse(MediaStorageLayout(tempDir).audioEnclosureFile("vid-arch")!!.exists())
            } finally {
                env.close()
            }
        }

    internal fun buildPodcastFeed(
        id: String,
        settings: PodcastFeedSettings = PodcastFeedSettings(),
        lastPolled: String? = null,
    ): FeedRow =
        FeedRow(
            id = id,
            title = "Pod $id",
            url = "https://pod.example.com/$id.xml",
            feedType = "podcast",
            autoDownloadEpisodes = settings.autoDownloadEpisodes,
            newEpisodesAction = settings.newEpisodesAction.wireValue,
            includeFilter = settings.includeFilter,
            excludeFilter = settings.excludeFilter,
            minDurationSecs = settings.minDurationSecs,
            lastPolled = lastPolled,
        )

    internal suspend fun pollPodcastBatch(
        managed: ManagedTestDatabase,
        feed: FeedRow,
        items: List<ParsedFeedCandidateItem>,
        nowIso: String,
    ): Result<Int> =
        LocalFeedPoller.pollFeed(
            dao = managed.database.dao(),
            publicWebFetcher = fetcher,
            feed = feed,
            localPeerId = "peerA",
            writeLock = managed.database.writeLock,
            nowInstant = Instant.parse(nowIso),
            prefetchedBatch = batchOf(items),
        )

    internal fun batchOf(items: List<ParsedFeedCandidateItem>): ParsedFeedBatch =
        ParsedFeedBatch(
            title = "Pod",
            description = null,
            language = null,
            siteUrl = null,
            items = items,
        )

    internal fun candidate(
        title: String,
        url: String,
        duration: String,
        publishedAt: String = "2026-08-02T00:00:00Z",
        summary: String = "Notes",
    ): ParsedFeedCandidateItem =
        ParsedFeedCandidateItem(
            title = title,
            url = url,
            author = "Host",
            publishedAt = publishedAt,
            summary = summary,
            contentHtml = null,
            thumbnailUrl = null,
            contentType = "audio",
            audioUrl = "$url.mp3",
            duration = duration,
        )

    internal fun buildAudioRow(
        id: String,
        feedId: String,
        title: String,
        url: String,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedUrl = "https://pod.example.com/$feedId.xml",
            feedTitle = "Pod $feedId",
            title = title,
            url = url,
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = "audio",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-08-01T00:00:00Z",
            createdAt = "2026-08-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "30:00",
            audioUrl = "$url.mp3",
            entryKind = "podcast_episode",
        )
}
