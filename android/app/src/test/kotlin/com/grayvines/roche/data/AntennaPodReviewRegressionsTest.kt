package com.grayvines.roche.data

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.ENTRY_KIND_PODCAST_EPISODE
import com.grayvines.roche.core.ENTRY_KIND_VIDEO
import com.grayvines.roche.core.FeedSettingKeys
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.deterministicAutoLogId
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.extractUserEditedFeedSettings
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.core.stampEntryEditedHlc
import com.grayvines.roche.data.feeds.ParsedFeedBatch
import com.grayvines.roche.data.feeds.ParsedFeedCandidateItem
import com.grayvines.roche.data.feeds.commitAntennaPodBackupWithOutcome
import com.grayvines.roche.data.feeds.previewAntennaPodBackup
import com.grayvines.roche.data.feeds.upsertPolledFeedBatch
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.updateFeedFullContentGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.FeedType
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AntennaPodReviewRegressionsTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `abandoned diary edit, rewind, user-edited contentType, fetchFullContent RSS, and guidless single-to-shared stay idempotent`() =
        runTest {
            val env = TestRocheEnv(tempDir, "review_regressions.preferences_pb")
            try {
                val dao = env.database.dao()
                val v1 =
                    buildVersionedBackup(File(tempDir, "v1.db"), v2 = false, nowMs = BASE_NOW_MS)
                val first = commitAntennaPodBackupWithOutcome(env.database, v1, nowMs = BASE_NOW_MS)
                assertEquals(1, first.report.feedsCreated)
                assertEquals(4, first.report.episodesCreated)

                val feedUrl = "https://rev.example.com/rss.xml"
                val ep1Id = deterministicItemId(feedUrl, "https://rev.example.com/ep1")
                val ep2Id = deterministicItemId(feedUrl, "https://rev.example.com/ep2")
                val ep3Id = deterministicItemId(feedUrl, "https://rev.example.com/ep3")

                // 1. Edit Ep 1's auto-consumed log from CONSUMED -> ABANDONED (must NOT tombstone
                // live row)
                val autoLogId = deterministicAutoLogId(ep1Id)
                assertTrue(
                    env.repository.catalog.updateConsumptionLog(
                        logId = autoLogId,
                        status = ConsumptionStatus.ABANDONED,
                    )
                )
                assertNull(dao.getTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, autoLogId))

                // 2. Mark Ep 2 user-edited with kind=video, contentType=video
                val ep2Entry = dao.getEntryById(ep2Id)!!
                dao.upsertEntry(
                    ep2Entry.copy(
                        kind = ENTRY_KIND_VIDEO,
                        metadataJson =
                            stampEntryEditedHlc(
                                ep2Entry.metadataJson,
                                "2026-08-02T00:00:00.000Z:0001:android",
                            ),
                    )
                )
                dao.upsertEntryContent(dao.getEntryContentById(ep2Id)!!.copy(contentType = "video"))

                // 3. Rewind Ep 3 from 0.5 -> 0.1 inside Roche with newer interactionUpdatedAt
                val ep3State = dao.getEntryStateById(ep3Id)!!
                dao.upsertEntryState(
                    ep3State.copy(
                        progress = 0.1,
                        interactionUpdatedAt = "2026-08-02T00:00:00.000Z",
                    )
                )

                // 4. Pre-seed an RSS feed where user explicitly toggled fetchFullContent = true
                val rssUrl = "https://rss-full.example.com/feed.xml"
                val rssId = deterministicFeedId(rssUrl)
                dao.upsertFeed(
                    FeedRow(
                        id = rssId,
                        title = "RSS Full",
                        url = rssUrl,
                        siteUrl = "https://rss-full.example.com/",
                        feedType = FeedType.RSS.wireValue,
                    ),
                    markDirty = false,
                )
                assertTrue(dao.updateFeedFullContentGraph(rssId, fetchFullContent = true))

                // Re-import V1 -> ZERO mutations, ZERO finishedLogged, ZERO episodesUpdated!
                val previewAgain =
                    previewAntennaPodBackup(env.database, v1, nowMs = BASE_NOW_MS + 60_000L)
                val commitAgain =
                    commitAntennaPodBackupWithOutcome(
                        env.database,
                        v1,
                        nowMs = BASE_NOW_MS + 60_000L,
                    )
                assertEquals(previewAgain, commitAgain.report)
                assertFalse(commitAgain.mutated)
                assertEquals(0, commitAgain.report.feedsUpdated)
                assertEquals(0, commitAgain.report.episodesCreated)
                assertEquals(0, commitAgain.report.episodesUpdated)
                assertEquals(0, commitAgain.report.finishedLogged)

                assertFalse(dao.hasConsumedLogForEntry(ep1Id))
                assertEquals(ENTRY_KIND_VIDEO, dao.getEntryById(ep2Id)!!.kind)
                assertEquals("video", dao.getEntryContentById(ep2Id)!!.contentType)
                assertEquals(0.1, dao.getEntryStateById(ep3Id)!!.progress, 1e-6)

                // Import V2 (adds shared-URL GUID-less Ep 5, advances Ep 3 to 0.7 with newer ts,
                // and includes rssUrl as a podcast feed which must NOT flip fetchFullContent RSS!)
                val v2NowMs = 1_800_000_000_000L
                val v2 = buildVersionedBackup(File(tempDir, "v2.db"), v2 = true, nowMs = v2NowMs)
                val run2 = commitAntennaPodBackupWithOutcome(env.database, v2, nowMs = v2NowMs)
                assertEquals(0, run2.report.feedsUpdated)
                assertEquals(1, run2.report.episodesCreated)
                assertEquals(1, run2.report.episodesUpdated)
                assertEquals(0, run2.report.finishedLogged)
                assertEquals(0.7, dao.getEntryStateById(ep3Id)!!.progress, 1e-6)
                assertEquals(FeedType.RSS.wireValue, dao.getFeedSourceById(rssId)!!.sourceType)
                assertTrue(dao.getFeedSourceById(rssId)!!.fetchFullContent)
            } finally {
                env.close()
            }
        }

    @Test
    fun `deleted preserved-history feed re-imports idempotently and full-content stamp returns true`() =
        runTest {
            val env = TestRocheEnv(tempDir, "gate_feed_regressions.preferences_pb")
            try {
                val dao = env.database.dao()
                val v1 =
                    buildVersionedBackup(
                        File(tempDir, "del_v1.db"),
                        v2 = false,
                        nowMs = BASE_NOW_MS,
                    )
                commitAntennaPodBackupWithOutcome(env.database, v1, nowMs = BASE_NOW_MS)
                val feedId = deterministicFeedId("https://rev.example.com/rss.xml")
                dao.deleteFeedPreservingHistory(feedId)

                val re1 =
                    commitAntennaPodBackupWithOutcome(
                        env.database,
                        v1,
                        nowMs = BASE_NOW_MS + 1_000L,
                    )
                assertEquals(1, re1.report.feedsCreated)
                val re2 =
                    commitAntennaPodBackupWithOutcome(
                        env.database,
                        v1,
                        nowMs = BASE_NOW_MS + 2_000L,
                    )
                assertFalse(re2.mutated)
                assertEquals(0, re2.report.feedsCreated)
                assertEquals(0, re2.report.feedsUpdated)
                assertEquals(0, re2.report.episodesUpdated)

                // Pre-existing RSS feed already having fetchFullContent=true but unstamped:
                // toggling true again must stamp feed_type and return true so sync triggers.
                val rssId = deterministicFeedId("https://already-full.example.com/rss.xml")
                dao.upsertFeed(
                    FeedRow(
                        id = rssId,
                        title = "Already Full RSS",
                        url = "https://already-full.example.com/rss.xml",
                        feedType = FeedType.RSS.wireValue,
                        fetchFullContent = true,
                    ),
                    markDirty = false,
                )
                assertTrue(dao.updateFeedFullContentGraph(rssId, fetchFullContent = true))
                assertTrue(
                    FeedSettingKeys.FEED_TYPE in
                        extractUserEditedFeedSettings(dao.getEntryById(rssId)!!.metadataJson)
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `abandoned auto-log accepts newer playback and user-edited entry keeps cleared releaseYear`() =
        runTest {
            val env = TestRocheEnv(tempDir, "gate_ep_regressions.preferences_pb")
            try {
                val dao = env.database.dao()
                val v1 =
                    buildVersionedBackup(File(tempDir, "ep_v1.db"), v2 = false, nowMs = BASE_NOW_MS)
                commitAntennaPodBackupWithOutcome(env.database, v1, nowMs = BASE_NOW_MS)
                val feedUrl = "https://rev.example.com/rss.xml"
                val ep1Id = deterministicItemId(feedUrl, "https://rev.example.com/ep1")
                val ep2Id = deterministicItemId(feedUrl, "https://rev.example.com/ep2")

                // Edit Ep 1 auto-consumed log to ABANDONED and rewind to 0.1, then import newer
                // partial progress -> must advance 0.1 -> 0.7 while staying un-finished.
                val autoLogId = deterministicAutoLogId(ep1Id)
                assertTrue(
                    env.repository.catalog.updateConsumptionLog(
                        logId = autoLogId,
                        status = ConsumptionStatus.ABANDONED,
                    )
                )
                val ep1State = dao.getEntryStateById(ep1Id)!!
                dao.upsertEntryState(ep1State.copy(progress = 0.1))
                // User clears releaseYear on Ep 2 and marks it user-edited; chapter backfill must
                // NOT resurrect releaseYear.
                val ep2Entry = dao.getEntryById(ep2Id)!!
                dao.upsertEntry(
                    ep2Entry.copy(
                        releaseYear = null,
                        metadataJson =
                            stampEntryEditedHlc(
                                ep2Entry.metadataJson,
                                "2026-08-02T00:00:00.000Z:0001:android",
                            ),
                    )
                )

                val newerMs = System.currentTimeMillis() + 600_000L
                val v2 = buildNewerProgressAndChapterBackup(File(tempDir, "ep_v2.db"), newerMs)
                val run2 = commitAntennaPodBackupWithOutcome(env.database, v2, nowMs = newerMs)
                assertEquals(0, run2.report.finishedLogged)
                assertFalse(dao.hasConsumedLogForEntry(ep1Id))
                assertEquals(0.7, dao.getEntryStateById(ep1Id)!!.progress, 1e-6)
                assertNull(dao.getEntryById(ep2Id)!!.releaseYear)
                assertEquals(1, run2.report.chaptersImported)
            } finally {
                env.close()
            }
        }

    @Test
    fun `live RSS poll upgrades guidless AntennaPod episode without duplicating`() = runTest {
        val env = TestRocheEnv(tempDir, "audit_poll.preferences_pb")
        try {
            val dao = env.database.dao()
            val v1 =
                buildVersionedBackup(File(tempDir, "poll_v1.db"), v2 = false, nowMs = BASE_NOW_MS)
            commitAntennaPodBackupWithOutcome(env.database, v1, nowMs = BASE_NOW_MS)
            val feedUrl = "https://rev.example.com/rss.xml"
            val feed = dao.getFeedById(deterministicFeedId(feedUrl))!!
            val ep4Id = deterministicItemId(feedUrl, "https://rev.example.com/episodes")

            val pollRes =
                upsertPolledFeedBatch(
                    dao = dao,
                    feed = feed,
                    candidates =
                        listOf(
                            ParsedFeedCandidateItem(
                                title = "Guidless Single",
                                url = "https://rev.example.com/episodes",
                                author = null,
                                publishedAt = null,
                                summary = "",
                                contentHtml = "<p>4</p>",
                                thumbnailUrl = null,
                                contentType = "audio",
                                audioUrl = "https://cdn.rev.example.com/ep4.mp3",
                                guid = "real-rss-guid-4",
                            )
                        ),
                    nowIso = "2026-08-03T00:00:00.000Z",
                    markDirty = true,
                    nodeId = "android-test",
                )
            assertEquals(0, pollRes.newCount)
            val ep4Guids =
                dao.getIdentifiersForEntry(ep4Id)
                    .filter { it.scheme == SCHEME_FEED_GUID }
                    .map { it.value }
            assertEquals(listOf("${feed.id}:real-rss-guid-4"), ep4Guids)
        } finally {
            env.close()
        }
    }

    @Test
    fun `explicit RSS subscription stamps feed_type and stays RSS on AntennaPod import`() =
        runTest {
            val env = TestRocheEnv(tempDir, "audit_rss_sub.preferences_pb")
            try {
                val dao = env.database.dao()
                val rssUrl = "https://rss-full.example.com/feed.xml"
                val sub =
                    subscribeFeedLocally(
                        database = env.database,
                        publicWebFetcher = PublicWebFetcher(transport = { HttpResponse(200, "") }),
                        settings = env.settings,
                        url = rssUrl,
                        titleOverride = "Explicit RSS",
                        prefetchedBatch =
                            ParsedFeedBatch(
                                title = "Explicit RSS",
                                description = null,
                                language = null,
                                siteUrl = "https://rss-full.example.com/",
                                items = emptyList(),
                            ),
                        explicitFeedType = FeedType.RSS,
                    )
                assertTrue(
                    FeedSettingKeys.FEED_TYPE in
                        extractUserEditedFeedSettings(dao.getEntryById(sub.feedId)!!.metadataJson)
                )
                val v2 =
                    buildVersionedBackup(File(tempDir, "rss_v2.db"), v2 = true, nowMs = BASE_NOW_MS)
                commitAntennaPodBackupWithOutcome(env.database, v2, nowMs = BASE_NOW_MS + 1_000L)
                assertEquals(FeedType.RSS.wireValue, dao.getFeedSourceById(sub.feedId)!!.sourceType)
            } finally {
                env.close()
            }
        }

    @Test
    fun `non-deterministic deleted feed reattaches idempotently and peer sync blocks ap-fallback`() =
        runTest {
            val env = TestRocheEnv(tempDir, "audit_nondet_sync.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://rev.example.com/rss.xml"
                val customId = "custom-migrated-feed-id"
                dao.upsertFeed(
                    FeedRow(customId, "Rev Pod", feedUrl, feedType = FeedType.PODCAST.wireValue),
                    markDirty = false,
                )
                dao.upsertEntryIdentifier(
                    EntryIdentifierEntity("feed_url", feedNaturalKey(feedUrl), customId)
                )
                val v1 =
                    buildVersionedBackup(File(tempDir, "nd_v1.db"), v2 = false, nowMs = BASE_NOW_MS)
                commitAntennaPodBackupWithOutcome(env.database, v1, nowMs = BASE_NOW_MS)
                dao.deleteFeedPreservingHistory(customId)

                val re1 =
                    commitAntennaPodBackupWithOutcome(
                        env.database,
                        v1,
                        nowMs = BASE_NOW_MS + 1_000L,
                    )
                assertEquals(1, re1.report.feedsCreated)
                // v1 has 4 episodes: 1 finished (preserved on delete) + 3 unplayed (evicted).
                assertEquals(3, re1.report.episodesCreated)
                assertTrue(dao.getFeedSourceById(customId) != null)
                assertFalse(
                    commitAntennaPodBackupWithOutcome(
                            env.database,
                            v1,
                            nowMs = BASE_NOW_MS + 2_000L,
                        )
                        .mutated
                )

                val ep1Id = deterministicItemId(feedUrl, "https://rev.example.com/ep1")
                assertTrue(dao.hasConsumedLogForEntry(ep1Id))
                val fallbackIdent =
                    EntryIdentifierDto(SCHEME_FEED_GUID, "$customId:ap-fallback:0011223344556677")
                val rec =
                    SyncEntryRecordDto(
                        id = ep1Id,
                        kind = ENTRY_KIND_PODCAST_EPISODE,
                        title = "Ep Abandoned Auto",
                        url = "https://rev.example.com/ep1",
                        hlc = "2026-08-05T00:00:00.000Z:0001:server",
                        identifiers = listOf(fallbackIdent),
                    )
                reconcilePeerSyncResponse(
                    dao = dao,
                    response = PeerSyncResponseDto(serverPeerId = "server", entries = listOf(rec)),
                    writeLock = env.database.writeLock,
                )
                val ep1Guids =
                    dao.getIdentifiersForEntry(ep1Id)
                        .filter { it.scheme == SCHEME_FEED_GUID }
                        .map { it.value }
                assertEquals(listOf("$customId:rg-1"), ep1Guids)
            } finally {
                env.close()
            }
        }

    private fun buildNewerProgressAndChapterBackup(file: File, newerMs: Long): File {
        val conn = BundledSQLiteDriver().open(file.absolutePath)
        try {
            conn.execSQL(
                "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, " +
                    "link TEXT, keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0)"
            )
            conn.execSQL(
                "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, " +
                    "read INTEGER, link TEXT, description TEXT, media INTEGER, feed INTEGER, " +
                    "item_identifier TEXT)"
            )
            conn.execSQL(
                "CREATE TABLE FeedMedia (id INTEGER PRIMARY KEY, feeditem INTEGER, " +
                    "download_url TEXT, duration INTEGER, position INTEGER, filesize INTEGER, " +
                    "mime_type TEXT, playback_completion_date INTEGER, last_played_time INTEGER, " +
                    "played_duration INTEGER)"
            )
            conn.execSQL(
                "CREATE TABLE SimpleChapters (id INTEGER PRIMARY KEY, title TEXT, " +
                    "start INTEGER, feeditem INTEGER, link TEXT, image TEXT)"
            )
            conn.execSQL(
                "INSERT INTO Feeds VALUES (1, 'Rev Pod', 'https://rev.example.com/rss.xml', " +
                    "'https://rev.example.com/', 1, 0)"
            )
            conn.execSQL(
                "INSERT INTO FeedItems VALUES " +
                    "(1, 'Ep Abandoned Auto', 1700000000000, 0, 'https://rev.example.com/ep1', '<p>1</p>', 101, 1, 'rg-1'), " +
                    "(2, 'Ep User Edited', 1700000010000, -1, 'https://rev.example.com/ep2', '<p>2</p>', 102, 1, 'rg-2')"
            )
            conn.execSQL(
                "INSERT INTO FeedMedia VALUES " +
                    "(101, 1, 'https://cdn.rev.example.com/ep1.mp3', 600000, 420000, 1000, 'audio/mpeg', 0, $newerMs, 420000), " +
                    "(102, 2, 'https://cdn.rev.example.com/ep2.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0)"
            )
            conn.execSQL("INSERT INTO SimpleChapters VALUES (1, 'Intro', 0, 2, NULL, NULL)")
        } finally {
            conn.close()
        }
        return file
    }

    private fun buildVersionedBackup(file: File, v2: Boolean, nowMs: Long): File {
        val conn = BundledSQLiteDriver().open(file.absolutePath)
        try {
            conn.execSQL(
                "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, " +
                    "link TEXT, keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0)"
            )
            conn.execSQL(
                "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, " +
                    "read INTEGER, link TEXT, description TEXT, media INTEGER, feed INTEGER, " +
                    "item_identifier TEXT)"
            )
            conn.execSQL(
                "CREATE TABLE FeedMedia (id INTEGER PRIMARY KEY, feeditem INTEGER, " +
                    "download_url TEXT, duration INTEGER, position INTEGER, filesize INTEGER, " +
                    "mime_type TEXT, playback_completion_date INTEGER, last_played_time INTEGER, " +
                    "played_duration INTEGER)"
            )
            conn.execSQL(
                "INSERT INTO Feeds VALUES (1, 'Rev Pod', 'https://rev.example.com/rss.xml', " +
                    "'https://rev.example.com/', 1, 0)"
            )
            val t1 = 1_700_000_100_000L
            val ep3Pos = if (v2) 420_000 else 300_000
            val ep3Last = if (v2) nowMs + 600_000L else t1
            conn.execSQL(
                "INSERT INTO FeedItems VALUES " +
                    "(1, 'Ep Abandoned Auto', 1700000000000, 1, 'https://rev.example.com/ep1', '<p>1</p>', 101, 1, 'rg-1'), " +
                    "(2, 'Ep User Edited', 1700000010000, -1, 'https://rev.example.com/ep2', '<p>2</p>', 102, 1, 'rg-2'), " +
                    "(3, 'Ep Rewind', 1700000020000, 0, 'https://rev.example.com/ep3', '<p>3</p>', 103, 1, 'rg-3'), " +
                    "(4, 'Guidless Single', 1700000030000, -1, 'https://rev.example.com/episodes', '<p>4</p>', NULL, 1, NULL)"
            )
            conn.execSQL(
                "INSERT INTO FeedMedia VALUES " +
                    "(101, 1, 'https://cdn.rev.example.com/ep1.mp3', 600000, 600000, 1000, 'audio/mpeg', $t1, $t1, 600000), " +
                    "(102, 2, 'https://cdn.rev.example.com/ep2.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0), " +
                    "(103, 3, 'https://cdn.rev.example.com/ep3.mp3', 600000, $ep3Pos, 1000, 'audio/mpeg', 0, $ep3Last, $ep3Pos)"
            )
            if (v2) {
                conn.execSQL(
                    "INSERT INTO Feeds VALUES (2, 'Rss Full', 'https://rss-full.example.com/feed.xml', " +
                        "'https://rss-full.example.com/', 1, 0)"
                )
                conn.execSQL(
                    "INSERT INTO FeedItems VALUES " +
                        "(5, 'Guidless Second', 1700000040000, -1, 'https://rev.example.com/episodes', '<p>5</p>', NULL, 1, NULL)"
                )
            }
        } finally {
            conn.close()
        }
        return file
    }

    private companion object {
        private const val BASE_NOW_MS = 1_750_200_000_000L
    }
}
