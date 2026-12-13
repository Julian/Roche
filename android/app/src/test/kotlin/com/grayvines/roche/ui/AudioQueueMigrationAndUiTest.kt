@file:Suppress("StringLiteralDuplication", "MagicNumber")

package com.grayvines.roche.ui

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.migrateAudioQueueToUpNext
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.ui.queue.QueueFeatureModel
import com.grayvines.roche.ui.queue.computeEpisodeRemainingSeconds
import com.grayvines.roche.ui.queue.computeQueueCountBadge
import com.grayvines.roche.ui.queue.computeQueueRemainingSeconds
import com.grayvines.roche.ui.queue.formatEpisodeQueueSubtitle
import com.grayvines.roche.ui.queue.formatQueueRemainingLabel
import com.grayvines.roche.ui.shell.MainUiState
import com.grayvines.roche.ui.shell.UndoActionEvent
import com.grayvines.roche.ui.shell.UndoActionKind
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AudioQueueMigrationAndUiTest {
    @TempDir lateinit var tempDir: File
    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir)
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `migrateAudioQueueToUpNext merges legacy IDs after synced entries without clobbering`() =
        runTest {
            seedAudioEpisodes(listOf("synced-1", "legacy-1", "legacy-2", "archived-1"))
            env.database
                .dao()
                .upsertItem(
                    buildAudioRow("archived-1").copy(status = "archived", inboxState = "dismissed"),
                    markDirty = false,
                )
            // Peer already synced synced-1 into UP_NEXT_COLLECTION_ID
            env.repository.audioQueue.enqueue("synced-1", AudioQueuePlacement.END)
            env.settings.update {
                it.copy(
                    queueItemIds = listOf("legacy-1", "synced-1", "archived-1", "legacy-2"),
                    migratedAudioQueueToUpNext = false,
                )
            }

            migrateAudioQueueToUpNext(
                repository = env.repository,
                settingsRepository = env.settings,
                snapshotFlow = env.repository.snapshot,
            )

            assertEquals(
                listOf("synced-1", "legacy-1", "legacy-2"),
                env.repository.audioQueue.getQueueEntryIds(),
            )
            val afterSettings = env.settings.settings.first()
            assertTrue(afterSettings.migratedAudioQueueToUpNext)
            assertEquals(emptyList<String>(), afterSettings.queueItemIds)

            // Idempotent on second invocation
            migrateAudioQueueToUpNext(
                repository = env.repository,
                settingsRepository = env.settings,
                snapshotFlow = env.repository.snapshot,
            )
            assertEquals(
                listOf("synced-1", "legacy-1", "legacy-2"),
                env.repository.audioQueue.getQueueEntryIds(),
            )
        }

    @Test
    fun `QueueFeatureModel mutations and clear undo persist to synced AudioQueueStore`() = runTest {
        seedAudioEpisodes(listOf("ep-1", "ep-2", "ep-3"))
        val snap = env.repository.snapshot.first { it.entries.size == 3 }
        val controller = PodcastPlayerController(scope = backgroundScope)
        val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
        val undoEvents = ArrayList<UndoActionEvent>()
        val feature =
            QueueFeatureModel(
                inbox = env.repository.inbox,
                audioQueue = env.repository.audioQueue,
                playerController = controller,
                playbackOrchestrator = orchestrator,
                latestEntries = { snap.entries },
                onCloseContextSheet = {},
                onShowStatusMessage = {},
                onShowUndoAction = { undoEvents.add(it) },
                onRefreshOfflineSizes = {},
            )

        feature.addToQueue("ep-1", playNext = false)
        feature.addToQueue("ep-2", playNext = false)
        feature.addToQueue("ep-3", playNext = true)
        assertEquals(listOf("ep-3", "ep-1", "ep-2"), env.repository.audioQueue.getQueueEntryIds())

        feature.moveToEnd("ep-3")
        assertEquals(listOf("ep-1", "ep-2", "ep-3"), env.repository.audioQueue.getQueueEntryIds())

        feature.clearQueue()
        assertEquals(emptyList<String>(), env.repository.audioQueue.getQueueEntryIds())
        val undoKind = undoEvents.last().kind as UndoActionKind.RestoreAudioQueue
        assertEquals(listOf("ep-1", "ep-2", "ep-3"), undoKind.previousEntryIds)

        feature.restoreAudioQueue(undoKind.previousEntryIds)
        assertEquals(listOf("ep-1", "ep-2", "ep-3"), env.repository.audioQueue.getQueueEntryIds())
        controller.releaseController()
    }

    @Test
    fun `remaining duration helpers and Queue tab count badge account for progress and dedup`() {
        val epFull = sampleAudioEntry("ep-1", duration = "1:00:00", readProgress = 0.0)
        val epHalf = sampleAudioEntry("ep-2", duration = "48:00", readProgress = 0.5)
        val epNoDur = sampleAudioEntry("ep-3", duration = null, readProgress = 0.0)
        val epAlmostDone = sampleAudioEntry("ep-4", duration = "40:00", readProgress = 0.98)
        val epFinished =
            sampleAudioEntry("ep-5", duration = "40:00", readProgress = 0.25)
                .copy(isFinished = true)

        assertEquals(3_600L, computeEpisodeRemainingSeconds(epFull))
        assertEquals(1_440L, computeEpisodeRemainingSeconds(epHalf))
        assertEquals(0L, computeEpisodeRemainingSeconds(epAlmostDone))
        assertEquals(0L, computeEpisodeRemainingSeconds(epFinished))
        assertNull(computeEpisodeRemainingSeconds(epNoDur))
        assertEquals(5_040L, computeQueueRemainingSeconds(listOf(epFull, epHalf, epNoDur)))
        assertEquals("1h 24m left", formatQueueRemainingLabel(listOf(epFull, epHalf, epNoDur)))
        assertNull(formatQueueRemainingLabel(listOf(epNoDur)))
        assertEquals("Tech Pod · 24m left", formatEpisodeQueueSubtitle(epHalf))
        assertEquals("Tech Pod · 1h", formatEpisodeQueueSubtitle(epFull))

        // Standalone Audio Up Next counts in Queue tab badge even when Want & In-Progress are empty
        val state =
            MainUiState(
                allEntries = listOf(epFull, epHalf),
                audioQueueEntryIds = listOf("ep-1", "ep-2"),
            )
        assertEquals(2, computeQueueCountBadge(state))
    }

    @Test
    fun `QueueFeatureModel blocks archived or finished enqueue and moveToTop avoids noop toast`() =
        runTest {
            seedAudioEpisodes(listOf("ep-1", "ep-2", "ep-arch", "ep-fin"))
            env.database
                .dao()
                .upsertItem(
                    buildAudioRow("ep-arch").copy(status = "archived", inboxState = "dismissed"),
                    markDirty = false,
                )
            env.database
                .dao()
                .upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-fin",
                        entryId = "ep-fin",
                        ts = "2026-08-02T00:00:00Z",
                        status = "consumed",
                        createdAt = "2026-08-02T00:00:00Z",
                    )
                )
            val snap = env.repository.snapshot.first { it.entries.size == 4 }
            val controller = PodcastPlayerController(scope = backgroundScope)
            val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
            val messages = ArrayList<String>()
            val feature =
                QueueFeatureModel(
                    inbox = env.repository.inbox,
                    audioQueue = env.repository.audioQueue,
                    playerController = controller,
                    playbackOrchestrator = orchestrator,
                    latestEntries = { snap.entries },
                    onCloseContextSheet = {},
                    onShowStatusMessage = { messages.add(it) },
                    onShowUndoAction = {},
                    onRefreshOfflineSizes = {},
                )

            feature.addToQueue("ep-arch", playNext = false)
            feature.addToQueue("ep-fin", playNext = true)
            assertEquals(emptyList<String>(), env.repository.audioQueue.getQueueEntryIds())
            assertTrue(messages.isEmpty())

            feature.addToQueue("ep-1", playNext = false)
            feature.addToQueue("ep-2", playNext = false)
            messages.clear()

            // Already at top: no status toast emitted
            feature.moveToTop("ep-1")
            assertTrue(messages.isEmpty())

            // Moving index 1 to top updates order to index 0 and emits status toast
            feature.moveToTop("ep-2")
            assertEquals(listOf("ep-2", "ep-1"), env.repository.audioQueue.getQueueEntryIds())
            assertEquals(listOf("Moved to top of Audio Up Next"), messages)
            controller.releaseController()
        }

    @Test
    fun `playAudioEntry does not enqueue archived episodes and video podcasts resolve videoUrl`() =
        runTest {
            seedAudioEpisodes(listOf("ep-arch"))
            env.database
                .dao()
                .upsertItem(
                    buildAudioRow("ep-arch").copy(status = "archived", inboxState = "dismissed"),
                    markDirty = false,
                )
            val controller = PodcastPlayerController(scope = backgroundScope)
            val orchestrator = PodcastPlaybackOrchestrator(env.repository, env.settings)
            orchestrator.playAudioEntry(controller, "ep-arch")
            assertEquals(emptyList<String>(), env.repository.audioQueue.getQueueEntryIds())
            controller.releaseController()

            val videoPodcast =
                sampleAudioEntry("ep-vid", duration = "20:00", readProgress = 0.0)
                    .copy(
                        contentType = ContentType.VIDEO,
                        audioUrl = null,
                        videoUrl = "https://cdn.example.com/ep-vid.mp4",
                    )
            val plainVideo = videoPodcast.copy(id = "yt-1", entryKind = EntryKind.VIDEO)
            assertTrue(videoPodcast.isPlayableAudio)
            assertFalse(plainVideo.isPlayableAudio)
            assertEquals(
                "https://cdn.example.com/ep-vid.mp4",
                env.repository.resolveAudioPlaybackSource(videoPodcast),
            )
            assertEquals(
                "https://cdn.example.com/ep-vid.mp4",
                env.repository.resolveRemoteAudioUrl(videoPodcast),
            )
        }

    internal suspend fun seedAudioEpisodes(ids: List<String>) {
        val dao = env.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = "pod-ui",
                title = "Tech Pod",
                url = "https://pod.example.com/ui.xml",
                feedType = "podcast",
            ),
            markDirty = false,
        )
        for (id in ids) {
            dao.upsertItem(buildAudioRow(id), markDirty = false)
        }
    }

    internal fun buildAudioRow(id: String): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = "pod-ui",
            feedUrl = "https://pod.example.com/ui.xml",
            feedTitle = "Tech Pod",
            title = "Episode $id",
            url = "https://pod.example.com/$id",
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
            audioUrl = "https://cdn.example.com/$id.mp3",
        )

    internal fun sampleAudioEntry(
        id: String,
        duration: String?,
        readProgress: Double,
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "pod-ui",
            feedTitle = "Tech Pod",
            title = "Episode $id",
            url = "https://pod.example.com/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.AUDIO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-08-01T00:00:00Z",
            readProgress = readProgress,
            thumbnailMediaId = null,
            duration = duration,
            tags = emptyList(),
            audioUrl = "https://cdn.example.com/$id.mp3",
            entryKind = EntryKind.PODCAST_EPISODE,
        )
}
