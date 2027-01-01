package com.grayvines.roche.ui.queue

import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.setItemReadAt
import com.grayvines.roche.data.local.setItemReadProgress
import com.grayvines.roche.data.local.setItemStatusAndReadAt
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.tailnetServerApi
import com.grayvines.roche.media.MAX_AUTO_DOWNLOAD_PER_FEED
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.NoOpAudioPlayerBackend
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.cast.CastAudioSourceResolver
import com.grayvines.roche.playback.cast.CastRemoteMediaState
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.createManagedPlayerController
import com.grayvines.roche.ui.shell.shouldShowExternalCastBar
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OfflinePlayedAndCastBarTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `isPlayedOrReadOfflineEntry requires progress finish or archive for audio but keeps isRead for non-audio`() {
        val startedAtZeroAudio =
            sampleEntry(
                id = "ep-started-zero",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                audioUrl = "https://cdn.example.com/ep0.mp3",
                readAt = "2026-11-20T12:00:00Z",
                readProgress = 0.0,
            )
        val showNotesViewedAudio =
            sampleEntry(
                id = "ep-notes-viewed",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                audioUrl = "https://cdn.example.com/ep-notes.mp3",
                readAt = "2026-11-20T12:05:00Z",
                readProgress = 0.0,
            )
        val midProgressAudio =
            sampleEntry(
                id = "ep-mid",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                audioUrl = "https://cdn.example.com/ep-mid.mp3",
                readAt = "2026-11-20T12:10:00Z",
                readProgress = 0.50,
            )
        val justBelowThresholdAudio =
            sampleEntry(
                id = "ep-89",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                audioUrl = "https://cdn.example.com/ep-89.mp3",
                readAt = "2026-11-20T12:12:00Z",
                readProgress = 0.89,
            )
        val atThresholdAudio =
            sampleEntry(
                id = "ep-90",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                audioUrl = "https://cdn.example.com/ep-90.mp3",
                readProgress = 0.90,
            )
        val finishedAudio =
            sampleEntry(
                id = "ep-finished",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                audioUrl = "https://cdn.example.com/ep-fin.mp3",
                isFinished = true,
                readProgress = 0.0,
            )
        val archivedAudio =
            sampleEntry(
                id = "ep-archived",
                contentType = ContentType.AUDIO,
                entryKind = EntryKind.PODCAST_EPISODE,
                audioUrl = "https://cdn.example.com/ep-arch.mp3",
                status = ItemStatus.ARCHIVED,
                readProgress = 0.0,
            )
        val videoPodcastMid =
            sampleEntry(
                id = "ep-vid-mid",
                contentType = ContentType.VIDEO,
                entryKind = EntryKind.PODCAST_EPISODE,
                videoUrl = "https://cdn.example.com/ep-vid.mp4",
                readAt = "2026-11-20T12:15:00Z",
                readProgress = 0.40,
            )
        val videoPodcastPlayed = videoPodcastMid.copy(id = "ep-vid-played", readProgress = 0.90)
        val narratedArticleAtZero =
            sampleEntry(
                id = "art-with-audio",
                contentType = ContentType.ARTICLE,
                entryKind = EntryKind.ARTICLE,
                audioUrl = "https://cdn.example.com/narrated.mp3",
                readAt = "2026-11-20T12:18:00Z",
                readProgress = 0.0,
            )
        val narratedArticlePlayed =
            narratedArticleAtZero.copy(id = "art-with-audio-played", readProgress = 0.90)
        val readArticle =
            sampleEntry(
                id = "art-read",
                contentType = ContentType.ARTICLE,
                readAt = "2026-11-20T12:20:00Z",
                readProgress = 0.0,
            )
        val unreadArticle =
            sampleEntry(
                id = "art-unread",
                contentType = ContentType.ARTICLE,
                readAt = null,
                readProgress = 0.0,
            )
        val finishedArticle =
            sampleEntry(
                id = "art-finished",
                contentType = ContentType.ARTICLE,
                isFinished = true,
                readAt = null,
            )
        val readPdf =
            sampleEntry(
                id = "pdf-read",
                contentType = ContentType.PDF,
                readAt = "2026-11-20T12:25:00Z",
                readProgress = 0.0,
            )
        val unreadPdf =
            sampleEntry(
                id = "pdf-unread",
                contentType = ContentType.PDF,
                readAt = null,
                readProgress = 0.0,
            )
        val readNonPodcastVideo =
            sampleEntry(
                id = "vid-read",
                contentType = ContentType.VIDEO,
                entryKind = EntryKind.VIDEO,
                videoUrl = "https://cdn.example.com/clip.mp4",
                readAt = "2026-11-20T12:30:00Z",
                readProgress = 0.0,
            )
        val unreadNonPodcastVideo =
            sampleEntry(
                id = "vid-unread",
                contentType = ContentType.VIDEO,
                entryKind = EntryKind.VIDEO,
                videoUrl = "https://cdn.example.com/clip2.mp4",
                readAt = null,
                readProgress = 0.0,
            )

        assertFalse(isPlayedOrReadOfflineEntry(startedAtZeroAudio))
        assertFalse(isPlayedOrReadOfflineEntry(showNotesViewedAudio))
        assertFalse(isPlayedOrReadOfflineEntry(midProgressAudio))
        assertFalse(isPlayedOrReadOfflineEntry(justBelowThresholdAudio))
        assertTrue(isPlayedOrReadOfflineEntry(atThresholdAudio))
        assertTrue(isPlayedOrReadOfflineEntry(finishedAudio))
        assertTrue(isPlayedOrReadOfflineEntry(archivedAudio))
        assertFalse(isPlayedOrReadOfflineEntry(videoPodcastMid))
        assertTrue(isPlayedOrReadOfflineEntry(videoPodcastPlayed))
        assertFalse(isPlayedOrReadOfflineEntry(narratedArticleAtZero))
        assertTrue(isPlayedOrReadOfflineEntry(narratedArticlePlayed))
        assertTrue(isPlayedOrReadOfflineEntry(readArticle))
        assertFalse(isPlayedOrReadOfflineEntry(unreadArticle))
        assertTrue(isPlayedOrReadOfflineEntry(finishedArticle))
        assertTrue(isPlayedOrReadOfflineEntry(readPdf))
        assertFalse(isPlayedOrReadOfflineEntry(unreadPdf))
        assertTrue(isPlayedOrReadOfflineEntry(readNonPodcastVideo))
        assertFalse(isPlayedOrReadOfflineEntry(unreadNonPodcastVideo))

        assertFalse(isEvictablePlayedOfflineEntry(atThresholdAudio, activeAudioEntryId = "ep-90"))
        assertFalse(
            isEvictablePlayedOfflineEntry(atThresholdAudio, activeAudioEntryId = "  ep-90  ")
        )
        assertFalse(
            isEvictablePlayedOfflineEntry(archivedAudio, activeAudioEntryId = "ep-archived")
        )
        assertFalse(
            isEvictablePlayedOfflineEntry(finishedAudio, activeAudioEntryId = "ep-finished")
        )
        assertTrue(isEvictablePlayedOfflineEntry(atThresholdAudio, activeAudioEntryId = "other-ep"))
        assertTrue(isEvictablePlayedOfflineEntry(atThresholdAudio, activeAudioEntryId = "   "))
        assertTrue(isEvictablePlayedOfflineEntry(atThresholdAudio, activeAudioEntryId = null))
    }

    @Test
    fun `evictPlayedOffline skips active audio entry and started audio while evicting other played copies`() =
        runTest {
            val env = TestRocheEnv(tempDir, "evict_active_audio.preferences_pb")
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow("pod-1", "Pod", "https://example.com/pod.xml", "https://example.com"),
                    markDirty = false,
                )
                // Currently active episode at 95% progress -> must NOT be evicted
                dao.upsertItem(
                    sampleAudioRow(
                        id = "ep-active",
                        feedId = "pod-1",
                        status = "archived",
                        readAt = "2026-11-20T10:00:00Z",
                        readProgress = 0.95,
                        isCachedOffline = true,
                    ),
                    markDirty = false,
                )
                // Started episode (readAt set, 20% progress) -> must NOT be evicted
                dao.upsertItem(
                    sampleAudioRow(
                        id = "ep-started",
                        feedId = "pod-1",
                        status = "unread",
                        readAt = "2026-11-20T10:05:00Z",
                        readProgress = 0.20,
                        isCachedOffline = true,
                    ),
                    markDirty = false,
                )
                // Non-active played episode -> MUST be evicted
                dao.upsertItem(
                    sampleAudioRow(
                        id = "ep-played-other",
                        feedId = "pod-1",
                        status = "unread",
                        readAt = "2026-11-20T10:10:00Z",
                        readProgress = 0.92,
                        isCachedOffline = true,
                    ),
                    markDirty = false,
                )

                val playerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
                val playerController =
                    createManagedPlayerController(
                        scope = playerScope,
                        repository = env.repository,
                        settingsRepository = env.settings,
                        orchestrator = orchestrator,
                        playerBackend = NoOpAudioPlayerBackend(),
                        observerScope = null,
                    )
                try {
                    val activeEntry = checkNotNull(env.repository.inbox.loadInboxEntry("ep-active"))
                    playerController.playEntry(
                        entry = activeEntry,
                        sourceUriOrPath = "https://cdn.example.com/ep-active.mp3",
                        speed = 1.0f,
                        skipSilenceEnabled = false,
                        remoteAudioUrl = "https://cdn.example.com/ep-active.mp3",
                    )
                    assertEquals("ep-active", playerController.state.value.currentEntryId)

                    val messages = mutableListOf<String>()
                    var refreshCount = 0
                    val queueFeature =
                        QueueFeatureModel(
                            inbox = env.repository.inbox,
                            audioQueue = env.repository.audioQueue,
                            playerController = playerController,
                            playbackOrchestrator = orchestrator,
                            onShowStatusMessage = { messages += it },
                            onShowUndoAction = {},
                            onRefreshOfflineSizes = { refreshCount += 1 },
                        )

                    // First run: evicts ep-played-other, preserves ep-active and ep-started
                    queueFeature.evictPlayedOffline()
                    assertEquals(false, dao.getItemStateById("ep-played-other")?.isCachedOffline)
                    assertEquals(true, dao.getItemStateById("ep-active")?.isCachedOffline)
                    assertEquals(true, dao.getItemStateById("ep-started")?.isCachedOffline)
                    assertEquals(1, refreshCount)
                    assertEquals(
                        "Removed 1 played/read offline copy (kept active episode)",
                        messages.last(),
                    )

                    // Second run: only played candidate left is active -> skipped with helpful
                    // message
                    queueFeature.evictPlayedOffline()
                    assertEquals(true, dao.getItemStateById("ep-active")?.isCachedOffline)
                    assertEquals(true, dao.getItemStateById("ep-started")?.isCachedOffline)
                    assertEquals(1, refreshCount)
                    assertEquals("Skipped the currently active episode", messages.last())
                } finally {
                    playerController.releaseController()
                    playerScope.cancel()
                }
            } finally {
                env.close()
            }
        }

    @Test
    fun `enforceOfflineDiskQuota protects active audio entry even when archived and oldest`() =
        runTest {
            val env = TestRocheEnv(tempDir, "quota_active_audio.preferences_pb")
            try {
                val dao = env.database.dao()
                val cacheDir = File(tempDir, "quota_active_cache").apply { mkdirs() }
                val itemsDir = File(cacheDir, "items").apply { mkdirs() }

                suspend fun seedCachedAudio(
                    id: String,
                    status: ItemStatus,
                    sizeBytes: Int,
                    mtimeMs: Long,
                ) {
                    dao.upsertItem(
                        sampleAudioRow(
                            id = id,
                            feedId = null,
                            status = status.wireValue,
                            readAt =
                                if (status == ItemStatus.ARCHIVED) "2026-11-20T00:00:00Z" else null,
                            readProgress = if (status == ItemStatus.ARCHIVED) 1.0 else 0.0,
                            isCachedOffline = true,
                        ),
                        markDirty = false,
                    )
                    val dir = File(itemsDir, id).apply { mkdirs() }
                    val file = File(dir, "audio_enclosure")
                    file.writeBytes(ByteArray(sizeBytes) { 3 })
                    file.setLastModified(mtimeMs)
                    dir.setLastModified(mtimeMs)
                }

                // Active entry is archived + oldest (highest eviction priority if unprotected!)
                seedCachedAudio("ep-active-playing", ItemStatus.ARCHIVED, 100, 1_000L)
                seedCachedAudio("ep-archived-other", ItemStatus.ARCHIVED, 100, 2_000L)
                seedCachedAudio("ep-unread-old", ItemStatus.UNREAD, 100, 3_000L)
                seedCachedAudio("ep-unread-new", ItemStatus.UNREAD, 100, 4_000L)

                var activeEntryId: String? = "ep-active-playing"
                val manager =
                    OfflineCacheManager(
                        dao = dao,
                        serverApi =
                            tailnetServerApi { HttpResponse(statusCode = 200, body = "{}") },
                        publicWebFetcher =
                            PublicWebFetcher { HttpResponse(statusCode = 200, body = "{}") },
                        settings = env.settings,
                        cacheDir = cacheDir,
                        maxOfflineCacheBytes = 220L,
                        writeLock = env.database.writeLock,
                        activeAudioEntryIdProvider = { activeEntryId },
                    )

                manager.enforceOfflineDiskQuota()

                // Must keep active playing episode and newest unread; evict archived-other +
                // unread-old
                assertTrue(File(itemsDir, "ep-active-playing").exists())
                assertEquals(true, dao.getItemStateById("ep-active-playing")?.isCachedOffline)
                assertFalse(File(itemsDir, "ep-archived-other").exists())
                assertEquals(false, dao.getItemStateById("ep-archived-other")?.isCachedOffline)
                assertFalse(File(itemsDir, "ep-unread-old").exists())
                assertEquals(false, dao.getItemStateById("ep-unread-old")?.isCachedOffline)
                assertTrue(File(itemsDir, "ep-unread-new").exists())
                assertEquals(true, dao.getItemStateById("ep-unread-new")?.isCachedOffline)

                // Once playback clears, subsequent quota pass can evict the previously active item
                activeEntryId = null
                val tighterManager =
                    OfflineCacheManager(
                        dao = dao,
                        serverApi =
                            tailnetServerApi { HttpResponse(statusCode = 200, body = "{}") },
                        publicWebFetcher =
                            PublicWebFetcher { HttpResponse(statusCode = 200, body = "{}") },
                        settings = env.settings,
                        cacheDir = cacheDir,
                        maxOfflineCacheBytes = 120L,
                        writeLock = env.database.writeLock,
                        activeAudioEntryIdProvider = { activeEntryId },
                    )
                tighterManager.enforceOfflineDiskQuota()
                assertFalse(File(itemsDir, "ep-active-playing").exists())
                assertEquals(false, dao.getItemStateById("ep-active-playing")?.isCachedOffline)
                assertTrue(File(itemsDir, "ep-unread-new").exists())
            } finally {
                env.close()
            }
        }

    @Test
    fun `enforceOfflineDiskQuota skips candidate that becomes active mid-pass`() = runTest {
        val env = TestRocheEnv(tempDir, "quota_mid_pass_active.preferences_pb")
        try {
            val dao = env.database.dao()
            val cacheDir = File(tempDir, "quota_mid_pass_cache").apply { mkdirs() }
            val itemsDir = File(cacheDir, "items").apply { mkdirs() }

            suspend fun seedCachedAudio(
                id: String,
                status: ItemStatus,
                sizeBytes: Int,
                mtimeMs: Long,
            ) {
                dao.upsertItem(
                    sampleAudioRow(
                        id = id,
                        feedId = null,
                        status = status.wireValue,
                        readAt =
                            if (status == ItemStatus.ARCHIVED) "2026-11-20T00:00:00Z" else null,
                        readProgress = if (status == ItemStatus.ARCHIVED) 1.0 else 0.0,
                        isCachedOffline = true,
                    ),
                    markDirty = false,
                )
                val dir = File(itemsDir, id).apply { mkdirs() }
                val file = File(dir, "audio_enclosure")
                file.writeBytes(ByteArray(sizeBytes) { 5 })
                file.setLastModified(mtimeMs)
                dir.setLastModified(mtimeMs)
            }

            // 3 items * 100 bytes = 300 bytes; quota = 120 bytes -> must evict 2 items.
            // Candidate order: ep-mid-1 (archived oldest), ep-mid-2 (archived), ep-mid-3 (unread).
            seedCachedAudio("ep-mid-1", ItemStatus.ARCHIVED, 100, 1_000L)
            seedCachedAudio("ep-mid-2", ItemStatus.ARCHIVED, 100, 2_000L)
            seedCachedAudio("ep-mid-3", ItemStatus.UNREAD, 100, 3_000L)

            val ep1Dir = File(itemsDir, "ep-mid-1")
            // Initially returns null so ep-mid-2 enters the candidate list; once ep-mid-1 is
            // evicted, playback switches to ep-mid-2 before its eviction iteration runs.
            val manager =
                OfflineCacheManager(
                    dao = dao,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 200, body = "{}") },
                    publicWebFetcher =
                        PublicWebFetcher { HttpResponse(statusCode = 200, body = "{}") },
                    settings = env.settings,
                    cacheDir = cacheDir,
                    maxOfflineCacheBytes = 120L,
                    writeLock = env.database.writeLock,
                    activeAudioEntryIdProvider = { if (!ep1Dir.exists()) "ep-mid-2" else null },
                )

            manager.enforceOfflineDiskQuota()

            assertFalse(ep1Dir.exists())
            assertEquals(false, dao.getItemStateById("ep-mid-1")?.isCachedOffline)
            assertTrue(File(itemsDir, "ep-mid-2").exists())
            assertEquals(true, dao.getItemStateById("ep-mid-2")?.isCachedOffline)
            assertFalse(File(itemsDir, "ep-mid-3").exists())
            assertEquals(false, dao.getItemStateById("ep-mid-3")?.isCachedOffline)
        } finally {
            env.close()
        }
    }

    @Test
    fun `getUncachedAudioIdsForFeed includes show-notes-viewed started and 0_89 episodes but excludes played finished archived and rebroadcast`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val feed =
                    FeedRow(
                        id = "pod-auto",
                        title = "Auto Podcast",
                        url = "https://pod.example.com/feed.xml",
                        siteUrl = "https://pod.example.com",
                        feedType = "podcast",
                        autoDownloadEpisodes = true,
                    )
                dao.upsertFeed(feed, markDirty = false)

                // 0. Non-updated rebroadcast (has_updates = 0, own progress = 0.0) inheriting 0.92
                // progress from its linked original -> EXCLUDE (prevents auto-download/evict loop!)
                dao.upsertItem(
                    sampleAudioRow("ep-orig-played", feed.id, publishedAt = "2026-11-18T00:00:00Z"),
                    markDirty = false,
                )
                dao.setItemReadProgress("ep-orig-played", 0.92, "2026-11-18T01:00:00Z")
                dao.upsertItem(
                    sampleAudioRow(
                        "ep-reb-inherited",
                        feed.id,
                        publishedAt = "2026-11-26T00:00:00Z",
                    ),
                    markDirty = false,
                )
                dao.upsertRebroadcastLinks(
                    listOf(
                        RebroadcastLinkEntity(
                            originalEntryId = "ep-orig-played",
                            rebroadcastEntryId = "ep-reb-inherited",
                            status = "linked",
                            hasUpdates = false,
                            createdAt = "2026-11-26T00:00:00Z",
                            updatedAt = "2026-11-26T00:00:00Z",
                        )
                    )
                )

                // 1. Fresh unplayed episode (readAt = null, progress = 0.0) -> INCLUDE
                dao.upsertItem(
                    sampleAudioRow("ep-fresh", feed.id, publishedAt = "2026-11-25T00:00:00Z"),
                    markDirty = false,
                )
                // 2. Show notes peeked in Reader (readAt set, progress = 0.0) -> INCLUDE
                dao.upsertItem(
                    sampleAudioRow("ep-notes-peek", feed.id, publishedAt = "2026-11-24T00:00:00Z"),
                    markDirty = false,
                )
                dao.setItemReadAt("ep-notes-peek", "2026-11-24T01:00:00Z")

                // 3. Briefly streamed before Wi-Fi (readAt set, progress = 0.10) -> INCLUDE
                dao.upsertItem(
                    sampleAudioRow("ep-streamed-10", feed.id, publishedAt = "2026-11-23T00:00:00Z"),
                    markDirty = false,
                )
                dao.setItemReadProgress("ep-streamed-10", 0.10, "2026-11-23T01:00:00Z")

                // 4. Just under played threshold (progress = 0.89) -> INCLUDE
                dao.upsertItem(
                    sampleAudioRow("ep-boundary-89", feed.id, publishedAt = "2026-11-22T12:00:00Z"),
                    markDirty = false,
                )
                dao.setItemReadProgress("ep-boundary-89", 0.89, "2026-11-22T13:00:00Z")

                // 5. Reached >= 0.90 played threshold (not yet auto-finished) -> EXCLUDE
                dao.upsertItem(
                    sampleAudioRow("ep-played-90", feed.id, publishedAt = "2026-11-22T00:00:00Z"),
                    markDirty = false,
                )
                dao.setItemReadProgress("ep-played-90", 0.90, "2026-11-22T01:00:00Z")

                // 6. Marked finished via consumption log (progress = 0.0) -> EXCLUDE
                dao.upsertItem(
                    sampleAudioRow("ep-finished", feed.id, publishedAt = "2026-11-21T00:00:00Z"),
                    markDirty = false,
                )
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-fin",
                        entryId = "ep-finished",
                        ts = "2026-11-21T01:00:00Z",
                        status = "consumed",
                        notes = null,
                        createdAt = "2026-11-21T01:00:00Z",
                    )
                )

                // 7. Dismissed / archived -> EXCLUDE
                dao.upsertItem(
                    sampleAudioRow("ep-archived", feed.id, publishedAt = "2026-11-20T00:00:00Z"),
                    markDirty = false,
                )
                dao.setItemStatusAndReadAt("ep-archived", "archived", "2026-11-20T01:00:00Z")

                val ids = dao.getUncachedAudioIdsForFeed(feed.id, MAX_AUTO_DOWNLOAD_PER_FEED)
                assertEquals(
                    listOf("ep-fresh", "ep-notes-peek", "ep-streamed-10", "ep-boundary-89"),
                    ids,
                )
            }
        }

    @Test
    fun `playEntry populates currentRemoteAudioUrl and deduplicates external Cast bar without ReaderUiState`() =
        runTest {
            val env = TestRocheEnv(tempDir, "player_remote_url_cast_bar.preferences_pb")
            val playerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
            val playerController =
                createManagedPlayerController(
                    scope = playerScope,
                    repository = env.repository,
                    settingsRepository = env.settings,
                    orchestrator = orchestrator,
                    playerBackend = NoOpAudioPlayerBackend(),
                    observerScope = null,
                )
            try {
                val audioEpisode =
                    sampleEntry(
                        id = "local-ep-42",
                        contentType = ContentType.AUDIO,
                        entryKind = EntryKind.PODCAST_EPISODE,
                        audioUrl = "https://CDN.Example.com/episodes/42.mp3",
                    )
                assertEquals(
                    "https://cdn.example.com/episodes/42.mp3",
                    CastAudioSourceResolver.resolveEntryPublicAudioUrl(audioEpisode),
                )

                playerController.playEntry(
                    entry = audioEpisode,
                    sourceUriOrPath = "/data/user/0/com.grayvines.roche/files/ep42.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                )
                val audioPlayerState = playerController.state.value
                assertEquals("local-ep-42", audioPlayerState.currentEntryId)
                assertEquals(
                    "https://cdn.example.com/episodes/42.mp3",
                    audioPlayerState.currentRemoteAudioUrl,
                )

                val castSameUrlDifferentId =
                    ChromecastUiState(
                        isConnected = true,
                        connectedDeviceName = "Living Room Speaker",
                        remoteMedia =
                            CastRemoteMediaState(
                                contentId = "https://cdn.example.com/episodes/42.mp3",
                                mediaId = "remote-different-id",
                                title = "Episode 42",
                                isPlaying = true,
                            ),
                    )
                // Without URL, differing mediaId looks like external Cast media
                assertTrue(
                    shouldShowExternalCastBar(
                        castState = castSameUrlDifferentId,
                        activeAudioEntryId = audioPlayerState.currentEntryId,
                        activeAudioRemoteUrl = null,
                    )
                )
                // With synchronous PodcastPlayerState.currentRemoteAudioUrl, Cast bar deduplicates
                // without needing ReaderUiState hydration
                assertFalse(
                    shouldShowExternalCastBar(
                        castState = castSameUrlDifferentId,
                        activeAudioEntryId = audioPlayerState.currentEntryId,
                        activeAudioRemoteUrl = audioPlayerState.currentRemoteAudioUrl,
                    )
                )

                // Different remote URL + different mediaId still shows the external Cast bar
                val castDifferentUrl =
                    castSameUrlDifferentId.copy(
                        remoteMedia =
                            castSameUrlDifferentId.remoteMedia?.copy(
                                contentId = "https://other.example.com/different.mp3"
                            )
                    )
                assertTrue(
                    shouldShowExternalCastBar(
                        castState = castDifferentUrl,
                        activeAudioEntryId = audioPlayerState.currentEntryId,
                        activeAudioRemoteUrl = audioPlayerState.currentRemoteAudioUrl,
                    )
                )

                // Video podcast episode resolves videoUrl into currentRemoteAudioUrl
                val videoEpisode =
                    sampleEntry(
                        id = "vid-ep-1",
                        contentType = ContentType.VIDEO,
                        entryKind = EntryKind.PODCAST_EPISODE,
                        audioUrl = null,
                        videoUrl = "https://cdn.example.com/episodes/vid1.mp4",
                    )
                assertEquals(
                    "https://cdn.example.com/episodes/vid1.mp4",
                    CastAudioSourceResolver.resolveEntryPublicAudioUrl(videoEpisode),
                )
                playerController.playEntry(
                    entry = videoEpisode,
                    sourceUriOrPath = "https://cdn.example.com/episodes/vid1.mp4",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                )
                assertEquals(
                    "https://cdn.example.com/episodes/vid1.mp4",
                    playerController.state.value.currentRemoteAudioUrl,
                )

                // Local/private URLs resolve to null in both helper and PodcastPlayerState
                val localOnly =
                    sampleEntry(
                        id = "local-only",
                        url = "localpdf://12345678-1234-1234-1234-1234567890ab/book.pdf",
                        audioUrl = "http://localhost/audio.mp3",
                    )
                assertNull(CastAudioSourceResolver.resolveEntryPublicAudioUrl(localOnly))
                playerController.playEntry(
                    entry = localOnly,
                    sourceUriOrPath = "/data/local/audio.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                )
                assertEquals("local-only", playerController.state.value.currentEntryId)
                assertNull(playerController.state.value.currentRemoteAudioUrl)

                // stopAndClear resets currentEntryId and currentRemoteAudioUrl atomically
                playerController.playEntry(
                    entry = audioEpisode,
                    sourceUriOrPath = "https://cdn.example.com/episodes/42.mp3",
                    speed = 1.0f,
                    skipSilenceEnabled = false,
                )
                assertEquals(
                    "https://cdn.example.com/episodes/42.mp3",
                    playerController.state.value.currentRemoteAudioUrl,
                )
                playerController.stopAndClear()
                assertNull(playerController.state.value.currentEntryId)
                assertNull(playerController.state.value.currentRemoteAudioUrl)
            } finally {
                playerController.releaseController()
                playerScope.cancel()
                env.close()
            }
        }

    private fun sampleEntry(
        id: String,
        url: String = "https://example.com/$id",
        contentType: ContentType = ContentType.ARTICLE,
        entryKind: EntryKind = EntryKind.ARTICLE,
        status: ItemStatus = ItemStatus.UNREAD,
        readAt: String? = null,
        readProgress: Double = 0.0,
        isFinished: Boolean = false,
        audioUrl: String? = null,
        videoUrl: String? = null,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-1",
            feedTitle = "Test Feed",
            title = "Title $id",
            url = url,
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = contentType,
            status = status,
            isFavorite = false,
            isCachedOffline = true,
            publishedAt = "2026-11-20T00:00:00Z",
            createdAt = "2026-11-20T00:00:00Z",
            readProgress = readProgress,
            thumbnailMediaId = null,
            duration = "30:00",
            tags = emptyList(),
            readAt = readAt,
            audioUrl = audioUrl,
            videoUrl = videoUrl,
            entryKind = entryKind,
            isFinished = isFinished,
        )

    private fun sampleAudioRow(
        id: String,
        feedId: String?,
        status: String = "unread",
        readAt: String? = null,
        readProgress: Double = 0.0,
        isCachedOffline: Boolean = false,
        publishedAt: String = "2026-11-20T00:00:00Z",
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Test Podcast",
            title = "Episode $id",
            url = "https://pod.example.com/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = "audio",
            status = status,
            isFavorite = false,
            isCachedOffline = isCachedOffline,
            publishedAt = publishedAt,
            createdAt = publishedAt,
            readProgress = readProgress,
            thumbnailMediaId = null,
            duration = "25:00",
            readAt = readAt,
            audioUrl = "https://cdn.example.com/$id.mp3",
            entryKind = "podcast_episode",
        )
}
