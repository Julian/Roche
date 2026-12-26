package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.STARRED_COLLECTION_ID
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
import com.grayvines.roche.data.feeds.ParsedFeedCandidateItem
import com.grayvines.roche.data.feeds.commitAntennaPodBackupWithOutcome
import com.grayvines.roche.data.feeds.previewAntennaPodBackup
import com.grayvines.roche.data.feeds.upsertPolledFeedBatch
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

                val report =
                    commitAntennaPodBackupWithOutcome(env.database, backup, nowMs = FIXED_NOW_MS)
                        .report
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

            val report =
                commitAntennaPodBackupWithOutcome(env.database, backup, nowMs = FIXED_NOW_MS).report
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

                val committed =
                    commitAntennaPodBackupWithOutcome(env.database, backup, nowMs = FIXED_NOW_MS)
                        .report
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

                val report =
                    commitAntennaPodBackupWithOutcome(env.database, walDbFile, nowMs = FIXED_NOW_MS)
                        .report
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

                val report =
                    commitAntennaPodBackupWithOutcome(
                            env.database,
                            backupFile,
                            nowMs = FIXED_NOW_MS,
                        )
                        .report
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

    @Test
    fun `shared homepage and cross-feed links preserve all episodes with exact dry-run parity`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val backup = buildSharedLinksFixture(File(tempDir, "shared-links.db"))
                val preview = previewAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS)
                assertEquals(2, preview.feedsCreated)
                assertEquals(6, preview.episodesCreated)
                assertEquals(0, preview.episodesUpdated)
                assertEquals(1, preview.finishedLogged)
                assertEquals(3, preview.favoritesAdded)
                assertEquals(3, preview.queueItemsRestored)

                val committed =
                    commitAntennaPodBackupWithOutcome(env.database, backup, nowMs = FIXED_NOW_MS)
                assertTrue(committed.mutated)
                assertEquals(preview.copy(dryRun = false), committed.report)

                val dao = env.database.dao()
                val feedAId = deterministicFeedId("https://network.example.com/show-a/feed.xml")
                val feedBId = deterministicFeedId("https://network.example.com/show-b/feed.xml")
                assertEquals(4, dao.getCollectionMemberships(feedAId).size)
                assertEquals(2, dao.getCollectionMemberships(feedBId).size)
                assertEquals(3, dao.getCollectionMemberships(STARRED_COLLECTION_ID).size)
                assertEquals(3, dao.getCollectionMemberships(UP_NEXT_COLLECTION_ID).size)

                // Re-import preview & commit must be 100% idempotent
                val rePreview =
                    previewAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS + 30_000L)
                assertEquals(0, rePreview.feedsCreated)
                assertEquals(2, rePreview.feedsMatched)
                assertEquals(0, rePreview.episodesCreated)
                assertEquals(0, rePreview.episodesUpdated)
                assertEquals(0, rePreview.favoritesAdded)
                assertEquals(0, rePreview.queueItemsRestored)
                assertEquals(0, rePreview.finishedLogged)

                val reCommit =
                    commitAntennaPodBackupWithOutcome(
                        env.database,
                        backup,
                        nowMs = FIXED_NOW_MS + 60_000L,
                    )
                assertFalse(reCommit.mutated)
                assertEquals(rePreview.copy(dryRun = false), reCommit.report)
            } finally {
                env.close()
            }
        }

    @Test
    fun `live podcast poller preserves text-only items sharing homepage link via guid conflict guard`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                val feedUrl = "https://shared-pod.example.com/feed.xml"
                val feedId = deterministicFeedId(feedUrl)
                val feed =
                    FeedRow(
                        id = feedId,
                        title = "Shared Pod",
                        url = feedUrl,
                        feedType = FeedType.PODCAST.wireValue,
                    )
                dao.upsertFeed(feed, markDirty = false)

                val sharedUrl = "https://shared-pod.example.com/"
                val candidates =
                    listOf(
                        ParsedFeedCandidateItem(
                            title = "Bonus Note 1",
                            url = sharedUrl,
                            author = null,
                            publishedAt = null,
                            summary = "First note",
                            contentHtml = null,
                            thumbnailUrl = null,
                            contentType = "article",
                            guid = "guid-text-1",
                        ),
                        ParsedFeedCandidateItem(
                            title = "Bonus Note 2",
                            url = sharedUrl,
                            author = null,
                            publishedAt = null,
                            summary = "Second note",
                            contentHtml = null,
                            thumbnailUrl = null,
                            contentType = "article",
                            guid = "guid-text-2",
                        ),
                    )
                val first =
                    upsertPolledFeedBatch(
                        dao = dao,
                        feed = feed,
                        candidates = candidates,
                        nowIso = "2026-08-01T00:00:00.000Z",
                        markDirty = true,
                        nodeId = "test-node",
                    )
                assertEquals(2, first.newCount)
                assertEquals(2, dao.getCollectionMemberships(feedId).size)
                val id1 =
                    dao.getEntryIdByIdentifier(
                        SCHEME_FEED_GUID,
                        feedGuidIdentifierValue(feedId, "guid-text-1")!!,
                    )
                val id2 =
                    dao.getEntryIdByIdentifier(
                        SCHEME_FEED_GUID,
                        feedGuidIdentifierValue(feedId, "guid-text-2")!!,
                    )
                assertNotNull(id1)
                assertNotNull(id2)
                assertFalse(id1 == id2)

                // Re-polling the exact same items matches via feed_guid without duplicating
                val second =
                    upsertPolledFeedBatch(
                        dao = dao,
                        feed = feed,
                        candidates = candidates,
                        nowIso = "2026-08-01T01:00:00.000Z",
                        markDirty = true,
                        nodeId = "test-node",
                    )
                assertEquals(0, second.newCount)
                assertEquals(2, dao.getCollectionMemberships(feedId).size)
            } finally {
                env.close()
            }
        }

    private fun buildSharedLinksFixture(file: File): File {
        val conn = BundledSQLiteDriver().open(file.absolutePath)
        try {
            conn.execSQL(
                "CREATE TABLE Feeds (" +
                    "id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, link TEXT)"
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
            conn.execSQL(
                "CREATE TABLE Favorites (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)"
            )
            conn.execSQL(
                "CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)"
            )
            val sharedHome = "https://network.example.com/"
            conn.execSQL(
                "INSERT INTO Feeds VALUES (1, 'Show A', 'https://network.example.com/show-a/feed.xml', '$sharedHome')"
            )
            conn.execSQL(
                "INSERT INTO Feeds VALUES (2, 'Show B', 'https://network.example.com/show-b/feed.xml', '$sharedHome')"
            )
            // Feed A: 2 audio episodes + 2 text-only episodes all sharing homepage link
            conn.execSQL(
                "INSERT INTO FeedItems VALUES (1, 1, 'A Audio 1', 1750000000000, -1, '$sharedHome', 'a-guid-1')"
            )
            conn.execSQL(
                "INSERT INTO FeedItems VALUES (2, 1, 'A Audio 2', 1750010000000, -1, '$sharedHome', 'a-guid-2')"
            )
            conn.execSQL(
                "INSERT INTO FeedItems VALUES (3, 1, 'A Text 3', 1750020000000, 1, '$sharedHome', 'a-text-3')"
            )
            conn.execSQL(
                "INSERT INTO FeedItems VALUES (4, 1, 'A Text 4', 1750030000000, -1, '$sharedHome', 'a-text-4')"
            )
            // Feed B: 1 audio + 1 text-only sharing same cross-feed network link
            conn.execSQL(
                "INSERT INTO FeedItems VALUES (5, 2, 'B Audio 5', 1750040000000, -1, '$sharedHome', 'b-guid-5')"
            )
            conn.execSQL(
                "INSERT INTO FeedItems VALUES (6, 2, 'B Text 6', 1750050000000, -1, '$sharedHome', 'b-text-6')"
            )
            conn.execSQL(
                "INSERT INTO FeedMedia VALUES (11, 1, 'https://cdn.network.example.com/a1.mp3', 600000, 0, 'audio/mpeg')"
            )
            conn.execSQL(
                "INSERT INTO FeedMedia VALUES (12, 2, 'https://cdn.network.example.com/a2.mp3', 600000, 0, 'audio/mpeg')"
            )
            conn.execSQL(
                "INSERT INTO FeedMedia VALUES (15, 5, 'https://cdn.network.example.com/b5.mp3', 600000, 0, 'audio/mpeg')"
            )
            conn.execSQL("INSERT INTO Favorites VALUES (1, 1, 1)")
            conn.execSQL("INSERT INTO Favorites VALUES (2, 2, 1)")
            conn.execSQL("INSERT INTO Favorites VALUES (3, 5, 2)")
            conn.execSQL("INSERT INTO Queue VALUES (1, 1, 1)")
            conn.execSQL("INSERT INTO Queue VALUES (2, 2, 1)")
            conn.execSQL("INSERT INTO Queue VALUES (3, 5, 2)")
        } finally {
            conn.close()
        }
        return file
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
