package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.copyBoundedStreamToFile
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.deterministicAutoLogId
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.feedGuidIdentifierValue
import com.grayvines.roche.data.feeds.InvalidAntennaPodBackupException
import com.grayvines.roche.data.feeds.commitAntennaPodBackupWithOutcome
import com.grayvines.roche.data.feeds.previewAntennaPodBackup
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.playback.parseMetadataJsonChapters
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class AntennaPodBackupImporterTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `dry run makes zero writes and commit imports full rich backup with exact parity`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val backupFile = buildFullRichAntennaPodFixture(File(tempDir, "rich.db"))
                val dao = env.database.dao()
                // Seed one pre-existing Up Next episode in Roche to verify imported queue merges
                // ahead
                val existingFeedId = deterministicFeedId("https://existing.example.com/feed.xml")
                dao.upsertFeed(
                    FeedRow(
                        id = existingFeedId,
                        title = "Existing Pod",
                        url = "https://existing.example.com/feed.xml",
                        feedType = FeedType.PODCAST.wireValue,
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    samplePodcastItemRow(
                        id = "existing-q-1",
                        feedId = existingFeedId,
                        feedTitle = "Existing Pod",
                        title = "Existing Queued Ep",
                        url = "https://existing.example.com/ep1",
                        audioUrl = "https://cdn.existing.example.com/ep1.mp3",
                    ),
                    markDirty = false,
                )
                env.repository.audioQueue.enqueue("existing-q-1", AudioQueuePlacement.END)
                val entriesBeforeDryRun = dao.getAllEntries().size

                val preview =
                    previewAntennaPodBackup(env.database, backupFile, nowMs = FIXED_NOW_MS)
                assertTrue(preview.dryRun)
                assertEquals(entriesBeforeDryRun, dao.getAllEntries().size)
                assertEquals(4, preview.feedsCreated)
                assertEquals(0, preview.feedsMatched)
                assertEquals(3, preview.feedsSkipped)
                assertEquals(8, preview.episodesCreated)
                assertEquals(1, preview.episodesSkipped)
                assertEquals(3, preview.finishedLogged)
                assertEquals(2, preview.favoritesAdded)
                assertEquals(2, preview.chaptersImported)
                assertEquals(3, preview.queueItemsRestored)
                assertTrue(preview.warningCount >= 2)

                val committed =
                    commitAntennaPodBackupWithOutcome(
                            env.database,
                            backupFile,
                            nowMs = FIXED_NOW_MS,
                        )
                        .report
                assertFalse(committed.dryRun)
                assertEquals(preview.copy(dryRun = false), committed)

                // Verify Feed 1 all 9 podcast settings + custom_title
                val techFeedId = deterministicFeedId("https://tech.example.com/feed.xml")
                val techSource = dao.getFeedSourceById(techFeedId)
                assertNotNull(techSource)
                assertEquals("Custom Tech Pod", techSource!!.feedTitle)
                assertTrue(techSource.isActive)
                assertTrue(techSource.showInInbox)
                assertTrue(techSource.autoDownloadEpisodes)
                assertEquals(1.5f, techSource.customPlaybackSpeed)
                assertEquals(30, techSource.skipIntroSecs)
                assertEquals(45, techSource.skipEndingSecs)
                assertEquals(true, techSource.skipSilence)
                assertEquals(NewEpisodesAction.QUEUE_BOTTOM.wireValue, techSource.newEpisodesAction)
                assertEquals("interview", techSource.includeFilter)
                assertEquals("bonus", techSource.excludeFilter)
                assertEquals(300, techSource.minDurationSecs)

                // Verify archived & touched unsubscribed feeds are inactive and hidden from inbox
                val archivedSource =
                    dao.getFeedSourceById(
                        deterministicFeedId("https://archived.example.com/rss.xml")
                    )
                assertNotNull(archivedSource)
                assertFalse(archivedSource!!.isActive)
                assertFalse(archivedSource.showInInbox)
                val touchedSource =
                    dao.getFeedSourceById(
                        deterministicFeedId("https://touched.example.com/rss.xml")
                    )
                assertNotNull(touchedSource)
                assertFalse(touchedSource!!.isActive)
                assertFalse(touchedSource.showInInbox)
                // Untouched unsubscribed, password, and SSRF feeds must NOT exist
                assertNull(
                    dao.getFeedSourceById(
                        deterministicFeedId("https://preview.example.com/rss.xml")
                    )
                )
                assertNull(
                    dao.getFeedSourceById(
                        deterministicFeedId("https://private.example.com/rss.xml")
                    )
                )
                assertNull(
                    dao.getFeedSourceById(deterministicFeedId("http://127.0.0.1:8080/feed.xml"))
                )

                // Verify Ep 101: mixed-case pubDate, feed_guid, chapters with SSRF link stripped
                val ep101Id =
                    deterministicItemId(
                        "https://tech.example.com/feed.xml",
                        "https://tech.example.com/ep101",
                    )
                val ep101 = dao.getEntryById(ep101Id)!!
                assertEquals("2025-06-15T15:06:40.000Z", ep101.publishedAt)
                assertEquals("unread", dao.getEntryStateById(ep101Id)?.inboxState)
                assertEquals(
                    ep101Id,
                    dao.getEntryIdByIdentifier(
                        SCHEME_FEED_GUID,
                        feedGuidIdentifierValue(techFeedId, "guid-101")!!,
                    ),
                )
                val chapters = parseMetadataJsonChapters(ep101.metadataJson)
                assertEquals(2, chapters.size)
                assertEquals("https://tech.example.com/intro", chapters[0].link)
                assertEquals("https://tech.example.com/ch1.png", chapters[0].imageUrl)
                assertNull(chapters[1].link)
                assertNull(chapters[1].imageUrl)

                // Verify all 4 InboxState cases
                val ep102Id =
                    deterministicItemId(
                        "https://tech.example.com/feed.xml",
                        "https://tech.example.com/ep102",
                    )
                val ep103Id =
                    deterministicItemId(
                        "https://tech.example.com/feed.xml",
                        "https://tech.example.com/ep103",
                    )
                val ep104Id =
                    deterministicItemId(
                        "https://tech.example.com/feed.xml",
                        "https://tech.example.com/ep104",
                    )
                val ep105Id =
                    deterministicItemId(
                        "https://tech.example.com/feed.xml",
                        "https://tech.example.com/ep105",
                    )
                val ep701Id =
                    deterministicItemId(
                        "https://video.example.com/feed.xml",
                        "https://video.example.com/ep701",
                    )
                assertEquals("unread", dao.getEntryStateById(ep102Id)?.inboxState)
                assertEquals(0.3, dao.getEntryStateById(ep102Id)!!.progress, 1e-4)
                assertEquals("dismissed", dao.getEntryStateById(ep103Id)?.inboxState)
                assertEquals("dismissed", dao.getEntryStateById(ep104Id)?.inboxState)
                assertEquals(1.0, dao.getEntryStateById(ep104Id)!!.progress, 1e-4)
                assertNotNull(dao.getConsumptionLogById(deterministicAutoLogId(ep104Id)))

                // Verify video podcast episode
                val ep701Content = dao.getEntryContentById(ep701Id)!!
                assertEquals("video", ep701Content.contentType)
                assertNull(ep701Content.audioUrl)
                assertEquals("https://cdn.video.example.com/ep701.mp4", ep701Content.videoUrl)

                // Verify Favorites
                assertEquals(1, dao.hasCollectionMembership(STARRED_COLLECTION_ID, ep102Id))
                assertEquals(1, dao.hasCollectionMembership(STARRED_COLLECTION_ID, ep104Id))

                // Verify exact Up Next queue order merged ahead of existing Roche queue (excluding
                // finished ep104)
                val queueIds =
                    dao.getCollectionMemberships(UP_NEXT_COLLECTION_ID).map { it.entryId }
                assertEquals(listOf(ep102Id, ep105Id, ep701Id, "existing-q-1"), queueIds)
            } finally {
                env.close()
            }
        }

    @Test
    fun `re-import is 100 percent idempotent with zero updates or mutations`() = runTest {
        val env = TestRocheEnv(tempDir)
        try {
            val backupFile = buildFullRichAntennaPodFixture(File(tempDir, "idempotent.db"))
            val first =
                commitAntennaPodBackupWithOutcome(env.database, backupFile, nowMs = FIXED_NOW_MS)
            assertTrue(first.mutated)

            val secondPreview =
                previewAntennaPodBackup(env.database, backupFile, nowMs = FIXED_NOW_MS + 30_000L)
            assertEquals(0, secondPreview.queueItemsRestored)

            val second =
                commitAntennaPodBackupWithOutcome(
                    env.database,
                    backupFile,
                    nowMs = FIXED_NOW_MS + 60_000L,
                )
            assertFalse(second.mutated)
            assertEquals(0, second.report.feedsCreated)
            assertEquals(4, second.report.feedsMatched)
            assertEquals(0, second.report.feedsUpdated)
            assertEquals(0, second.report.episodesCreated)
            assertEquals(0, second.report.episodesUpdated)
            assertEquals(0, second.report.finishedLogged)
            assertEquals(0, second.report.favoritesAdded)
            assertEquals(0, second.report.chaptersImported)
            assertEquals(0, second.report.queueItemsRestored)
        } finally {
            env.close()
        }
    }

    @Test
    fun `monotonic protection preserves custom feed speed forward progress and finished state`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val backupFile = buildFullRichAntennaPodFixture(File(tempDir, "monotonic.db"))
                val dao = env.database.dao()
                val techFeedId = deterministicFeedId("https://tech.example.com/feed.xml")
                // Existing feed with customized speed 2.0x and placeholder URL title
                dao.upsertFeed(
                    FeedRow(
                        id = techFeedId,
                        title = "https://tech.example.com/feed.xml",
                        url = "https://tech.example.com/feed.xml",
                        feedType = FeedType.PODCAST.wireValue,
                        customPlaybackSpeed = 2.0f,
                    ),
                    markDirty = false,
                )
                // Pre-existing Ep 102 with forward progress 0.8 (backup only has 0.3)
                val ep102Id =
                    deterministicItemId(
                        "https://tech.example.com/feed.xml",
                        "https://tech.example.com/ep102",
                    )
                dao.upsertItem(
                    samplePodcastItemRow(
                        id = ep102Id,
                        feedId = techFeedId,
                        feedTitle = "Tech",
                        title = "Ep 102",
                        url = "https://tech.example.com/ep102",
                        audioUrl = "https://cdn.tech.example.com/ep102.mp3",
                        readProgress = 0.8,
                    ),
                    markDirty = false,
                )
                // Pre-existing Ep 105 already finished in Roche (backup has it unread + in Queue!)
                val ep105Id =
                    deterministicItemId(
                        "https://tech.example.com/feed.xml",
                        "https://tech.example.com/ep105",
                    )
                dao.upsertItem(
                    samplePodcastItemRow(
                        id = ep105Id,
                        feedId = techFeedId,
                        feedTitle = "Tech",
                        title = "Ep 105",
                        url = "https://tech.example.com/ep105",
                        audioUrl = "https://cdn.tech.example.com/ep105.mp3",
                        status = "archived",
                        readProgress = 1.0,
                    ),
                    markDirty = false,
                )
                dao.insertConsumptionLogIgnore(
                    ConsumptionLogEntity(
                        id = deterministicAutoLogId(ep105Id),
                        entryId = ep105Id,
                        ts = "2026-08-01T12:00:00.000Z",
                        status = ConsumptionStatus.CONSUMED.wireValue,
                        createdAt = "2026-08-01T12:00:00.000Z",
                    )
                )

                val report =
                    commitAntennaPodBackupWithOutcome(
                            env.database,
                            backupFile,
                            nowMs = FIXED_NOW_MS,
                        )
                        .report
                assertEquals(1, report.feedsMatched)
                assertEquals(1, report.feedsUpdated)

                // Custom speed 2.0x preserved; placeholder title healed; default settings
                // backfilled
                val updatedSource = dao.getFeedSourceById(techFeedId)!!
                assertEquals("Custom Tech Pod", updatedSource.feedTitle)
                assertEquals(2.0f, updatedSource.customPlaybackSpeed)
                assertEquals(30, updatedSource.skipIntroSecs)
                assertEquals(45, updatedSource.skipEndingSecs)

                // Forward progress 0.8 NOT regressed to 0.3
                assertEquals(0.8, dao.getEntryStateById(ep102Id)!!.progress, 1e-4)

                // Already-finished ep105 stays finished & dismissed and is NOT re-queued
                assertTrue(dao.hasConsumedLogForEntry(ep105Id))
                assertEquals("dismissed", dao.getEntryStateById(ep105Id)?.inboxState)
                val queueIds =
                    dao.getCollectionMemberships(UP_NEXT_COLLECTION_ID).map { it.entryId }
                assertFalse(ep105Id in queueIds)
            } finally {
                env.close()
            }
        }

    @Test
    fun `legacy minimal schema imports cleanly and invalid or oversized files are rejected`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val legacyFile = buildLegacyMinimalAntennaPodFixture(File(tempDir, "legacy.db"))
                val report =
                    commitAntennaPodBackupWithOutcome(
                            env.database,
                            legacyFile,
                            nowMs = FIXED_NOW_MS,
                        )
                        .report
                assertEquals(1, report.feedsCreated)
                assertEquals(1, report.episodesCreated)
                assertEquals(0, report.warningCount)

                val corruptFile =
                    File(tempDir, "not-sqlite.db").apply { writeText("not a sqlite db") }
                val corruptErr =
                    assertThrows(InvalidAntennaPodBackupException::class.java) {
                        runBlocking {
                            previewAntennaPodBackup(env.database, corruptFile, nowMs = FIXED_NOW_MS)
                        }
                    }
                assertTrue(corruptErr.message.orEmpty().isNotBlank())

                val missingTables = buildEmptyTablesSqliteFile(File(tempDir, "empty-tables.db"))
                val missingErr =
                    assertThrows(InvalidAntennaPodBackupException::class.java) {
                        runBlocking {
                            previewAntennaPodBackup(
                                env.database,
                                missingTables,
                                nowMs = FIXED_NOW_MS,
                            )
                        }
                    }
                assertTrue(missingErr.message.orEmpty().contains("Feeds"))

                val oversizedDest = File(tempDir, "oversized.db")
                val oversizedResult =
                    copyBoundedStreamToFile(
                        input = ByteArrayInputStream(ByteArray(128) { 1 }),
                        dest = oversizedDest,
                        maxBytes = 64L,
                    )
                assertTrue(oversizedResult.isFailure)
                assertFalse(oversizedDest.exists())
            } finally {
                env.close()
            }
        }

    @Test
    fun `viewmodel preview confirm dismiss and error always clean up staged temp files`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val env = TestRocheEnv(tempDir)
            var vm: MainViewModel? = null
            try {
                val model =
                    MainViewModel(repository = env.repository, settingsRepository = env.settings)
                vm = model

                // 1. Preview + Dismiss cleans up staged file
                val stagedDismiss = buildLegacyMinimalAntennaPodFixture(File(tempDir, "stage1.db"))
                model.dispatch(MainAction.PreviewAntennaPodImport(stagedDismiss, "stage1.db"))
                val modal1 =
                    model.modalState
                        .first {
                            val m = it.activeModal as? ActiveModalSheet.AntennaPodImport
                            m != null && !m.isLoadingPreview
                        }
                        .activeModal as ActiveModalSheet.AntennaPodImport
                assertEquals(1, modal1.previewReport?.feedsCreated)
                model.dispatch(MainAction.DismissAntennaPodImport)
                assertNull(model.modalState.first { it.activeModal == null }.activeModal)
                assertFalse(stagedDismiss.exists())

                // 2. Preview + Confirm commits, closes sheet, deletes staged file
                val stagedCommit = buildLegacyMinimalAntennaPodFixture(File(tempDir, "stage2.db"))
                model.dispatch(MainAction.PreviewAntennaPodImport(stagedCommit, "stage2.db"))
                val modal2 =
                    model.modalState.first {
                        val m = it.activeModal as? ActiveModalSheet.AntennaPodImport
                        m != null && !m.isLoadingPreview && m.previewReport != null
                    }
                assertNotNull(modal2.activeModal)
                model.dispatch(MainAction.ConfirmAntennaPodImport)
                assertNull(model.modalState.first { it.activeModal == null }.activeModal)
                assertFalse(stagedCommit.exists())
                assertEquals(1, env.database.dao().getAllFeedSources().size)

                // 3. Invalid file deletes staged file immediately and shows error
                val stagedInvalid =
                    File(tempDir, "bad.db").apply { writeText("corrupt backup bytes") }
                model.dispatch(MainAction.PreviewAntennaPodImport(stagedInvalid, "bad.db"))
                val errModal =
                    model.modalState
                        .first {
                            val m = it.activeModal as? ActiveModalSheet.AntennaPodImport
                            m != null && !m.isLoadingPreview
                        }
                        .activeModal as ActiveModalSheet.AntennaPodImport
                assertNotNull(errModal.errorMessage)
                assertFalse(stagedInvalid.exists())
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    private fun samplePodcastItemRow(
        id: String,
        feedId: String,
        feedTitle: String,
        title: String,
        url: String,
        audioUrl: String,
        status: String = "unread",
        readProgress: Double = 0.0,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = title,
            url = url,
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = "audio",
            status = status,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-08-01T00:00:00Z",
            createdAt = "2026-08-01T00:00:00Z",
            readProgress = readProgress,
            thumbnailMediaId = null,
            duration = "10:00",
            audioUrl = audioUrl,
        )

    private companion object {
        private const val FIXED_NOW_MS = 1_750_200_000_000L
    }
}
