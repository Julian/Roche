package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.local.COUNT_VISIBLE_UNREAD_INBOX_SQL
import com.grayvines.roche.data.local.CTE_DEAD_E
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.DIARY_LOG_ROW_SELECT
import com.grayvines.roche.data.local.EXISTS_OTHER_LIVE_ENTRY_WITH_URL_MATCH_KEY_SQL
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FEED_SCOPED_ALL_FORMAT_INBOX_IDS_SQL
import com.grayvines.roche.data.local.FEED_SCOPED_FORMATTED_CORR_INBOX_IDS_SQL
import com.grayvines.roche.data.local.FEED_STATS_SQL
import com.grayvines.roche.data.local.IN_PROGRESS_READER_ENTRY_IDS_SQL
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.LIVE_INBOX_IDS_CTE
import com.grayvines.roche.data.local.RECENT_LIVE_INBOX_ENTRY_IDS_SQL
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TAG_SCOPED_ALL_FORMAT_INBOX_IDS_SQL
import com.grayvines.roche.data.local.TAG_SCOPED_FORMATTED_CORR_INBOX_IDS_SQL
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.VISIBLE_ARCHIVED_ALL_FORMAT_INBOX_IDS_SQL
import com.grayvines.roche.data.local.VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL
import com.grayvines.roche.data.local.VISIBLE_UNREAD_FORMATTED_CORR_INBOX_IDS_SQL
import com.grayvines.roche.data.local.WorkspaceTermMatchSpec
import com.grayvines.roche.data.local.buildDiaryWorkspaceSearchRawQuery
import com.grayvines.roche.data.local.buildScopedDiaryFtsClauseForRawToken
import com.grayvines.roche.data.local.buildSqlContainsPattern
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.upsertTag
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class InboxExtendedPerfParityTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `correlated fast paths match CTE references across format, feed, tag, archived, in-progress, and recent-live`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedExtendedPerfFixture(dao)

                for (format in listOf("articles", "papers", "videos", "podcasts", "audio")) {
                    assertEquals(
                        dao.getVisibleUnreadFormattedInboxIds(format, 50),
                        dao.getVisibleUnreadFormattedCorrelatedInboxIds(format, 50),
                        "unread format=$format parity mismatch",
                    )
                    for (status in listOf("all", "unread", "archived", "finished", "starred")) {
                        assertEquals(
                            dao.getFeedScopedFormattedInboxIds(
                                CTE_TEST_FEED_POD,
                                status,
                                format,
                                50,
                            ),
                            dao.getFeedScopedFormattedCorrelatedInboxIds(
                                CTE_TEST_FEED_POD,
                                status,
                                format,
                                50,
                            ),
                            "feed-scoped status=$status format=$format parity mismatch",
                        )
                        assertEquals(
                            dao.getTagScopedFormattedInboxIds("PerfTag", status, format, 50),
                            dao.getTagScopedFormattedCorrelatedInboxIds(
                                "PerfTag",
                                status,
                                format,
                                50,
                            ),
                            "tag-scoped status=$status format=$format parity mismatch",
                        )
                    }
                }

                // Archived all-format fast path matches CTE reference (including unread
                // propagated-dismissed rows).
                assertEquals(
                    dao.getVisibleRecentFormattedInboxIds("archived", "all", 50),
                    dao.getVisibleArchivedAllFormatInboxIds(50),
                )

                // Feed-scoped preserves cross-feed simulcast visibility (not globally shadowed).
                val ytUnread = dao.getFeedScopedAllFormatInboxIds(CTE_TEST_FEED_YT, "unread", 50)
                assertTrue("sim-vid" in ytUnread, "feed scope must not apply cross-feed shadowing")
                assertFalse("sim-vid" in dao.getVisibleUnreadAllFormatInboxIds(50))

                // In-progress includes stateless rebroadcast inheritance & excludes dismissed/dead.
                assertEquals(
                    listOf("ip-stateless-reb", "ip-orig"),
                    dao.getInProgressReaderEntryIds(20),
                )

                // Recent live IDs & countItems include unread, dismissed, none+ec, stateless want,
                // stateless ec, while excluding merged & deleted.
                val recent = dao.getRecentLiveInboxEntryIds(100)
                assertTrue("stateless-ec" in recent)
                assertTrue("stateless-want" in recent)
                assertTrue("none-ec" in recent)
                assertFalse("dead-merged" in recent)
                assertFalse("dead-deleted" in recent)
                assertEquals(recent.size, dao.countItems())
            } finally {
                env.close()
            }
        }

    @Test
    fun `existsOtherLiveEntryWithUrl and diary search handle urlMatchKey, shared-URL podcasts, and merged entries`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedExtendedPerfFixture(dao)

                // Regular URL with populated urlMatchKey finds sibling, ignores self & merged.
                assertTrue(
                    dao.existsOtherLiveEntryWithUrl(
                        excludeId = "other-id",
                        rawUrl = "https://example.com/art-1",
                        canonUrl = "https://example.com/art-1",
                    )
                )
                assertFalse(
                    dao.existsOtherLiveEntryWithUrl(
                        excludeId = "art-1",
                        rawUrl = "https://example.com/art-1",
                        canonUrl = "https://example.com/art-1",
                    )
                )
                assertFalse(
                    dao.existsOtherLiveEntryWithUrl(
                        excludeId = "other-id",
                        rawUrl = "https://example.com/dead-merged",
                        canonUrl = "https://example.com/dead-merged",
                    )
                )

                // Shared-URL podcast episode with NULL urlMatchKey still detected cleanly.
                assertTrue(
                    dao.existsOtherLiveEntryWithUrl(
                        excludeId = "other-pod",
                        rawUrl = "https://pod.example/shared-show",
                        canonUrl = "https://pod.example/shared-show",
                    )
                )

                // Diary search finds active logged notes and excludes merged entries.
                val likeRows = dao.searchDiaryLogsByLike(buildSqlContainsPattern("sqlite"), 20)
                assertEquals(listOf("diary-active"), likeRows.map { it.entryId })

                val rawQuery =
                    buildDiaryWorkspaceSearchRawQuery(
                        terms =
                            listOf(
                                WorkspaceTermMatchSpec(
                                    ftsClause = null,
                                    diaryFtsClause = buildScopedDiaryFtsClauseForRawToken("sqlite"),
                                    likePattern = buildSqlContainsPattern("sqlite"),
                                )
                            ),
                        limit = 20,
                    )
                val ftsRows = dao.searchDiaryLogsRaw(rawQuery)
                assertEquals(listOf("diary-active"), ftsRows.map { it.entryId })
            } finally {
                env.close()
            }
        }

    @Test
    fun `EXPLAIN QUERY PLAN verifies all P0 and P1 SQL optimizations both before and after ANALYZE`() =
        runTest {
            val dbFile = File(tempDir, "extended_perf_plans.db")
            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                seedExtendedPerfFixture(db.dao())
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            ConfiguredBundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                assertAllExtendedPlans(conn, phase = "without ANALYZE")
                conn.prepare("ANALYZE").use { it.step() }
                assertAllExtendedPlans(conn, phase = "after ANALYZE")
            }
        }

    private fun assertAllExtendedPlans(conn: SQLiteConnection, phase: String) {
        assertCteAndIndexPlans(conn, phase)
        assertCorrelatedWindowPlans(conn, phase)
        assertDiaryAndLookupPlans(conn, phase)
    }

    private fun assertCteAndIndexPlans(conn: SQLiteConnection, phase: String) {
        val deadEPlan = explainPlan(conn, "WITH $CTE_DEAD_E SELECT id FROM _dead_e")
        assertTrue(
            deadEPlan.any { "index_entries_mergedIntoId" in it },
            "[$phase] CTE_DEAD_E must seek index_entries_mergedIntoId: $deadEPlan",
        )
        assertFalse(
            deadEPlan.any { "SCAN entries" in it },
            "[$phase] CTE_DEAD_E must never full-scan entries: $deadEPlan",
        )

        val countPlan = explainPlan(conn, COUNT_VISIBLE_UNREAD_INBOX_SQL)
        assertTrue(
            countPlan.any { "MATERIALIZE _sim_live" in it } &&
                countPlan.any { "MATERIALIZE _reb_raw" in it } &&
                countPlan.any { "MATERIALIZE _excl" in it },
            "[$phase] Expected materialized _sim_live, _reb_raw, _excl: $countPlan",
        )

        val batchPlan =
            explainPlan(
                conn,
                VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL.replace(
                        ":cutoff7dIso",
                        "'2026-12-08T00:00:00Z'",
                    )
                    .replace(":cutoff30dIso", "'2026-11-15T00:00:00Z'"),
            )
        assertTrue(
            batchPlan.any { "MATERIALIZE _excl" in it } &&
                batchPlan.any { "index_entry_state_inboxState_sortTs_entryId" in it },
            "[$phase] Batch summary must use _excl + covering sortTs index: $batchPlan",
        )
        assertFalse(
            batchPlan.any { "entry_content" in it },
            "[$phase] All-format batch summary must not touch entry_content: $batchPlan",
        )

        val feedStatsPlan = explainPlan(conn, FEED_STATS_SQL)
        assertFalse(
            feedStatsPlan.any {
                "USE TEMP B-TREE FOR GROUP BY" in it ||
                    "SCAN entries" in it ||
                    "SCAN entry_state" in it
            },
            "[$phase] FEED_STATS_SQL must stream cleanly: $feedStatsPlan",
        )
    }

    private fun assertCorrelatedWindowPlans(conn: SQLiteConnection, phase: String) {
        val articlesPlan =
            explainPlan(
                conn,
                VISIBLE_UNREAD_FORMATTED_CORR_INBOX_IDS_SQL.replace(":formatMode", "'articles'")
                    .replace(":limit", "151"),
            )
        assertTrue(
            articlesPlan.any { "index_entry_state_inboxState_sortTs_entryId" in it },
            "[$phase] window_unread_articles must use sortTs index: $articlesPlan",
        )
        assertFalse(
            articlesPlan.any {
                "MATERIALIZE" in it ||
                    "index_entries_mergedIntoId" in it ||
                    "USE TEMP B-TREE FOR ORDER BY" in it
            },
            "[$phase] window_unread_articles must stay correlated: $articlesPlan",
        )

        val tagPlan =
            explainPlan(
                conn,
                TAG_SCOPED_ALL_FORMAT_INBOX_IDS_SQL.replace(":tagName", "'PerfTag'")
                    .replace(":statusMode", "'unread'")
                    .replace(":limit", "151"),
            )
        assertFalse(
            tagPlan.any { "MATERIALIZE" in it || "SCAN entries" in it },
            "[$phase] window_tag_scoped must stay correlated without CTEs: $tagPlan",
        )

        val tagFmtPlan =
            explainPlan(
                conn,
                TAG_SCOPED_FORMATTED_CORR_INBOX_IDS_SQL.replace(":tagName", "'PerfTag'")
                    .replace(":statusMode", "'unread'")
                    .replace(":formatMode", "'articles'")
                    .replace(":limit", "151"),
            )
        assertFalse(
            tagFmtPlan.any { "MATERIALIZE" in it || "SCAN entries" in it },
            "[$phase] formatted window_tag_scoped must stay correlated: $tagFmtPlan",
        )

        val feedPlan =
            explainPlan(
                conn,
                FEED_SCOPED_ALL_FORMAT_INBOX_IDS_SQL.replace(":feedId", "'$CTE_TEST_FEED_POD'")
                    .replace(":statusMode", "'unread'")
                    .replace(":limit", "151"),
            )
        assertFalse(
            feedPlan.any { "MATERIALIZE" in it || "SCAN entries" in it },
            "[$phase] window_feed_scoped must stay correlated without CTEs: $feedPlan",
        )

        val feedFmtPlan =
            explainPlan(
                conn,
                FEED_SCOPED_FORMATTED_CORR_INBOX_IDS_SQL.replace(":feedId", "'$CTE_TEST_FEED_POD'")
                    .replace(":statusMode", "'unread'")
                    .replace(":formatMode", "'articles'")
                    .replace(":limit", "151"),
            )
        assertFalse(
            feedFmtPlan.any { "MATERIALIZE" in it || "SCAN entries" in it },
            "[$phase] formatted window_feed_scoped must stay correlated: $feedFmtPlan",
        )

        val archivedPlan =
            explainPlan(
                conn,
                VISIBLE_ARCHIVED_ALL_FORMAT_INBOX_IDS_SQL.replace(":limit", "151"),
            )
        assertTrue(
            archivedPlan.any { "index_entry_state_inboxState_sortTs_entryId" in it },
            "[$phase] window_archived_all must stream dismissed via sortTs index: $archivedPlan",
        )
        assertFalse(
            archivedPlan.any {
                "MATERIALIZE _prop_c" in it ||
                    "MATERIALIZE _sim_sh_global" in it ||
                    "MATERIALIZE _reb_sh" in it
            },
            "[$phase] window_archived_all must build only minimal _prop_d CTEs: $archivedPlan",
        )

        val inProgressPlan =
            explainPlan(conn, IN_PROGRESS_READER_ENTRY_IDS_SQL.replace(":limit", "20"))
        assertTrue(
            inProgressPlan.any { "index_entry_state_progress_entryId" in it },
            "[$phase] IN_PROGRESS must drive from progress index: $inProgressPlan",
        )
        assertFalse(
            inProgressPlan.any {
                "MATERIALIZE _dead_e" in it ||
                    "MATERIALIZE _sim_live" in it ||
                    "MATERIALIZE _reb_raw" in it
            },
            "[$phase] IN_PROGRESS must not materialize global graph CTEs: $inProgressPlan",
        )
    }

    private fun assertDiaryAndLookupPlans(conn: SQLiteConnection, phase: String) {
        val diaryNotesPlan =
            explainPlan(
                conn,
                "SELECT cl.rowid FROM consumption_log cl " +
                    "CROSS JOIN entries e ON e.id = cl.entryId " +
                    "WHERE cl.notes IS NOT NULL AND cl.notes LIKE '%sqlite%' ESCAPE '\\' " +
                    "AND COALESCE(e.mergedIntoId, '') = '' " +
                    "AND e.kind NOT IN ('artist', 'podcast', 'publication', 'channel')",
            )
        assertFalse(
            diaryNotesPlan.any { "MULTI-INDEX OR" in it || "SCAN entries" in it },
            "[$phase] DIARY_NOTES_BRANCH must avoid MULTI-INDEX OR: $diaryNotesPlan",
        )

        val diaryLikePlan =
            explainPlan(
                conn,
                "$DIARY_LOG_ROW_SELECT AND (e.title LIKE '%sqlite%' ESCAPE '\\' " +
                    "OR (cl.notes IS NOT NULL AND cl.notes LIKE '%sqlite%' ESCAPE '\\')) " +
                    "ORDER BY cl.ts DESC, cl.id DESC LIMIT 50",
            )
        assertFalse(
            diaryLikePlan.any { "MULTI-INDEX OR" in it || "SCAN entries" in it },
            "[$phase] searchDiaryLogsByLike must avoid MULTI-INDEX OR: $diaryLikePlan",
        )

        val urlMatchPlan =
            explainPlan(
                conn,
                EXISTS_OTHER_LIVE_ENTRY_WITH_URL_MATCH_KEY_SQL.replace(":urlMatchKey", "'k'")
                    .replace(":excludeId", "'x'")
                    .replace(":rawUrl", "'https://example.com/a'")
                    .replace(":canonUrl", "'https://example.com/a'"),
            )
        assertTrue(
            urlMatchPlan.any { "index_entries_urlMatchKey" in it },
            "[$phase] existsOtherLiveEntryWithUrl must seek urlMatchKey index: $urlMatchPlan",
        )
        assertFalse(
            urlMatchPlan.any { "index_entries_mergedIntoId" in it },
            "[$phase] existsOtherLiveEntryWithUrl must not seek mergedIntoId: $urlMatchPlan",
        )

        val liveCtePlan =
            explainPlan(conn, "${LIVE_INBOX_IDS_CTE}SELECT COUNT(*) FROM live_inbox_ids")
        assertFalse(
            liveCtePlan.any { "SCAN entries" in it },
            "[$phase] LIVE_INBOX_IDS_CTE must not full-scan entries: $liveCtePlan",
        )

        val recentPlan = explainPlan(conn, RECENT_LIVE_INBOX_ENTRY_IDS_SQL.replace(":limit", "100"))
        assertFalse(
            recentPlan.any { "SCAN entries" in it },
            "[$phase] RECENT_LIVE_INBOX_ENTRY_IDS_SQL must not scan entries: $recentPlan",
        )
    }

    private fun explainPlan(conn: SQLiteConnection, sql: String): List<String> =
        conn.prepare("EXPLAIN QUERY PLAN $sql").use { stmt ->
            buildList {
                while (stmt.step()) {
                    add(stmt.getText(3))
                }
            }
        }

    private suspend fun seedExtendedPerfFixture(dao: RocheDao) {
        seedCteTestTwoFeeds(dao)
        dao.upsertTag(TagRow(id = "tag-perf", name = "PerfTag"))
        dao.insertEntryIgnore(
            EntryEntity(
                id = WANT_TO_READ_COLLECTION_ID,
                kind = "collection",
                title = "Want",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                hlc = HLC,
            )
        )
        dao.upsertCollectionSpec(
            CollectionSpecEntity(collectionId = WANT_TO_READ_COLLECTION_ID, role = "want")
        )

        seedCteTestEntry(dao, "art-1", CTE_TEST_FEED_POD, "article", "2026-12-10T10:00:00Z")
        seedCteTestEntry(dao, "pap-1", CTE_TEST_FEED_POD, "paper", "2026-12-09T10:00:00Z")
        seedCteTestEntry(
            dao,
            "sim-pod",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-12-08T10:00:00Z",
        )
        seedCteTestEntry(dao, "sim-vid", CTE_TEST_FEED_YT, "video", "2026-12-08T10:00:00Z")
        linkCteTestSim(dao, "sim-pod", "sim-vid")
        addCteTestToCollection(dao, STARRED_COLLECTION_ID, "art-1", "2026-12-10T11:00:00Z")

        // Propagated dismissed unread + directly dismissed
        seedCteTestEntry(dao, "arch-direct", CTE_TEST_FEED_POD, "article", "2026-12-07T10:00:00Z")
        setCteTestState(dao, "arch-direct", inboxState = "dismissed")
        seedCteTestEntry(
            dao,
            "arch-prop-orig",
            CTE_TEST_FEED_POD,
            "article",
            "2026-12-06T10:00:00Z",
        )
        seedCteTestEntry(dao, "arch-prop-reb", CTE_TEST_FEED_POD, "article", "2026-12-07T12:00:00Z")
        setCteTestState(dao, "arch-prop-reb", inboxState = "dismissed")
        linkCteTestReb(dao, "arch-prop-orig", "arch-prop-reb", hasUpdates = false)

        // In-progress + stateless rebroadcast inheritance
        seedCteTestEntry(dao, "ip-orig", CTE_TEST_FEED_POD, "article", "2026-12-05T10:00:00Z")
        setCteTestState(dao, "ip-orig", "unread", 0.45, "2026-12-05T12:00:00Z")
        dao.upsertEntry(
            EntryEntity(
                id = "ip-stateless-reb",
                kind = "article",
                title = "Stateless IP Reb",
                url = "https://example.com/ip-stateless-reb",
                publishedAt = "2026-12-06T00:00:00Z",
                createdAt = "2026-12-06T00:00:00Z",
                updatedAt = "2026-12-06T00:00:00Z",
                hlc = HLC,
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(entryId = "ip-stateless-reb", contentType = "article")
        )
        linkCteTestReb(dao, "ip-orig", "ip-stateless-reb", hasUpdates = false)

        // Shared-URL podcast with NULL urlMatchKey
        dao.upsertEntryPreservingMatchKey(
            EntryEntity(
                id = "shared-pod-1",
                kind = "podcast_episode",
                title = "Shared URL Ep",
                url = "https://pod.example/shared-show",
                publishedAt = "2026-12-04T10:00:00Z",
                createdAt = "2026-12-04T10:00:00Z",
                updatedAt = "2026-12-04T10:00:00Z",
                urlMatchKey = null,
                hlc = HLC,
            )
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "shared-pod-1",
                inboxState = "unread",
                updatedAt = "2026-12-04T10:00:00Z",
                hlc = HLC,
            )
        )

        // Stateless ec, stateless want, inboxState='none' + ec, merged, deleted
        dao.upsertEntry(
            EntryEntity(
                id = "stateless-ec",
                kind = "article",
                title = "Stateless EC",
                url = "https://example.com/stateless-ec",
                publishedAt = "2026-12-03T10:00:00Z",
                createdAt = "2026-12-03T10:00:00Z",
                updatedAt = "2026-12-03T10:00:00Z",
                hlc = HLC,
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(entryId = "stateless-ec", contentType = "article")
        )

        dao.upsertEntry(
            EntryEntity(
                id = "stateless-want",
                kind = "article",
                title = "Stateless Want",
                url = "https://example.com/stateless-want",
                publishedAt = "2026-12-03T09:00:00Z",
                createdAt = "2026-12-03T09:00:00Z",
                updatedAt = "2026-12-03T09:00:00Z",
                hlc = HLC,
            )
        )
        addCteTestToCollection(
            dao,
            WANT_TO_READ_COLLECTION_ID,
            "stateless-want",
            "2026-12-03T09:00:00Z",
        )

        seedCteTestEntry(dao, "none-ec", CTE_TEST_FEED_POD, "article", "2026-12-03T08:00:00Z")
        setCteTestState(dao, "none-ec", inboxState = "none")

        seedCteTestEntry(dao, "dead-merged", CTE_TEST_FEED_POD, "article", "2026-12-02T10:00:00Z")
        dao.upsertEntry(dao.getEntryById("dead-merged")!!.copy(mergedIntoId = "art-1"))
        seedCteTestEntry(dao, "dead-deleted", CTE_TEST_FEED_POD, "article", "2026-12-02T09:00:00Z")
        setCteTestState(dao, "dead-deleted", inboxState = "deleted")

        // Diary logs (one active, one merged)
        seedCteTestEntry(dao, "diary-active", CTE_TEST_FEED_POD, "article", "2026-12-01T10:00:00Z")
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "cl-diary-active",
                entryId = "diary-active",
                ts = "2026-12-10T10:00:00Z",
                status = "consumed",
                notes = "Great SQLite planner walkthrough",
                createdAt = "2026-12-10T10:00:00Z",
                hlc = HLC,
            )
        )
        dao.upsertConsumptionLog(
            ConsumptionLogEntity(
                id = "cl-diary-merged",
                entryId = "dead-merged",
                ts = "2026-12-10T11:00:00Z",
                status = "consumed",
                notes = "Merged SQLite note",
                createdAt = "2026-12-10T11:00:00Z",
                hlc = HLC,
            )
        )

        for (id in listOf("art-1", "pap-1", "sim-pod", "sim-vid", "arch-direct", "diary-active")) {
            dao.insertItemTag(ItemTagRow(id, "tag-perf"))
        }
    }

    private companion object {
        private const val HLC = "001796000001000-0000-peer"
    }
}
