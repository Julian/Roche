package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.local.COUNT_OFFLINE_CACHED_ENTRIES_SQL
import com.grayvines.roche.data.local.COUNT_VISIBLE_UNREAD_INBOX_SQL
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FEED_ROW_SELECT
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.LEGACY_FEED_LINKS_FOR_ENTRIES_SQL
import com.grayvines.roche.data.local.LIVE_RAW_PREVIEW_BY_IDS_SQL
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TAG_UNREAD_COUNTS_SQL
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.VISIBLE_RECENT_ALL_STATUS_ALL_FORMAT_IDS_SQL
import com.grayvines.roche.data.local.VISIBLE_STARRED_ALL_FORMAT_INBOX_IDS_SQL
import com.grayvines.roche.data.local.VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL
import com.grayvines.roche.data.local.VISIBLE_UNREAD_ALL_FORMAT_INBOX_IDS_SQL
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class InboxQueryOptimizationParityTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `correlated fast-path queries match CTE reference on 3-hop sim x rebroadcast x sim and legacy feeds`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedRichParityGraph(dao)

                // Compare fast all-format path vs CTE formatted path across every Inbox query.
                assertEquals(
                    dao.getVisibleUnreadFormattedInboxIds("all", 50),
                    dao.getVisibleUnreadAllFormatInboxIds(50),
                )
                assertEquals(
                    dao.getVisibleRecentFormattedInboxIds("all", "all", 50),
                    dao.getVisibleRecentAllStatusAllFormatIds(50),
                )
                assertEquals(
                    dao.getVisibleRecentFormattedInboxIds("archived", "all", 50),
                    dao.getVisibleRecentAllFormatInboxIds("archived", 50),
                )
                assertEquals(
                    dao.getVisibleStarredFormattedInboxIds("all", 50),
                    dao.getVisibleStarredAllFormatInboxIds(50),
                )
                assertEquals(
                    dao.getVisibleFinishedFormattedInboxIds("all", 50),
                    dao.getVisibleFinishedAllFormatInboxIds(50),
                )
                assertEquals(
                    dao.getFeedScopedFormattedInboxIds(CTE_TEST_FEED_POD, "unread", "all", 50),
                    dao.getFeedScopedAllFormatInboxIds(CTE_TEST_FEED_POD, "unread", 50),
                )
                assertEquals(
                    dao.getTagScopedFormattedInboxIds("DeepTag", "unread", "all", 50),
                    dao.getTagScopedAllFormatInboxIds("DeepTag", "unread", 50),
                )

                // Batch dismiss summaries match identically between no-entry_content and formatted.
                assertBatchDismissParity(dao)

                // Tag unread counts match tag-scoped unread IDs exactly.
                val tagCounts = dao.getTagUnreadCounts().associate { it.id to it.unreadCount }
                assertEquals(
                    dao.getTagScopedInboxIds("DeepTag", "unread", "all", 50).size,
                    tagCounts["tag-deep"] ?: 0,
                )

                // Count visible unread matches exact visible unread IDs.
                assertEquals(
                    dao.getVisibleUnreadInboxIds("all", 50).size,
                    dao.countVisibleUnreadInboxItems(),
                )

                // Legacy feed links match both role='feed' without feed_sources and spec-less
                // publication entries while excluding subscribed feeds and system collections.
                val legacy =
                    dao.getLegacyFeedLinksForEntries(
                        listOf("e-legacy-role", "e-legacy-pub", "e-solo")
                    )
                assertEquals(
                    setOf("e-legacy-role" to "legacy-role-feed", "e-legacy-pub" to "legacy-pub"),
                    legacy.map { it.entryId to it.collectionId }.toSet(),
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `dead hops, read-non-want archival, and has_updates reverse propagation match across CTE and correlated paths`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                seedEdgePropagationGraph(dao)

                // Soft-deleted & merged intermediates/consumed leaves sever propagation identically
                // across unread, formatted unread, feed-scoped, tag-scoped, archived, and
                // in-progress.
                assertEquals(
                    dao.getVisibleUnreadFormattedInboxIds("all", 50),
                    dao.getVisibleUnreadAllFormatInboxIds(50),
                )
                assertEquals(
                    dao.getVisibleUnreadFormattedInboxIds("articles", 50),
                    dao.getVisibleUnreadFormattedCorrelatedInboxIds("articles", 50),
                )
                assertEquals(
                    dao.getVisibleRecentFormattedInboxIds("archived", "all", 50),
                    dao.getVisibleArchivedAllFormatInboxIds(50),
                )
                for (status in listOf("all", "unread", "archived", "finished", "starred")) {
                    assertEquals(
                        dao.getFeedScopedFormattedInboxIds(CTE_TEST_FEED_POD, status, "all", 50),
                        dao.getFeedScopedAllFormatInboxIds(CTE_TEST_FEED_POD, status, 50),
                        "feed-scoped parity mismatch for status=$status",
                    )
                    assertEquals(
                        dao.getTagScopedFormattedInboxIds("EdgeTag", status, "all", 50),
                        dao.getTagScopedAllFormatInboxIds("EdgeTag", status, 50),
                        "tag-scoped parity mismatch for status=$status",
                    )
                }

                // Verify specific semantics:
                val feedUnread = dao.getFeedScopedAllFormatInboxIds(CTE_TEST_FEED_POD, "unread", 50)
                assertTrue("del-hop-orig" in feedUnread, "deleted leaf must not dismiss peer")
                assertTrue("mrg-hop-orig" in feedUnread, "merged intermediate must sever chain")
                assertTrue("read-want" in feedUnread, "read+want entry stays unread")
                assertFalse("read-non-want" in feedUnread, "read non-want entry is archived")
                assertFalse(
                    "hu1-orig" in feedUnread,
                    "has_updates=1 rebroadcast dismissal must propagate backwards to original",
                )
                val feedArchived =
                    dao.getFeedScopedAllFormatInboxIds(CTE_TEST_FEED_POD, "archived", 50)
                assertTrue("read-non-want" in feedArchived)
                assertTrue("hu1-orig" in feedArchived)
                assertFalse("read-want" in feedArchived)
            } finally {
                env.close()
            }
        }

    private suspend fun assertBatchDismissParity(dao: RocheDao) {
        val c7 = "2026-12-08T00:00:00Z"
        val c30 = "2026-11-15T00:00:00Z"
        assertEquals(
            dao.getVisibleUnreadFormattedBatchDismissSummary("all", c7, c30),
            dao.getVisibleUnreadAllFormatBatchDismissSummary(c7, c30),
        )
        assertEquals(
            dao.getVisibleStarredFormattedBatchDismissSummary("all", c7, c30),
            dao.getVisibleStarredAllFormatBatchDismissSummary(c7, c30),
        )
        assertEquals(
            dao.getFeedScopedFormattedBatchDismissSummary(CTE_TEST_FEED_POD, false, "all", c7, c30),
            dao.getFeedScopedAllFormatBatchDismissSummary(CTE_TEST_FEED_POD, false, c7, c30),
        )
        assertEquals(
            dao.getTagScopedFormattedBatchDismissSummary("DeepTag", false, "all", c7, c30),
            dao.getTagScopedAllFormatBatchDismissSummary("DeepTag", false, c7, c30),
        )
        for (cutoff in listOf(null, c7, c30)) {
            assertEquals(
                dao.getBatchDismissibleUnreadFormattedIds("all", cutoff, 50),
                dao.getBatchDismissibleUnreadAllFormatIds(cutoff, 50),
            )
            assertEquals(
                dao.getBatchDismissibleStarredFormattedIds("all", cutoff, 50),
                dao.getBatchDismissibleStarredAllFormatIds(cutoff, 50),
            )
            assertEquals(
                dao.getFeedScopedBatchDismissibleFormattedIds(
                    CTE_TEST_FEED_POD,
                    "all",
                    cutoff,
                    50,
                ),
                dao.getFeedScopedBatchDismissibleAllFormatIds(CTE_TEST_FEED_POD, cutoff, 50),
            )
            assertEquals(
                dao.getTagScopedBatchDismissibleFormattedIds("DeepTag", "all", cutoff, 50),
                dao.getTagScopedBatchDismissibleAllFormatIds("DeepTag", cutoff, 50),
            )
        }
    }

    private suspend fun seedEdgePropagationGraph(dao: RocheDao) {
        seedCteTestTwoFeeds(dao)
        dao.upsertTag(TagRow(id = "tag-edge", name = "EdgeTag"))
        dao.insertEntryIgnore(
            EntryEntity(
                id = WANT_TO_READ_COLLECTION_ID,
                kind = "collection",
                title = "Want",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                hlc = PARITY_HLC,
            )
        )
        dao.upsertCollectionSpec(
            CollectionSpecEntity(collectionId = WANT_TO_READ_COLLECTION_ID, role = "want")
        )
        // 1. Soft-deleted consumed leaf must NOT propagate consumed status.
        seedCteTestEntry(dao, "del-hop-orig", CTE_TEST_FEED_POD, "article", "2026-12-01T10:00:00Z")
        seedCteTestEntry(dao, "del-hop-leaf", CTE_TEST_FEED_YT, "video", "2026-12-01T10:00:00Z")
        setCteTestState(dao, "del-hop-leaf", inboxState = "deleted")
        addCteTestLog(dao, "cl-del-leaf", "del-hop-leaf", "consumed", "2026-12-02T00:00:00Z")
        linkCteTestSim(dao, "del-hop-orig", "del-hop-leaf")

        // 2. Merged intermediate node severs 2-hop chain.
        seedCteTestEntry(dao, "mrg-hop-orig", CTE_TEST_FEED_POD, "article", "2026-12-02T10:00:00Z")
        seedCteTestEntry(dao, "mrg-hop-mid", CTE_TEST_FEED_POD, "article", "2026-12-03T10:00:00Z")
        seedCteTestEntry(dao, "mrg-hop-leaf", CTE_TEST_FEED_YT, "video", "2026-12-03T10:00:00Z")
        setCteTestState(dao, "mrg-hop-leaf", inboxState = "dismissed")
        dao.upsertEntry(dao.getEntryById("mrg-hop-mid")!!.copy(mergedIntoId = "del-hop-orig"))
        linkCteTestReb(dao, "mrg-hop-orig", "mrg-hop-mid", hasUpdates = false)
        linkCteTestSim(dao, "mrg-hop-mid", "mrg-hop-leaf")

        // 3. has_updates = 1 reverse propagation (reb dismissed -> orig archived).
        seedCteTestEntry(dao, "hu1-orig", CTE_TEST_FEED_POD, "article", "2026-12-04T10:00:00Z")
        seedCteTestEntry(dao, "hu1-reb", CTE_TEST_FEED_POD, "article", "2026-12-05T10:00:00Z")
        setCteTestState(dao, "hu1-reb", inboxState = "dismissed")
        linkCteTestReb(dao, "hu1-orig", "hu1-reb", hasUpdates = true)

        // 4. READ_NON_WANT_ARCHIVED_E_EXPR vs read-in-want.
        seedCteTestEntry(dao, "read-non-want", CTE_TEST_FEED_POD, "article", "2026-12-06T10:00:00Z")
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "read-non-want",
                inboxState = "none",
                readAt = "2026-12-06T12:00:00Z",
                updatedAt = "2026-12-06T12:00:00Z",
                hlc = PARITY_HLC,
            )
        )
        seedCteTestEntry(dao, "read-want", CTE_TEST_FEED_POD, "article", "2026-12-07T10:00:00Z")
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "read-want",
                inboxState = "none",
                readAt = "2026-12-07T12:00:00Z",
                updatedAt = "2026-12-07T12:00:00Z",
                hlc = PARITY_HLC,
            )
        )
        addCteTestToCollection(dao, WANT_TO_READ_COLLECTION_ID, "read-want", "2026-12-07T11:00:00Z")

        for (id in
            listOf("del-hop-orig", "mrg-hop-orig", "hu1-orig", "read-non-want", "read-want")) {
            dao.insertItemTag(ItemTagRow(id, "tag-edge"))
        }
    }

    @Test
    fun `EXPLAIN QUERY PLAN avoids index_entries_mergedIntoId, CTEs, and entry_content both before and after ANALYZE`() =
        runTest {
            val dbFile = File(tempDir, "explain_optimization_plans.db")
            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                seedRichParityGraph(db.dao())
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            ConfiguredBundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                assertOptimizedPlans(conn, phase = "without ANALYZE")
                conn.prepare("ANALYZE").use { it.step() }
                assertOptimizedPlans(conn, phase = "after ANALYZE")
            }
        }

    private fun assertOptimizedPlans(conn: SQLiteConnection, phase: String) {
        val unreadPlan =
            explainPlan(conn, VISIBLE_UNREAD_ALL_FORMAT_INBOX_IDS_SQL.replace(":limit", "151"))
        assertTrue(
            unreadPlan.any { "index_entry_state_inboxState_sortTs_entryId" in it },
            "[$phase] Expected sortTs index in unread plan: $unreadPlan",
        )
        assertFalse(
            unreadPlan.any {
                "entry_content" in it ||
                    "MATERIALIZE" in it ||
                    "index_entries_mergedIntoId" in it ||
                    "USE TEMP B-TREE FOR ORDER BY" in it
            },
            "[$phase] Unexpected ec/CTE/mergedIntoId/sort in unread plan: $unreadPlan",
        )

        val recentAllPlan =
            explainPlan(
                conn,
                VISIBLE_RECENT_ALL_STATUS_ALL_FORMAT_IDS_SQL.replace(":limit", "151"),
            )
        assertFalse(
            recentAllPlan.any {
                "entry_content" in it || "MATERIALIZE" in it || "index_entries_mergedIntoId" in it
            },
            "[$phase] Unexpected ec/CTE/mergedIntoId in recent-all plan: $recentAllPlan",
        )

        val starredPlan =
            explainPlan(conn, VISIBLE_STARRED_ALL_FORMAT_INBOX_IDS_SQL.replace(":limit", "151"))
        assertFalse(
            starredPlan.any {
                "entry_content" in it || "MATERIALIZE" in it || "index_entries_mergedIntoId" in it
            },
            "[$phase] Unexpected ec/CTE/mergedIntoId in starred plan: $starredPlan",
        )

        val tagPlan = explainPlan(conn, TAG_UNREAD_COUNTS_SQL)
        assertTrue(
            tagPlan.firstOrNull().orEmpty().contains("index_collection_specs_role"),
            "[$phase] Expected TAG_UNREAD_COUNTS to drive from collection_specs(role): $tagPlan",
        )
        assertFalse(
            tagPlan.any {
                "SCAN entries" in it || "MATERIALIZE" in it || "index_entries_mergedIntoId" in it
            },
            "[$phase] Unexpected scan/CTE/mergedIntoId in TAG_UNREAD_COUNTS: $tagPlan",
        )

        val legacyPlan =
            explainPlan(
                conn,
                LEGACY_FEED_LINKS_FOR_ENTRIES_SQL.replace(":entryIds", "'e-solo', 'e-legacy-pub'"),
            )
        assertTrue(
            legacyPlan
                .firstOrNull()
                .orEmpty()
                .contains("index_collection_entries_entryId_addedAt_collectionId"),
            "[$phase] Expected LEGACY_FEED_LINKS to drive from collection_entries: $legacyPlan",
        )
        assertFalse(
            legacyPlan.any { "SCAN entries" in it || "index_entries_kind_mergedIntoId" in it },
            "[$phase] Unexpected entries scan in LEGACY_FEED_LINKS: $legacyPlan",
        )

        val rawPreviewPlan =
            explainPlan(
                conn,
                LIVE_RAW_PREVIEW_BY_IDS_SQL.replace(":ids", "'e-solo', 'e-legacy-pub'"),
            )
        assertFalse(
            rawPreviewPlan.any { "index_entries_mergedIntoId" in it },
            "[$phase] RAW_PREVIEW must never seek index_entries_mergedIntoId: $rawPreviewPlan",
        )

        val feedsPlan = explainPlan(conn, FEED_ROW_SELECT)
        assertFalse(
            feedsPlan.any { "index_entries_mergedIntoId" in it },
            "[$phase] FEED_ROW_SELECT must drive from feed_sources: $feedsPlan",
        )

        val countUnreadPlan = explainPlan(conn, COUNT_VISIBLE_UNREAD_INBOX_SQL)
        assertFalse(
            countUnreadPlan.any { "entry_content" in it },
            "[$phase] COUNT_VISIBLE_UNREAD must not touch entry_content: $countUnreadPlan",
        )

        val batchSummaryPlan =
            explainPlan(
                conn,
                VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL.replace(
                        ":cutoff7dIso",
                        "'2026-12-08T00:00:00Z'",
                    )
                    .replace(":cutoff30dIso", "'2026-11-15T00:00:00Z'"),
            )
        assertFalse(
            batchSummaryPlan.any { "entry_content" in it },
            "[$phase] All-format batch summary must not join entry_content: $batchSummaryPlan",
        )

        val offlinePlan = explainPlan(conn, COUNT_OFFLINE_CACHED_ENTRIES_SQL)
        assertFalse(
            offlinePlan.any { "index_entries_mergedIntoId" in it },
            "[$phase] COUNT_OFFLINE must never seek index_entries_mergedIntoId: $offlinePlan",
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

    private suspend fun seedRichParityGraph(dao: RocheDao) {
        seedCteTestTwoFeeds(dao)
        dao.upsertFeed(
            FeedRow(
                id = "feed-hidden",
                title = "Hidden Feed",
                url = "https://hidden.example/rss",
                feedType = "podcast",
                showInInbox = false,
            )
        )
        dao.upsertTag(TagRow(id = "tag-deep", name = "DeepTag"))
        dao.insertEntryIgnore(
            EntryEntity(
                id = WANT_TO_READ_COLLECTION_ID,
                kind = "collection",
                title = "Want to Read",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                hlc = PARITY_HLC,
            )
        )
        dao.upsertCollectionSpec(
            CollectionSpecEntity(collectionId = WANT_TO_READ_COLLECTION_ID, role = "want")
        )

        // 3-hop chain: e1_vid --sim--> e1_pod --reb(has_updates=0)--> e2_pod --sim-->
        // e2_vid(dismissed)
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
            "2026-12-05T10:00:00Z",
        )
        seedCteTestEntry(dao, "e2_vid", CTE_TEST_FEED_YT, "video", "2026-12-05T10:00:00Z")
        setCteTestState(dao, "e2_vid", inboxState = "dismissed")
        linkCteTestSim(dao, "e1_pod", "e1_vid")
        linkCteTestSim(dao, "e2_pod", "e2_vid")
        linkCteTestReb(dao, "e1_pod", "e2_pod", hasUpdates = false)

        // 3-hop consumed chain with has_updates = 1 blocking forward propagation
        seedCteTestEntry(
            dao,
            "c1_pod",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-12-02T10:00:00Z",
        )
        seedCteTestEntry(dao, "c1_vid", CTE_TEST_FEED_YT, "video", "2026-12-02T10:00:00Z")
        seedCteTestEntry(
            dao,
            "c2_pod",
            CTE_TEST_FEED_POD,
            "podcast_episode",
            "2026-12-06T10:00:00Z",
        )
        addCteTestLog(dao, "cl-c1-vid", "c1_vid", "consumed", "2026-12-06T12:00:00Z")
        linkCteTestSim(dao, "c1_pod", "c1_vid")
        linkCteTestReb(dao, "c1_pod", "c2_pod", hasUpdates = true)

        // Hidden podcast primary shadowing visible YT sibling globally, but NOT in starred if pod
        // unstarred
        seedCteTestEntry(dao, "h_pod", "feed-hidden", "podcast_episode", "2026-12-07T10:00:00Z")
        seedCteTestEntry(dao, "v_yt", CTE_TEST_FEED_YT, "video", "2026-12-07T10:00:00Z")
        linkCteTestSim(dao, "h_pod", "v_yt")
        addCteTestToCollection(dao, STARRED_COLLECTION_ID, "h_pod", "2026-12-07T11:00:00Z")
        addCteTestToCollection(dao, STARRED_COLLECTION_ID, "v_yt", "2026-12-07T11:00:00Z")

        // Solo unread + starred article + older article
        seedCteTestEntry(dao, "e-solo", CTE_TEST_FEED_POD, "article", "2026-12-10T10:00:00Z")
        seedCteTestEntry(dao, "e-old", CTE_TEST_FEED_POD, "article", "2026-11-01T10:00:00Z")
        addCteTestToCollection(dao, STARRED_COLLECTION_ID, "e-solo", "2026-12-10T11:00:00Z")

        // Rebroadcast shadow inside tag
        seedCteTestEntry(dao, "t-orig", CTE_TEST_FEED_POD, "article", "2026-12-03T10:00:00Z")
        seedCteTestEntry(dao, "t-reb", CTE_TEST_FEED_POD, "article", "2026-12-09T10:00:00Z")
        linkCteTestReb(dao, "t-orig", "t-reb", hasUpdates = false)

        // Stateless entry_content-only item in tag
        dao.upsertEntry(
            EntryEntity(
                id = "t-stateless",
                kind = "article",
                title = "Stateless Tag Entry",
                url = "https://example.com/t-stateless",
                publishedAt = "2026-12-08T10:00:00Z",
                createdAt = "2026-12-08T10:00:00Z",
                updatedAt = "2026-12-08T10:00:00Z",
                hlc = PARITY_HLC,
            )
        )
        dao.upsertEntryContent(EntryContentEntity(entryId = "t-stateless", contentType = "article"))

        for (id in
            listOf(
                "e1_pod",
                "e1_vid",
                "e2_pod",
                "c1_pod",
                "c2_pod",
                "e-solo",
                "t-orig",
                "t-reb",
                "t-stateless",
            )) {
            dao.insertItemTag(ItemTagRow(id, "tag-deep"))
        }

        // Legacy feeds (one via collection_specs.role='feed', one via spec-less publication entry)
        dao.upsertEntry(
            EntryEntity(
                id = "legacy-role-feed",
                kind = "collection",
                title = "Legacy Role Feed",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                hlc = PARITY_HLC,
            )
        )
        dao.upsertCollectionSpec(
            CollectionSpecEntity(collectionId = "legacy-role-feed", role = "feed")
        )
        dao.upsertEntry(
            EntryEntity(
                id = "legacy-pub",
                kind = "publication",
                title = "Legacy Pub",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                hlc = PARITY_HLC,
            )
        )
        seedCteTestEntry(
            dao,
            "e-legacy-role",
            "legacy-role-feed",
            "article",
            "2026-12-04T10:00:00Z",
        )
        seedCteTestEntry(dao, "e-legacy-pub", "legacy-pub", "article", "2026-12-04T11:00:00Z")
    }

    private companion object {
        private const val PARITY_HLC = "001796000001000-0000-peer"
    }
}
