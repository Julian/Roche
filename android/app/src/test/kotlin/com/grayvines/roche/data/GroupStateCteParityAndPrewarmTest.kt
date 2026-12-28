package com.grayvines.roche.data

import androidx.room3.Room
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.GROUP_INBOX_GLOBAL_BATCH_CTES
import com.grayvines.roche.data.local.IS_ARCHIVED_CTE_EXPR
import com.grayvines.roche.data.local.IS_FINISHED_CTE_EXPR
import com.grayvines.roche.data.local.IS_FINISHED_EXPR
import com.grayvines.roche.data.local.IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR
import com.grayvines.roche.data.local.IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR
import com.grayvines.roche.data.local.IS_SHADOWED_IN_GLOBAL_INBOX_CTE_EXPR
import com.grayvines.roche.data.local.IS_SHADOWED_IN_GLOBAL_INBOX_EXPR
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.STATUS_EXPR
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.upsertFeed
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GroupStateCteParityAndPrewarmTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `3-hop sim x rebroadcast x sim propagates dismissed and consumed and severs on deleted or merged hops`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedThreeHopGraph(dao)

                // Dismiss ONLY e2_vid -> propagates across sim -> reb -> sim to all 4 entries.
                setCteTestState(dao, "e2_vid", inboxState = "dismissed")
                assertEquals(1, dao.countVisibleUnreadInboxItems())
                assertEquals(listOf("e_solo"), dao.getVisibleUnreadInboxIds(limit = 20))
                assertEquals(
                    listOf("e2_pod", "e1_pod"),
                    dao.getVisibleRecentInboxIds(statusMode = "archived", limit = 20),
                )
                assertEquals(1, dao.getTagUnreadCounts().first { it.id == "tag-tech" }.unreadCount)

                // Dead intermediate node (inboxState = 'deleted') severs propagation across e2_pod.
                setCteTestState(dao, "e2_pod", inboxState = "deleted")
                assertEquals(listOf("e_solo", "e1_pod"), dao.getVisibleUnreadInboxIds(limit = 20))

                // Merged intermediate node (mergedIntoId != null) also severs propagation.
                setCteTestState(dao, "e2_pod", inboxState = "unread")
                val origE2Pod = dao.getEntryById("e2_pod")!!
                dao.upsertEntry(origE2Pod.copy(mergedIntoId = "e_solo"))
                assertEquals(listOf("e_solo", "e1_pod"), dao.getVisibleUnreadInboxIds(limit = 20))

                // Restore e2_pod and verify consumed propagation + VISIBLE_FINISHED_INBOX_IDS_SQL.
                dao.upsertEntry(origE2Pod)
                setCteTestState(dao, "e2_vid", inboxState = "unread")
                addCteTestLog(dao, "cl-e2-vid", "e2_vid", "consumed", "2026-12-12T10:00:00Z")
                assertEquals(listOf("e_solo"), dao.getVisibleUnreadInboxIds(limit = 20))
                assertEquals(listOf("e2_pod", "e1_pod"), dao.getVisibleFinishedInboxIds(limit = 20))
                val statsConsumed = dao.getFeedStats().associateBy { it.id }
                assertEquals(2, statsConsumed[CTE_TEST_FEED_POD]?.consumedCount)
                assertEquals(2, statsConsumed[CTE_TEST_FEED_YT]?.consumedCount)
            } finally {
                env.close()
            }
        }

    @Test
    fun `has_updates flag blocks forward propagation from older original while preserving backward propagation`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedThreeHopGraph(dao)
                linkCteTestReb(dao, "e1_pod", "e2_pod", hasUpdates = true)

                setCteTestState(dao, "e1_vid", inboxState = "dismissed")
                assertEquals(listOf("e_solo", "e2_pod"), dao.getVisibleUnreadInboxIds(limit = 20))
                val statsUpdated = dao.getFeedStats().associateBy { it.id }
                assertEquals(2, statsUpdated[CTE_TEST_FEED_POD]?.unreadCount)
                assertEquals(1, statsUpdated[CTE_TEST_FEED_YT]?.unreadCount)

                setCteTestState(dao, "e1_vid", inboxState = "unread")
                setCteTestState(dao, "e2_vid", inboxState = "dismissed")
                assertEquals(listOf("e_solo"), dao.getVisibleUnreadInboxIds(limit = 20))
            } finally {
                env.close()
            }
        }

    @Test
    fun `hidden podcast primary shadows visible YouTube sibling and starred shadowing uses _sim_sh_starred`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(
                        id = CTE_TEST_FEED_POD,
                        title = "Hidden Pod",
                        url = "https://pod.example/rss",
                        feedType = "podcast",
                        showInInbox = false,
                    )
                )
                dao.upsertFeed(
                    FeedRow(
                        id = CTE_TEST_FEED_YT,
                        title = "Visible YT",
                        url = "https://yt.example/rss",
                        feedType = "youtube",
                        showInInbox = true,
                    )
                )
                seedCteTestEntry(
                    dao,
                    "h-pod",
                    CTE_TEST_FEED_POD,
                    "podcast_episode",
                    "2026-12-05T00:00:00Z",
                )
                seedCteTestEntry(dao, "v-yt", CTE_TEST_FEED_YT, "video", "2026-12-05T00:00:00Z")
                linkCteTestSim(dao, "h-pod", "v-yt")

                assertEquals(emptyList<String>(), dao.getVisibleUnreadInboxIds(limit = 20))
                assertEquals(0, dao.countVisibleUnreadInboxItems())

                addCteTestToCollection(dao, STARRED_COLLECTION_ID, "h-pod", "2026-12-05T01:00:00Z")
                addCteTestToCollection(dao, STARRED_COLLECTION_ID, "v-yt", "2026-12-05T01:00:00Z")
                assertEquals(listOf("v-yt"), dao.getVisibleStarredInboxIds(limit = 20))

                dao.upsertFeed(
                    FeedRow(
                        id = CTE_TEST_FEED_POD,
                        title = "Visible Pod",
                        url = "https://pod.example/rss",
                        feedType = "podcast",
                        showInInbox = true,
                    )
                )
                assertEquals(listOf("h-pod"), dao.getVisibleStarredInboxIds(limit = 20))
                val starSummary =
                    dao.getVisibleStarredBatchDismissSummary(
                        cutoff7dIso = "2026-12-20T00:00:00Z",
                        cutoff30dIso = "2026-11-01T00:00:00Z",
                    )
                assertEquals(1, starSummary.dismissibleCount)
                assertEquals(listOf("h-pod"), dao.getBatchDismissibleStarredInboxIds(limit = 20))
            } finally {
                env.close()
            }
        }

    @Test
    fun `batch dismiss protection CTE matches progress, started, UP_NEXT, simulcast, rebroadcast, and cutoffIso`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedBatchProtectionFixture(dao)

                val summary =
                    dao.getVisibleUnreadBatchDismissSummary(
                        formatMode = "all",
                        cutoff7dIso = "2026-12-01T00:00:00Z",
                        cutoff30dIso = "2026-11-15T00:00:00Z",
                    )
                val dismissibleIds =
                    dao.getBatchDismissibleUnreadInboxIds(formatMode = "all", limit = 50)
                val olderIds =
                    dao.getBatchDismissibleUnreadInboxIds(
                        formatMode = "all",
                        cutoffIso = "2026-11-05T00:00:00Z",
                        limit = 50,
                    )

                assertEquals(listOf("e-reb-unprot", "e-abandoned", "e-plain"), dismissibleIds)
                assertEquals(listOf("e-abandoned", "e-plain"), olderIds)
                assertEquals(3, summary.dismissibleCount)
                assertEquals(4, summary.protectedCount)
                assertEquals(4, summary.protectedOlderThan7DaysCount)
            } finally {
                env.close()
            }
        }

    @Test
    fun `CTE predicates match legacy correlated SQL expressions row-for-row on a rich graph`() =
        runTest {
            val dbFile = File(tempDir, "cte_legacy_parity.db")
            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                val dao = db.dao()
                seedBatchProtectionFixture(dao)
                seedThreeHopGraph(dao)
                setCteTestState(dao, "e2_vid", inboxState = "dismissed")
                addCteTestLog(dao, "cl-par-1", "e1_vid", "consumed", "2026-12-12T00:00:00Z")
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            ConfiguredBundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                val sql =
                    "${GROUP_INBOX_GLOBAL_BATCH_CTES}SELECT e.id, " +
                        "CASE WHEN $IS_ARCHIVED_CTE_EXPR THEN 'archived' ELSE 'unread' END, " +
                        "$STATUS_EXPR, " +
                        "CASE WHEN $IS_FINISHED_CTE_EXPR THEN 1 ELSE 0 END, " +
                        "CASE WHEN $IS_FINISHED_EXPR THEN 1 ELSE 0 END, " +
                        "CASE WHEN $IS_SHADOWED_IN_GLOBAL_INBOX_CTE_EXPR THEN 1 ELSE 0 END, " +
                        "CASE WHEN $IS_SHADOWED_IN_GLOBAL_INBOX_EXPR THEN 1 ELSE 0 END, " +
                        "CASE WHEN $IS_PROTECTED_FROM_BATCH_DISMISS_CTE_EXPR THEN 1 ELSE 0 END, " +
                        "CASE WHEN $IS_PROTECTED_FROM_BATCH_DISMISS_ES_EXPR THEN 1 ELSE 0 END " +
                        "FROM entries e LEFT JOIN entry_state es ON es.entryId = e.id " +
                        "WHERE e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted' " +
                        "ORDER BY e.id ASC"
                var checkedRows = 0
                conn.prepare(sql).use { stmt ->
                    while (stmt.step()) {
                        checkedRows++
                        val id = stmt.getText(0)
                        assertEquals(stmt.getText(2), stmt.getText(1), "archived mismatch for $id")
                        assertEquals(stmt.getInt(4), stmt.getInt(3), "finished mismatch for $id")
                        assertEquals(stmt.getInt(6), stmt.getInt(5), "shadow mismatch for $id")
                        assertEquals(stmt.getInt(8), stmt.getInt(7), "protected mismatch for $id")
                    }
                }
                assertTrue(checkedRows >= 18)
            }
        }

    private suspend fun seedThreeHopGraph(dao: RocheDao) {
        seedCteTestTwoFeeds(dao)
        dao.upsertTag(TagRow(id = "tag-tech", name = "Tech"))
        seedCteTestEntry(
            dao,
            "e1_pod",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-12-01T10:00:00Z",
        )
        seedCteTestEntry(dao, "e1_vid", CTE_TEST_FEED_YT, "video", "2026-12-01T10:00:00Z")
        seedCteTestEntry(
            dao,
            "e2_pod",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-12-10T10:00:00Z",
        )
        seedCteTestEntry(dao, "e2_vid", CTE_TEST_FEED_YT, "video", "2026-12-10T10:00:00Z")
        seedCteTestEntry(
            dao,
            "e_solo",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-12-11T10:00:00Z",
        )
        for (id in listOf("e1_pod", "e1_vid", "e2_pod", "e2_vid", "e_solo")) {
            dao.insertItemTag(ItemTagRow(id, "tag-tech"))
        }
        linkCteTestSim(dao, "e1_pod", "e1_vid")
        linkCteTestSim(dao, "e2_pod", "e2_vid")
        linkCteTestReb(dao, "e1_pod", "e2_pod", hasUpdates = false)
    }

    private suspend fun seedBatchProtectionFixture(dao: RocheDao) {
        seedCteTestTwoFeeds(dao)
        seedCteTestEntry(
            dao,
            "e-plain",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-11-01T00:00:00Z",
        )
        seedCteTestEntry(
            dao,
            "e-prog",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-11-02T00:00:00Z",
        )
        setCteTestState(dao, "e-prog", inboxState = "unread", progress = 0.35)
        seedCteTestEntry(
            dao,
            "e-started",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-11-03T00:00:00Z",
        )
        addCteTestLog(dao, "cl-start-active", "e-started", "started", "2026-11-03T12:00:00Z")
        seedCteTestEntry(
            dao,
            "e-abandoned",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-11-04T00:00:00Z",
        )
        addCteTestLog(dao, "cl-start-ab", "e-abandoned", "started", "2026-11-04T12:00:00Z")
        addCteTestLog(dao, "cl-term-ab", "e-abandoned", "abandoned", "2026-11-04T13:00:00Z")
        seedCteTestEntry(
            dao,
            "e-orig-prog-dis",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-11-05T00:00:00Z",
        )
        setCteTestState(dao, "e-orig-prog-dis", inboxState = "dismissed", progress = 0.5)
        seedCteTestEntry(
            dao,
            "e-reb-unprot",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-11-06T00:00:00Z",
        )
        linkCteTestReb(dao, "e-orig-prog-dis", "e-reb-unprot", hasUpdates = true)
        seedCteTestEntry(
            dao,
            "e-orig-upnext-dis",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-11-07T00:00:00Z",
        )
        setCteTestState(dao, "e-orig-upnext-dis", inboxState = "dismissed", progress = 0.0)
        addCteTestToCollection(
            dao,
            UP_NEXT_COLLECTION_ID,
            "e-orig-upnext-dis",
            "2026-11-07T01:00:00Z",
        )
        seedCteTestEntry(
            dao,
            "e-reb-prot-upnext",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-11-08T00:00:00Z",
        )
        linkCteTestReb(dao, "e-orig-upnext-dis", "e-reb-prot-upnext", hasUpdates = true)
        seedCteTestEntry(
            dao,
            "e-sim-pod",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-11-09T00:00:00Z",
        )
        seedCteTestEntry(dao, "e-sim-vid", CTE_TEST_FEED_YT, "video", "2026-11-09T00:00:00Z")
        setCteTestState(dao, "e-sim-vid", inboxState = "unread", progress = 0.4)
        linkCteTestSim(dao, "e-sim-pod", "e-sim-vid")
    }
}
