package com.grayvines.roche.data

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.ENTRY_KIND_ARTICLE
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.extractUserEditedFeedSettings
import com.grayvines.roche.data.catalog.appendConsumptionInDao
import com.grayvines.roche.data.catalog.deleteConsumedLogsInDao
import com.grayvines.roche.data.feeds.commitAntennaPodBackupWithOutcome
import com.grayvines.roche.data.feeds.previewAntennaPodBackup
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.updateFeedPodcastSettingsGraph
import com.grayvines.roche.data.local.updateFeedTitleGraph
import com.grayvines.roche.data.local.updateFeedTypeGraph
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AntennaPodIdempotencyAndSettingsProtectionTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `non-quarter customPlaybackSpeed re-import is 100 percent idempotent with zero mutations`() =
        runTest {
            val env = TestRocheEnv(tempDir, "non_quarter_speed.preferences_pb")
            try {
                val backup = buildNonQuarterSpeedBackup(File(tempDir, "speeds.db"))
                val first =
                    commitAntennaPodBackupWithOutcome(env.database, backup, nowMs = BASE_NOW_MS)
                assertTrue(first.mutated)
                assertEquals(3, first.report.feedsCreated)

                val dao = env.database.dao()
                assertEquals(
                    1.2f,
                    dao.getFeedSourceById(deterministicFeedId("https://s12.example.com/rss.xml"))!!
                        .customPlaybackSpeed,
                )
                assertEquals(
                    1.3f,
                    dao.getFeedSourceById(deterministicFeedId("https://s13.example.com/rss.xml"))!!
                        .customPlaybackSpeed,
                )
                assertEquals(
                    1.7f,
                    dao.getFeedSourceById(deterministicFeedId("https://s17.example.com/rss.xml"))!!
                        .customPlaybackSpeed,
                )

                val preview2 =
                    previewAntennaPodBackup(env.database, backup, nowMs = BASE_NOW_MS + 60_000L)
                assertEquals(0, preview2.feedsUpdated)
                val second =
                    commitAntennaPodBackupWithOutcome(
                        env.database,
                        backup,
                        nowMs = BASE_NOW_MS + 120_000L,
                    )
                assertFalse(second.mutated)
                assertEquals(0, second.report.feedsUpdated)
                assertEquals(3, second.report.feedsMatched)
            } finally {
                env.close()
            }
        }

    @Test
    fun `re-importing second backup preserves all Roche setting and activity edits while importing new activity`() =
        runTest {
            val env = TestRocheEnv(tempDir, "settings_protection.preferences_pb")
            try {
                val dao = env.database.dao()
                val backup1 =
                    buildTwoStageBackup(
                        File(tempDir, "stage1.db"),
                        includeV2 = false,
                        nowMs = BASE_NOW_MS,
                    )
                val first =
                    commitAntennaPodBackupWithOutcome(env.database, backup1, nowMs = BASE_NOW_MS)
                assertEquals(3, first.report.feedsCreated)
                assertEquals(7, first.report.episodesCreated)

                val feed1Url = "https://pod1.example.com/rss.xml"
                val feed2Url = "https://pod2.example.com/rss.xml"
                val feed3Url = "https://pod3.example.com/rss.xml"
                val feed1Id = deterministicFeedId(feed1Url)
                val feed2Id = deterministicFeedId(feed2Url)
                val feed3Id = deterministicFeedId(feed3Url)

                val ep101Id = deterministicItemId(feed1Url, "https://pod1.example.com/ep101")
                val ep101bId = deterministicItemId(feed1Url, "https://pod1.example.com/ep101b")
                val ep102Id = deterministicItemId(feed1Url, "https://pod1.example.com/ep102")
                val ep103Id = deterministicItemId(feed1Url, "https://pod1.example.com/ep103")
                val ep104Id = deterministicItemId(feed1Url, "https://pod1.example.com/ep104")
                val ep105Id = deterministicItemId(feed1Url, "https://pod1.example.com/ep105")

                // 1. Reset ALL 10 podcast settings on Feed 1 back to defaults + rename to URL
                assertTrue(dao.updateFeedPodcastSettingsGraph(feed1Id, PodcastFeedSettings()))
                dao.updateFeedTitleGraph(feed1Id, feed1Url)

                // 2. Switch Feed 2 from Podcast -> RSS
                dao.updateFeedTypeGraph(feed2Id, FeedType.RSS.wireValue)

                // 3. Pause Feed 3 (without auto_download)
                dao.updateFeedActiveGraph(feed3Id, isActive = false)
                dao.upsertFeedSource(
                    dao.getFeedSourceById(feed3Id)!!.copy(autoDownloadEpisodes = false)
                )

                // 4. Un-star Ep 103, remove Ep 103 from Up Next, reorder Up Next to [Ep 105, Ep
                // 104]
                env.repository.inbox.toggleStar(ep103Id, targetFavorite = false)
                env.repository.audioQueue.remove(ep103Id)
                env.repository.audioQueue.enqueue(ep105Id, AudioQueuePlacement.NEXT)
                assertEquals(listOf(ep105Id, ep104Id), env.repository.audioQueue.getQueueEntryIds())

                // 5. Unfinish auto-logged Ep 101 & Ep 101b, and manually finish+delete log on Ep
                // 102
                val unfinishIso = "2026-08-02T00:00:00.000Z"
                assertEquals(1, deleteConsumedLogsInDao(dao, ep101Id, unfinishIso))
                dao.upsertEntryState(
                    dao.getEntryStateById(ep101Id)!!.copy(
                        inboxState = "unread",
                        readAt = null,
                        progress = 0.0,
                    )
                )
                assertEquals(1, deleteConsumedLogsInDao(dao, ep101bId, unfinishIso))
                dao.upsertEntryState(
                    dao.getEntryStateById(ep101bId)!!.copy(
                        inboxState = "unread",
                        readAt = null,
                        progress = 0.0,
                    )
                )

                val manualLogId =
                    appendConsumptionInDao(
                        dao = dao,
                        entryId = ep102Id,
                        status = ConsumptionStatus.CONSUMED,
                        notes = null,
                        tsIso = "2026-08-01T12:00:00.000Z",
                        nowIso = "2026-08-01T12:00:00.000Z",
                        markDirty = true,
                    )
                assertTrue(env.repository.catalog.deleteConsumptionLog(manualLogId))

                // 6. Re-import Backup #2 (newer activity + old settings/stars/queue/finishes)
                val backup2NowMs = System.currentTimeMillis() + 60_000L
                val backup2 =
                    buildTwoStageBackup(
                        File(tempDir, "stage2.db"),
                        includeV2 = true,
                        nowMs = backup2NowMs,
                    )
                val preview2 = previewAntennaPodBackup(env.database, backup2, nowMs = backup2NowMs)
                val commit2 =
                    commitAntennaPodBackupWithOutcome(env.database, backup2, nowMs = backup2NowMs)
                assertEquals(preview2, commit2.report)
                assertEquals(1, commit2.report.feedsCreated)
                assertEquals(3, commit2.report.feedsMatched)
                assertEquals(0, commit2.report.feedsUpdated)

                // Verify ALL 10 settings & title on Feed 1 preserved at defaults
                val f1 = dao.getFeedSourceById(feed1Id)!!
                assertEquals(feed1Url, f1.feedTitle)
                assertFalse(f1.autoDownloadEpisodes)
                assertNull(f1.customPlaybackSpeed)
                assertEquals(0, f1.skipIntroSecs)
                assertEquals(0, f1.skipEndingSecs)
                assertNull(f1.skipSilence)
                assertNull(f1.volumeBoost)
                assertEquals(NewEpisodesAction.INBOX.wireValue, f1.newEpisodesAction)
                assertEquals("", f1.includeFilter)
                assertEquals("", f1.excludeFilter)
                assertNull(f1.minDurationSecs)

                // Verify Feed 2 stayed RSS and its new episode imported as Article
                assertEquals(FeedType.RSS.wireValue, dao.getFeedSourceById(feed2Id)!!.sourceType)
                val ep202Id = deterministicItemId(feed2Url, "https://pod2.example.com/ep2")
                assertEquals(ENTRY_KIND_ARTICLE, dao.getEntryById(ep202Id)!!.kind)

                // Verify paused Feed 3 kept autoDownloadEpisodes = false
                assertFalse(dao.getFeedSourceById(feed3Id)!!.autoDownloadEpisodes)

                // Verify Ep 101 & Ep 102 stayed unfinished, while newer re-finish Ep 101b IS
                // finished
                assertFalse(dao.hasConsumedLogForEntry(ep101Id))
                assertEquals("unread", dao.getEntryStateById(ep101Id)!!.inboxState)
                assertEquals(0.0, dao.getEntryStateById(ep101Id)!!.progress, 1e-6)
                assertFalse(dao.hasConsumedLogForEntry(ep102Id))
                assertTrue(dao.hasConsumedLogForEntry(ep101bId))
                assertEquals("dismissed", dao.getEntryStateById(ep101bId)!!.inboxState)

                // Verify Ep 103 stayed un-starred & unqueued; Ep 105 progressed; Ep 106 & 107
                // imported
                assertEquals(0, dao.hasCollectionMembership(STARRED_COLLECTION_ID, ep103Id))
                assertEquals(0.5, dao.getEntryStateById(ep105Id)!!.progress, 1e-6)
                val ep106Id = deterministicItemId(feed1Url, "https://pod1.example.com/ep106")
                val ep107Id = deterministicItemId(feed1Url, "https://pod1.example.com/ep107")
                assertEquals(1, dao.hasCollectionMembership(STARRED_COLLECTION_ID, ep106Id))
                assertTrue(dao.hasConsumedLogForEntry(ep107Id))
                assertEquals(
                    listOf(ep105Id, ep104Id, ep106Id),
                    env.repository.audioQueue.getQueueEntryIds(),
                )

                // 7. Re-importing Backup #2 again is 100% no-op
                val rerun2 =
                    commitAntennaPodBackupWithOutcome(
                        env.database,
                        backup2,
                        nowMs = backup2NowMs + 60_000L,
                    )
                assertFalse(rerun2.mutated)
                assertEquals(0, rerun2.report.feedsUpdated)
                assertEquals(0, rerun2.report.episodesCreated)
                assertEquals(0, rerun2.report.episodesUpdated)
                assertEquals(0, rerun2.report.finishedLogged)
                assertEquals(0, rerun2.report.favoritesAdded)
                assertEquals(0, rerun2.report.queueItemsRestored)
            } finally {
                env.close()
            }
        }

    @Test
    fun `shared-URL GUID-less episodes, duplicate queued-and-finished rows, and malformed chapters stay idempotent`() =
        runTest {
            val env = TestRocheEnv(tempDir, "shared_url_edges.preferences_pb")
            try {
                val backup = buildEdgeCaseBackup(File(tempDir, "edges.db"))
                val preview1 = previewAntennaPodBackup(env.database, backup, nowMs = BASE_NOW_MS)
                val run1 =
                    commitAntennaPodBackupWithOutcome(env.database, backup, nowMs = BASE_NOW_MS)
                assertEquals(preview1, run1.report)
                assertEquals(6, run1.report.episodesCreated)
                assertEquals(0, run1.report.chaptersImported)
                assertEquals(0, run1.report.queueItemsRestored)
                assertTrue(
                    env.database.dao().getCollectionMemberships(UP_NEXT_COLLECTION_ID).isEmpty()
                )

                val run2 =
                    commitAntennaPodBackupWithOutcome(
                        env.database,
                        backup,
                        nowMs = BASE_NOW_MS + 60_000L,
                    )
                assertFalse(run2.mutated)
                assertEquals(0, run2.report.episodesCreated)
                assertEquals(0, run2.report.episodesUpdated)
                assertEquals(0, run2.report.chaptersImported)
                assertEquals(0, run2.report.queueItemsRestored)
            } finally {
                env.close()
            }
        }

    @Test
    fun `peer sync preserves grow-only user_edited_feed_settings and keeps local dirty when local extends incoming`() =
        runTest {
            val env = TestRocheEnv(tempDir, "sync_user_edited_settings.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://sync-pod.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                val backup = buildSingleFeedBackup(File(tempDir, "single.db"), feedUrl)
                commitAntennaPodBackupWithOutcome(env.database, backup, nowMs = BASE_NOW_MS)

                // Local device edits skip_intro_secs (records ["skip_intro_secs"])
                assertTrue(
                    dao.updateFeedPodcastSettingsGraph(
                        feedId,
                        PodcastFeedSettings(
                            customPlaybackSpeed = 1.5f,
                            skipIntroSecs = 0,
                            skipEndingSecs = 45,
                        ),
                    )
                )
                assertEquals(
                    listOf("skip_intro_secs"),
                    extractUserEditedFeedSettings(dao.getEntryById(feedId)!!.metadataJson),
                )

                // Incoming peer has higher HLC and edited custom_playback_speed only
                val newerHlc = "2099-01-01T00:00:00.000Z:0001:peer-b"
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "peer-b",
                            syncSeq = 1,
                            serverHlc = newerHlc,
                            syncTimestamp = "2099-01-01T00:00:00Z",
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = feedId,
                                        kind = "podcast",
                                        title = "Sync Pod",
                                        metadata =
                                            JsonObject(
                                                mapOf(
                                                    "user_edited_feed_settings" to
                                                        JsonArray(
                                                            listOf(
                                                                JsonPrimitive(
                                                                    "custom_playback_speed"
                                                                )
                                                            )
                                                        )
                                                )
                                            ),
                                        hlc = newerHlc,
                                        feedSource =
                                            SyncFeedSourceDto(
                                                feedUrl = feedUrl,
                                                sourceType = "podcast",
                                                feedTitle = "Sync Pod",
                                                isActive = true,
                                                customPlaybackSpeed = null,
                                                skipIntroSecs = 0,
                                                skipEndingSecs = 45,
                                                hlc = newerHlc,
                                            ),
                                    )
                                ),
                        ),
                )

                val mergedEntry = dao.getEntryById(feedId)!!
                assertEquals(
                    listOf("custom_playback_speed", "skip_intro_secs"),
                    extractUserEditedFeedSettings(mergedEntry.metadataJson),
                )
                assertTrue(
                    mergedEntry.isLocalDirty,
                    "local extension skip_intro_secs must stay dirty so it syncs back to peer",
                )

                // Converged echo with the full union clears dirty cleanly
                val convergedHlc = "2099-01-01T00:01:00.000Z:0001:peer-b"
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "peer-b",
                            syncSeq = 2,
                            serverHlc = convergedHlc,
                            syncTimestamp = "2099-01-01T00:01:00Z",
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = feedId,
                                        kind = "podcast",
                                        title = "Sync Pod",
                                        metadata =
                                            JsonObject(
                                                mapOf(
                                                    "user_edited_feed_settings" to
                                                        JsonArray(
                                                            listOf(
                                                                JsonPrimitive(
                                                                    "custom_playback_speed"
                                                                ),
                                                                JsonPrimitive("skip_intro_secs"),
                                                            )
                                                        )
                                                )
                                            ),
                                        hlc = convergedHlc,
                                        feedSource =
                                            SyncFeedSourceDto(
                                                feedUrl = feedUrl,
                                                sourceType = "podcast",
                                                feedTitle = "Sync Pod",
                                                isActive = true,
                                                customPlaybackSpeed = null,
                                                skipIntroSecs = 0,
                                                skipEndingSecs = 45,
                                                hlc = convergedHlc,
                                            ),
                                    )
                                ),
                        ),
                )
                assertFalse(dao.getEntryById(feedId)!!.isLocalDirty)

                // Re-importing backup must NOT clobber either custom_playback_speed or
                // skip_intro_secs
                val rerun =
                    commitAntennaPodBackupWithOutcome(
                        env.database,
                        backup,
                        nowMs = BASE_NOW_MS + 60_000L,
                    )
                assertFalse(rerun.mutated)
                val sourceAfter = dao.getFeedSourceById(feedId)!!
                assertNull(sourceAfter.customPlaybackSpeed)
                assertEquals(0, sourceAfter.skipIntroSecs)
            } finally {
                env.close()
            }
        }

    private fun buildNonQuarterSpeedBackup(file: File): File {
        val conn = BundledSQLiteDriver().open(file.absolutePath)
        try {
            conn.execSQL(
                "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, " +
                    "feed_playback_speed REAL, keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0)"
            )
            conn.execSQL(
                "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, feed INTEGER, title TEXT)"
            )
            conn.execSQL(
                "INSERT INTO Feeds VALUES " +
                    "(1, 'S12', 'https://s12.example.com/rss.xml', 1.2, 1, 0), " +
                    "(2, 'S13', 'https://s13.example.com/rss.xml', 1.3, 1, 0), " +
                    "(3, 'S17', 'https://s17.example.com/rss.xml', 1.7, 1, 0)"
            )
        } finally {
            conn.close()
        }
        return file
    }

    private fun buildSingleFeedBackup(file: File, feedUrl: String): File {
        val conn = BundledSQLiteDriver().open(file.absolutePath)
        try {
            conn.execSQL(
                "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, " +
                    "feed_playback_speed REAL, feed_skip_intro INTEGER, feed_skip_ending INTEGER, " +
                    "keep_updated INTEGER DEFAULT 1, state INTEGER DEFAULT 0)"
            )
            conn.execSQL(
                "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, feed INTEGER, title TEXT)"
            )
            conn.execSQL("INSERT INTO Feeds VALUES (1, 'Sync Pod', '$feedUrl', 1.5, 30, 45, 1, 0)")
        } finally {
            conn.close()
        }
        return file
    }

    private fun buildTwoStageBackup(file: File, includeV2: Boolean, nowMs: Long): File {
        val conn = BundledSQLiteDriver().open(file.absolutePath)
        try {
            conn.execSQL(
                "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, custom_title TEXT, " +
                    "download_url TEXT, link TEXT, description TEXT, language TEXT, author TEXT, " +
                    "image_url TEXT, auto_download INTEGER, include_filter TEXT, " +
                    "exclude_filter TEXT, minimal_duration_filter INTEGER, keep_updated INTEGER, " +
                    "feed_playback_speed REAL, feed_volume_adaption INTEGER, " +
                    "feed_skip_intro INTEGER, feed_skip_ending INTEGER, " +
                    "new_episodes_action INTEGER, feed_skip_silence INTEGER, state INTEGER)"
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
                "CREATE TABLE Favorites (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)"
            )
            conn.execSQL(
                "CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)"
            )

            conn.execSQL(
                "INSERT INTO Feeds VALUES " +
                    "(1, 'Pod One', 'Pod One Custom', 'https://pod1.example.com/rss.xml', " +
                    "'https://pod1.example.com', 'Show 1', 'en', 'Host 1', NULL, " +
                    "1, 'deep', 'trailer', 600, 1, 1.35, 3, 30, 45, 3, 2, 0), " +
                    "(2, 'Pod Two', NULL, 'https://pod2.example.com/rss.xml', " +
                    "'https://pod2.example.com', 'Show 2', 'en', 'Host 2', NULL, " +
                    "0, '', '', -1, 1, -1.0, 0, 0, 0, 0, NULL, 0), " +
                    "(3, 'Pod Three', NULL, 'https://pod3.example.com/rss.xml', " +
                    "'https://pod3.example.com', 'Show 3', 'en', 'Host 3', NULL, " +
                    "1, '', '', -1, 1, -1.0, 0, 0, 0, 0, NULL, 0)"
            )
            val oldFinMs = 1_700_000_100_000L
            val ep101bFinMs = if (includeV2) nowMs + 3_600_000L else oldFinMs
            val ep102Read = if (includeV2) 1 else -1
            val ep102Pos = if (includeV2) 600_000 else 0
            val ep102Fin = if (includeV2) oldFinMs else 0
            val ep105Pos = if (includeV2) 300_000 else 0
            val ep105Last = if (includeV2) nowMs + 1_000_000L else 0

            conn.execSQL(
                "INSERT INTO FeedItems VALUES " +
                    "(101, 'Ep 101 Auto Fin', 1700000000000, 1, 'https://pod1.example.com/ep101', '<p>101</p>', 1001, 1, 'g-101'), " +
                    "(111, 'Ep 101b ReFin', 1700000005000, 1, 'https://pod1.example.com/ep101b', '<p>101b</p>', 1011, 1, 'g-101b'), " +
                    "(102, 'Ep 102 Manual Fin', 1700000010000, $ep102Read, 'https://pod1.example.com/ep102', '<p>102</p>', 1002, 1, 'g-102'), " +
                    "(103, 'Ep 103 Star Queue', 1700000020000, -1, 'https://pod1.example.com/ep103', '<p>103</p>', 1003, 1, 'g-103'), " +
                    "(104, 'Ep 104 Queued', 1700000030000, -1, 'https://pod1.example.com/ep104', '<p>104</p>', 1004, 1, 'g-104'), " +
                    "(105, 'Ep 105 Forward', 1700000040000, -1, 'https://pod1.example.com/ep105', '<p>105</p>', 1005, 1, 'g-105'), " +
                    "(201, 'Pod2 Ep1', 1700000050000, -1, 'https://pod2.example.com/ep1', '<p>p2</p>', 2001, 2, 'g-201')"
            )
            conn.execSQL(
                "INSERT INTO FeedMedia VALUES " +
                    "(1001, 101, 'https://cdn.pod1.example.com/ep101.mp3', 600000, 600000, 5000000, 'audio/mpeg', $oldFinMs, $oldFinMs, 590000), " +
                    "(1011, 111, 'https://cdn.pod1.example.com/ep101b.mp3', 600000, 600000, 5000000, 'audio/mpeg', $ep101bFinMs, $ep101bFinMs, 600000), " +
                    "(1002, 102, 'https://cdn.pod1.example.com/ep102.mp3', 600000, $ep102Pos, 5000000, 'audio/mpeg', $ep102Fin, $ep102Fin, $ep102Pos), " +
                    "(1003, 103, 'https://cdn.pod1.example.com/ep103.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0), " +
                    "(1004, 104, 'https://cdn.pod1.example.com/ep104.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0), " +
                    "(1005, 105, 'https://cdn.pod1.example.com/ep105.mp3', 600000, $ep105Pos, 5000000, 'audio/mpeg', 0, $ep105Last, $ep105Pos), " +
                    "(2001, 201, 'https://cdn.pod2.example.com/ep1.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0)"
            )
            conn.execSQL("INSERT INTO Favorites VALUES (1, 103, 1)")
            conn.execSQL("INSERT INTO Queue VALUES (1, 103, 1), (2, 104, 1)")

            if (includeV2) {
                val ep107Fin = nowMs + 2_000_000L
                conn.execSQL(
                    "INSERT INTO Feeds VALUES " +
                        "(4, 'New Show', NULL, 'https://pod4.example.com/rss.xml', " +
                        "'https://pod4.example.com', 'Show 4', 'en', 'Host 4', NULL, " +
                        "0, '', '', -1, 1, 1.25, 0, 15, 0, 0, NULL, 0)"
                )
                conn.execSQL(
                    "INSERT INTO FeedItems VALUES " +
                        "(106, 'Ep 106 New Star Queue', 1700000060000, -1, 'https://pod1.example.com/ep106', '<p>106</p>', 1006, 1, 'g-106'), " +
                        "(107, 'Ep 107 New Fin', 1700000070000, 1, 'https://pod1.example.com/ep107', '<p>107</p>', 1007, 1, 'g-107'), " +
                        "(202, 'Pod2 Ep2 After Rss', 1700000080000, -1, 'https://pod2.example.com/ep2', '<p>p2-2</p>', 2002, 2, 'g-202'), " +
                        "(401, 'New Show Ep1', 1700000090000, -1, 'https://pod4.example.com/ep1', '<p>401</p>', 4001, 4, 'g-401')"
                )
                conn.execSQL(
                    "INSERT INTO FeedMedia VALUES " +
                        "(1006, 106, 'https://cdn.pod1.example.com/ep106.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0), " +
                        "(1007, 107, 'https://cdn.pod1.example.com/ep107.mp3', 600000, 600000, 5000000, 'audio/mpeg', $ep107Fin, $ep107Fin, 600000), " +
                        "(2002, 202, 'https://cdn.pod2.example.com/ep2.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0), " +
                        "(4001, 401, 'https://cdn.pod4.example.com/ep1.mp3', 600000, 0, 5000000, 'audio/mpeg', 0, 0, 0)"
                )
                conn.execSQL("INSERT INTO Favorites VALUES (2, 106, 1)")
                conn.execSQL("INSERT INTO Queue VALUES (3, 106, 1)")
            }
        } finally {
            conn.close()
        }
        return file
    }

    private fun buildEdgeCaseBackup(file: File): File {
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
                "CREATE TABLE SimpleChapters (id INTEGER PRIMARY KEY, feeditem INTEGER, " +
                    "title TEXT, start INTEGER, link TEXT, image_url TEXT)"
            )
            conn.execSQL(
                "CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)"
            )

            conn.execSQL(
                "INSERT INTO Feeds VALUES (1, 'Edge Pod', 'https://edge.example.com/rss.xml', " +
                    "'https://edge.example.com/', 1, 0)"
            )
            conn.execSQL(
                "INSERT INTO FeedItems VALUES " +
                    "(1, 'Text Ep One', 1700000000000, -1, 'https://edge.example.com/', '<p>1</p>', NULL, 1, NULL), " +
                    "(2, 'Text Ep Two', 1700000010000, -1, 'https://edge.example.com/', '<p>2</p>', NULL, 1, NULL), " +
                    "(3, 'Shared Media One', 1700000020000, -1, NULL, '<p>m1</p>', 301, 1, NULL), " +
                    "(4, 'Shared Media Two', 1700000030000, -1, NULL, '<p>m2</p>', 302, 1, NULL), " +
                    "(6, 'Dup Ep', 1700000050000, -1, 'https://edge.example.com/dup', '<p>d</p>', 306, 1, 'dup-guid'), " +
                    "(7, 'Dup Ep', 1700000050000, 1, 'https://edge.example.com/dup', '<p>d</p>', 307, 1, 'dup-guid'), " +
                    "(8, 'Bad Chapters Ep', 1700000070000, -1, 'https://edge.example.com/ch', '<p>ch</p>', 308, 1, 'ch-guid')"
            )
            conn.execSQL(
                "INSERT INTO FeedMedia VALUES " +
                    "(301, 3, 'https://cdn.edge.example.com/shared.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0), " +
                    "(302, 4, 'https://cdn.edge.example.com/shared.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0), " +
                    "(306, 6, 'https://cdn.edge.example.com/dup.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0), " +
                    "(307, 7, 'https://cdn.edge.example.com/dup.mp3', 600000, 600000, 1000, 'audio/mpeg', 1700000060000, 1700000060000, 600000), " +
                    "(308, 8, 'https://cdn.edge.example.com/ch.mp3', 600000, 0, 1000, 'audio/mpeg', 0, 0, 0)"
            )
            conn.execSQL("INSERT INTO Queue VALUES (1, 6, 1)")
            conn.execSQL(
                "INSERT INTO SimpleChapters VALUES " +
                    "(1, 8, '   ', 1000, NULL, NULL), " +
                    "(2, 8, 'Negative Start', -500, NULL, NULL)"
            )
        } finally {
            conn.close()
        }
        return file
    }

    private companion object {
        private const val BASE_NOW_MS = 1_750_200_000_000L
    }
}
