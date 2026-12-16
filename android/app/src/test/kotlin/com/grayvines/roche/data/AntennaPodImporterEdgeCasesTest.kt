package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.feedGuidIdentifierValue
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.data.feeds.InvalidAntennaPodBackupException
import com.grayvines.roche.data.feeds.MAX_ANTENNAPOD_CHAPTERS_PER_ITEM
import com.grayvines.roche.data.feeds.commitAntennaPodBackup
import com.grayvines.roche.data.feeds.previewAntennaPodBackup
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.playback.parseMetadataJsonChapters
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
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
class AntennaPodImporterEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `re-importing deleted feed and episode clears feed item and membership tombstones`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                val backup = buildLegacyMinimalAntennaPodFixture(File(tempDir, "tombstones.db"))
                val feedUrl = "https://legacy.example.com/rss.xml"
                val epUrl = "https://legacy.example.com/ep1"
                val feedId = deterministicFeedId(feedUrl)
                val epId = deterministicItemId(feedUrl, epUrl)
                val ts = "2026-08-01T00:00:00.000Z"
                val hlc = "2026-08-01T00:00:00.000Z:0000:node"
                dao.upsertTombstone(
                    TombstoneEntity(TOMBSTONE_ENTITY_FEED, feedNaturalKey(feedUrl), ts, hlc, true)
                )
                dao.upsertTombstone(TombstoneEntity(TOMBSTONE_ENTITY_FEED, feedId, ts, hlc, true))
                dao.upsertTombstone(
                    TombstoneEntity(
                        TOMBSTONE_ENTITY_ITEM,
                        itemNaturalKey(feedUrl, epUrl),
                        ts,
                        hlc,
                        true,
                    )
                )
                dao.upsertTombstone(
                    TombstoneEntity(
                        TOMBSTONE_ENTITY_ITEM,
                        itemNaturalKey(null, epUrl),
                        ts,
                        hlc,
                        true,
                    )
                )
                dao.upsertTombstone(
                    TombstoneEntity(
                        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                        collectionEntryNaturalKey(feedId, epId),
                        ts,
                        hlc,
                        true,
                    )
                )

                val report = commitAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS)
                assertEquals(1, report.feedsCreated)
                assertEquals(1, report.episodesCreated)
                assertNull(dao.getTombstone(TOMBSTONE_ENTITY_FEED, feedNaturalKey(feedUrl)))
                assertNull(dao.getTombstone(TOMBSTONE_ENTITY_FEED, feedId))
                assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(feedUrl, epUrl)))
                assertNull(dao.getTombstone(TOMBSTONE_ENTITY_ITEM, itemNaturalKey(null, epUrl)))
                assertNull(
                    dao.getTombstone(
                        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                        collectionEntryNaturalKey(feedId, epId),
                    )
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `backfilled contentHtml and feedGuid mark existing clean entry dirty for sync`() = runTest {
        val env = TestRocheEnv(tempDir)
        try {
            val dao = env.database.dao()
            val backup = buildLegacyMinimalAntennaPodFixture(File(tempDir, "backfill-dirty.db"))
            val feedUrl = "https://legacy.example.com/rss.xml"
            val epUrl = "https://legacy.example.com/ep1"
            val feedId = deterministicFeedId(feedUrl)
            val epId = deterministicItemId(feedUrl, epUrl)
            dao.upsertFeed(
                FeedRow(
                    id = feedId,
                    title = "Legacy Cast",
                    url = feedUrl,
                    feedType = FeedType.PODCAST.wireValue,
                    siteUrl = "https://legacy.example.com",
                    description = "Old backup",
                ),
                markDirty = false,
            )
            // Existing clean entry already has summary/publishedAt/metadataJson, missing
            // contentHtml & feed_guid
            dao.upsertItem(
                sampleCleanEpisodeRow(
                    id = epId,
                    feedId = feedId,
                    title = "Legacy Episode 1",
                    url = epUrl,
                    audioUrl = "https://cdn.legacy.example.com/ep1.mp3",
                    summary = "Show notes",
                    contentHtml = null,
                    metadataJson = """{"enclosure_mime_type":"audio/mpeg"}""",
                ),
                markDirty = false,
            )
            assertFalse(dao.getEntryById(epId)!!.isLocalDirty)

            val report = commitAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS)
            assertEquals(1, report.episodesUpdated)
            val entry = dao.getEntryById(epId)!!
            assertTrue(entry.isLocalDirty)
            assertNotNull(dao.getEntryContentById(epId)?.contentHtml)
            assertEquals(
                epId,
                dao.getEntryIdByIdentifier(
                    SCHEME_FEED_GUID,
                    feedGuidIdentifierValue(feedId, "legacy-guid-1")!!,
                ),
            )
        } finally {
            env.close()
        }
    }

    @Test
    fun `dismissed episode stays out of Up Next and finished episode prunes existing queue entry`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                val backup = buildFullRichAntennaPodFixture(File(tempDir, "queue-rules.db"))
                val techFeedUrl = "https://tech.example.com/feed.xml"
                val techFeedId = deterministicFeedId(techFeedUrl)
                val ep102Id = deterministicItemId(techFeedUrl, "https://tech.example.com/ep102")
                val ep104Id = deterministicItemId(techFeedUrl, "https://tech.example.com/ep104")
                dao.upsertFeed(
                    FeedRow(
                        id = techFeedId,
                        title = "Custom Tech Pod",
                        url = techFeedUrl,
                        feedType = FeedType.PODCAST.wireValue,
                    ),
                    markDirty = false,
                )
                // Ep 102 is already Dismissed in Roche, even though backup has it in Queue
                dao.upsertItem(
                    sampleCleanEpisodeRow(
                        id = ep102Id,
                        feedId = techFeedId,
                        title = "Ep 102",
                        url = "https://tech.example.com/ep102",
                        audioUrl = "https://cdn.tech.example.com/ep102.mp3",
                        status = "archived",
                    ),
                    markDirty = false,
                )
                // Ep 104 is currently queued in Roche, while backup marks it Finished (read=1)
                dao.upsertItem(
                    sampleCleanEpisodeRow(
                        id = ep104Id,
                        feedId = techFeedId,
                        title = "Ep 104",
                        url = "https://tech.example.com/ep104",
                        audioUrl = "https://cdn.tech.example.com/ep104.mp3",
                        status = "unread",
                    ),
                    markDirty = false,
                )
                env.repository.audioQueue.enqueue(ep104Id, AudioQueuePlacement.END)
                assertEquals(listOf(ep104Id), env.repository.audioQueue.getQueueEntryIds())

                val preview = previewAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS)
                // Only ep105 + ep701 should be restored (ep102 dismissed, ep104 finished)
                assertEquals(2, preview.queueItemsRestored)

                val committed = commitAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS)
                assertEquals(2, committed.queueItemsRestored)
                val finalQueue = env.repository.audioQueue.getQueueEntryIds()
                assertFalse(ep102Id in finalQueue)
                assertFalse(ep104Id in finalQueue)
                assertNotNull(
                    dao.getTombstone(
                        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                        collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, ep104Id),
                    )
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `wal mode db in special-char path opens immutable without sidecar files and caps chapters`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val specialDir = File(tempDir, "backup #1 ?% dir").apply { mkdirs() }
                val walDbFile = File(specialDir, "wal_backup.db")
                val conn = BundledSQLiteDriver().open(walDbFile.absolutePath)
                try {
                    conn.execSQL("PRAGMA journal_mode = WAL")
                    conn.execSQL(
                        "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)"
                    )
                    conn.execSQL(
                        "CREATE TABLE FeedItems (" +
                            "id INTEGER PRIMARY KEY, feed INTEGER, title TEXT, pubDate INTEGER, " +
                            "read INTEGER, link TEXT, item_identifier TEXT)"
                    )
                    conn.execSQL(
                        "CREATE TABLE FeedMedia (" +
                            "id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, " +
                            "duration INTEGER, mime_type TEXT)"
                    )
                    conn.execSQL(
                        "CREATE TABLE SimpleChapters (" +
                            "id INTEGER PRIMARY KEY, feeditem INTEGER, title TEXT, start INTEGER)"
                    )
                    conn.execSQL(
                        "INSERT INTO Feeds VALUES (1, 'WAL Pod', 'https://wal.example.com/rss.xml')"
                    )
                    conn.execSQL(
                        "INSERT INTO FeedItems VALUES (" +
                            "1, 1, 'Many Chapters', 1750000000000, -1, " +
                            "'https://wal.example.com/ep1', 'wal-guid-1')"
                    )
                    conn.execSQL(
                        "INSERT INTO FeedMedia VALUES (" +
                            "1, 1, 'https://cdn.wal.example.com/ep1.mp3', 3600000, 'audio/mpeg')"
                    )
                    val totalChapters = MAX_ANTENNAPOD_CHAPTERS_PER_ITEM + 50
                    for (i in 1..totalChapters) {
                        conn.execSQL(
                            "INSERT INTO SimpleChapters VALUES ($i, 1, 'Ch $i', ${i * 1000L})"
                        )
                    }
                    conn.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
                } finally {
                    conn.close()
                }
                val shmFile = File(walDbFile.absolutePath + "-shm")
                val walFile = File(walDbFile.absolutePath + "-wal")
                assertTrue(!shmFile.exists() || shmFile.delete())
                assertTrue(!walFile.exists() || walFile.delete())

                val report = commitAntennaPodBackup(env.database, walDbFile, nowMs = FIXED_NOW_MS)
                assertEquals(1, report.feedsCreated)
                assertEquals(1, report.episodesCreated)
                assertEquals(MAX_ANTENNAPOD_CHAPTERS_PER_ITEM, report.chaptersImported)
                assertFalse(shmFile.exists())
                assertFalse(walFile.exists())

                val epId =
                    deterministicItemId(
                        "https://wal.example.com/rss.xml",
                        "https://wal.example.com/ep1",
                    )
                val storedChapters =
                    parseMetadataJsonChapters(env.database.dao().getEntryById(epId)!!.metadataJson)
                assertEquals(MAX_ANTENNAPOD_CHAPTERS_PER_ITEM, storedChapters.size)
            } finally {
                env.close()
            }
        }

    @Test
    fun `enclosure url fallback matches guid-less episode without duplicating and rejects bom opml`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                val feedUrl = "https://enclosure.example.com/feed.xml"
                val feedId = deterministicFeedId(feedUrl)
                val audioUrl = "https://cdn.enclosure.example.com/ep-42.mp3"
                dao.upsertFeed(
                    FeedRow(
                        id = feedId,
                        title = "Enc Pod",
                        url = feedUrl,
                        feedType = FeedType.PODCAST.wireValue,
                    ),
                    markDirty = false,
                )
                // Existing episode stored under webpage URL without feed_guid
                val existingId =
                    deterministicItemId(feedUrl, "https://enclosure.example.com/web-42")
                dao.upsertItem(
                    sampleCleanEpisodeRow(
                        id = existingId,
                        feedId = feedId,
                        title = "Episode 42",
                        url = "https://enclosure.example.com/web-42",
                        audioUrl = audioUrl,
                    ),
                    markDirty = false,
                )
                // Backup has NO item_identifier and different link, but same audioUrl enclosure
                val backupFile = File(tempDir, "enclosure-fallback.db")
                val conn = BundledSQLiteDriver().open(backupFile.absolutePath)
                try {
                    conn.execSQL(
                        "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)"
                    )
                    conn.execSQL(
                        "CREATE TABLE FeedItems (" +
                            "id INTEGER PRIMARY KEY, feed INTEGER, title TEXT, pubDate INTEGER, " +
                            "read INTEGER, link TEXT, item_identifier TEXT)"
                    )
                    conn.execSQL(
                        "CREATE TABLE FeedMedia (" +
                            "id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, " +
                            "duration INTEGER, position INTEGER, mime_type TEXT)"
                    )
                    conn.execSQL("INSERT INTO Feeds VALUES (1, 'Enc Pod', '$feedUrl')")
                    conn.execSQL(
                        "INSERT INTO FeedItems VALUES (" +
                            "1, 1, 'Episode 42', 1750000000000, 0, " +
                            "'https://enclosure.example.com/alt-link-42', NULL)"
                    )
                    conn.execSQL(
                        "INSERT INTO FeedMedia VALUES (1, 1, '$audioUrl', 600000, 300000, 'audio/mpeg')"
                    )
                } finally {
                    conn.close()
                }

                val report = commitAntennaPodBackup(env.database, backupFile, nowMs = FIXED_NOW_MS)
                assertEquals(0, report.episodesCreated)
                assertEquals(1, report.episodesUpdated)
                assertEquals(0.5, dao.getEntryStateById(existingId)!!.progress, 1e-4)

                // UTF-8 BOM + whitespace + XML/OPML rejected cleanly by 64-byte header probe
                val bomOpml =
                    File(tempDir, "bom.opml").apply {
                        val xmlText = "   \n" + """<?xml version="1.0"?><opml version="2.0"/>"""
                        writeBytes(
                            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                                xmlText.repeat(4).toByteArray(Charsets.UTF_8)
                        )
                    }
                val err =
                    assertThrows(InvalidAntennaPodBackupException::class.java) {
                        runBlocking { previewAntennaPodBackup(env.database, bomOpml) }
                    }
                assertTrue(err.message.orEmpty().contains("OPML", ignoreCase = true))
            } finally {
                env.close()
            }
        }

    @Test
    fun `preview is ignored and temp file deleted when confirm import is already active`() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val env = TestRocheEnv(tempDir)
            var vm: MainViewModel? = null
            try {
                val model =
                    MainViewModel(repository = env.repository, settingsRepository = env.settings)
                vm = model
                val activeFile = buildLegacyMinimalAntennaPodFixture(File(tempDir, "active.db"))
                val incomingFile = buildLegacyMinimalAntennaPodFixture(File(tempDir, "incoming.db"))
                model.updateTransient {
                    it.copy(
                        activeModal =
                            ActiveModalSheet.AntennaPodImport(
                                stagedFilePath = activeFile.absolutePath,
                                displayName = "active.db",
                                isImporting = true,
                            )
                    )
                }

                model.dispatch(MainAction.PreviewAntennaPodImport(incomingFile, "incoming.db"))
                testScheduler.advanceUntilIdle()

                val modal =
                    model.currentTransientState().activeModal as? ActiveModalSheet.AntennaPodImport
                assertNotNull(modal)
                assertEquals(activeFile.absolutePath, modal!!.stagedFilePath)
                assertTrue(modal.isImporting)
                assertFalse(incomingFile.exists())
                assertTrue(activeFile.exists())
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    private fun sampleCleanEpisodeRow(
        id: String,
        feedId: String,
        title: String,
        url: String,
        audioUrl: String,
        status: String = "unread",
        summary: String? = "Existing summary",
        contentHtml: String? = "<p>Existing html</p>",
        metadataJson: String = "{}",
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Pod",
            title = title,
            url = url,
            author = null,
            summary = summary,
            contentText = null,
            contentHtml = contentHtml,
            contentType = "audio",
            status = status,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2025-02-20T00:00:00.000Z",
            createdAt = "2025-02-20T00:00:00.000Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "15:00",
            audioUrl = audioUrl,
            metadataJson = metadataJson,
        )

    private companion object {
        private const val FIXED_NOW_MS = 1_750_200_000_000L
    }
}
