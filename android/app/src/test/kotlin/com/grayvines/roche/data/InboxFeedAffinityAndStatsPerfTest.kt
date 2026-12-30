package com.grayvines.roche.data

import androidx.sqlite.SQLiteConnection
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.FEED_STATS_BY_IDS_SQL
import com.grayvines.roche.data.local.FEED_STATS_SQL
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedStatsRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.ui.inbox.computeAffinity
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class InboxFeedAffinityAndStatsPerfTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `inbox dismiss does not rerun FEED_STATS_SQL while consumption refreshes Feed Affinity`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "affinity_no_rescan.db",
                    prefsFileName = "affinity_no_rescan.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                seedCteTestEntry(realDao, "e-1", FEED_A, "article", "2026-12-10T10:00:00Z")
                seedCteTestEntry(realDao, "e-2", FEED_A, "article", "2026-12-11T10:00:00Z")
                seedCteTestEntry(realDao, "e-3", FEED_A, "article", "2026-12-12T10:00:00Z")

                val spyDao = CountingFeedStatsDao(realDao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )
                val scope = InboxBatchDismissScopeKey()
                val s1 = realDao.getRepositoryStamp().toInboxInputStamp()
                val settled = MutableStateFlow(scope to s1)

                val emissions = mutableListOf<Map<String, FeedStatsRow>>()
                val firstEmission = CompletableDeferred<Unit>()
                val collectJob =
                    launch(testDispatcher) {
                        streams.inboxFeedStatsForSettledWindow(settled).take(2).collect { emission
                            ->
                            emissions.add(emission.statsById)
                            firstEmission.complete(Unit)
                        }
                    }
                firstEmission.await()
                assertEquals(1, spyDao.getFeedStatsCalls.get())
                assertEquals(0, emissions.single()[FEED_A]?.consumedCount)

                // Dismissing an entry bumps statesStamp only -> MUST NOT rerun FEED_STATS_SQL!
                setCteTestState(realDao, "e-1", inboxState = "dismissed")
                val s2 = realDao.getRepositoryStamp().toInboxInputStamp()
                assertTrue(s2.statesStamp > s1.statesStamp)
                assertEquals(s1.toFeedAffinityStamp(), s2.toFeedAffinityStamp())
                settled.value = scope to s2
                assertEquals(1, spyDao.getFeedStatsCalls.get())
                assertNotNull(streams.lookupCachedFeedAffinityStats(s2.toFeedAffinityStamp()))

                // Consuming an entry bumps logsStamp -> MUST refresh Feed Affinity!
                addCteTestLog(realDao, "cl-e2", "e-2", "consumed", "2026-12-12T12:00:00Z")
                val s3 = realDao.getRepositoryStamp().toInboxInputStamp()
                assertTrue(s3.logsStamp > s2.logsStamp)
                settled.value = scope to s3
                collectJob.join()
                assertEquals(2, spyDao.getFeedStatsCalls.get())
                assertEquals(1, emissions.last()[FEED_A]?.consumedCount)
            } finally {
                env.close()
            }
        }

    @Test
    fun `FEED_STATS_SQL and correlated FEED_STATS_BY_IDS_SQL match row for row with lean plans`() =
        runTest {
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "feed_stats_parity.db",
                    prefsFileName = "feed_stats_parity.preferences_pb",
                )
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                dao.upsertFeed(
                    FeedRow(FEED_B, "Feed B", "https://b.example/rss", showInInbox = true)
                )
                seedCteTestEntry(dao, "a-u", FEED_A, "article", "2026-12-10T10:00:00.000Z")
                seedCteTestEntry(dao, "a-c", FEED_A, "article", "2026-12-09T10:00:00+02:00")
                addCteTestLog(dao, "cl-ac", "a-c", "consumed", "2026-12-09T12:00:00Z")
                seedCteTestEntry(dao, "a-d", FEED_A, "article", "2026-12-08T10:00:00Z")
                setCteTestState(dao, "a-d", inboxState = "dismissed")
                seedCteTestEntry(dao, "a-orig", FEED_A, "article", "2026-12-07T10:00:00Z")
                seedCteTestEntry(dao, "b-reb", FEED_B, "article", "2026-12-11T10:00:00.000Z")
                linkCteTestReb(dao, "a-orig", "b-reb", hasUpdates = false)
                seedCteTestEntry(dao, "a-sim", FEED_A, "article", "2026-12-06T10:00:00Z")
                seedCteTestEntry(dao, "b-sim", FEED_B, "article", "2026-12-06T10:00:00Z")
                linkCteTestSim(dao, "a-sim", "b-sim")
                addCteTestLog(dao, "cl-bsim", "b-sim", "consumed", "2026-12-06T12:00:00Z")

                val allStats = dao.getFeedStats().associateBy { it.id }
                val byIdA = dao.getFeedStatsByIds(listOf(FEED_A)).single()
                val byIdB = dao.getFeedStatsByIds(listOf(FEED_B)).single()
                assertEquals(allStats.getValue(FEED_A), byIdA)
                assertEquals(allStats.getValue(FEED_B), byIdB)
                // Feed A: a-u unread, a-c & a-sim consumed (propagated), a-d dismissed, a-orig
                // rebroadcast-shadowed -> 1 unread, 2 consumed, 5 entries.
                assertEquals(1, byIdA.unreadCount)
                assertEquals(2, byIdA.consumedCount)
                assertEquals(5, byIdA.entryCount)
                // Feed B: b-reb unread, b-sim consumed -> 1 unread, 1 consumed, 2 entries.
                assertEquals(1, byIdB.unreadCount)
                assertEquals(1, byIdB.consumedCount)
                assertEquals(2, byIdB.entryCount)

                assertFeedStatsExplainPlans(File(tempDir, "feed_stats_parity.db").absolutePath)
            } finally {
                env.close()
            }
        }

    private fun assertFeedStatsExplainPlans(dbPath: String) {
        ConfiguredBundledSQLiteDriver().open(dbPath).use { conn ->
            for (phase in listOf("pre-ANALYZE", "post-ANALYZE")) {
                if (phase == "post-ANALYZE") {
                    conn.prepare("ANALYZE").use { it.step() }
                }
                val allPlan = explainPlanRows(conn, FEED_STATS_SQL)
                assertFalse(
                    allPlan.any {
                        "MATERIALIZE _all_consumed_ids" in it ||
                            "MATERIALIZE _feed_not_unread" in it ||
                            "USE TEMP B-TREE FOR GROUP BY" in it
                    },
                    "[$phase] FEED_STATS_SQL must skip 57k consumed sort & temp group: $allPlan",
                )
                val byIdsPlan =
                    explainPlanRows(
                        conn,
                        FEED_STATS_BY_IDS_SQL.replace("(:feedIds)", "('$FEED_A')"),
                    )
                assertFalse(
                    byIdsPlan.any { "MATERIALIZE" in it },
                    "[$phase] FEED_STATS_BY_IDS_SQL must be 100% correlated (0 CTEs): $byIdsPlan",
                )
            }
        }
    }

    @Test
    fun `entry and feed context modals hydrate Feed Affinity from cache and fast fallback`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "modal_affinity.db",
                    prefsFileName = "modal_affinity.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                repeat(6) { idx ->
                    val id = "mc-$idx"
                    seedCteTestEntry(
                        realDao,
                        id,
                        FEED_A,
                        "article",
                        "2026-12-0${idx + 1}T10:00:00Z",
                    )
                    addCteTestLog(
                        realDao,
                        "cl-mc-$idx",
                        id,
                        "consumed",
                        "2026-12-0${idx + 1}T12:00:00Z",
                    )
                }
                seedCteTestEntry(realDao, "mu-1", FEED_A, "article", "2026-12-10T10:00:00Z")

                val spyDao = CountingFeedStatsDao(realDao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )

                // Cold modal open uses fast single-feed getFeedStatsByIds (zero full scan!)
                val entryModal = streams.entryContextModal("mu-1").first()
                val entryFeed = entryModal.feeds.single { it.id == FEED_A }
                assertEquals(6, entryFeed.consumedCount)
                assertEquals(7, entryFeed.entryCount)
                assertTrue(entryFeed.computeAffinity().hasVisualHint)
                assertEquals(0, spyDao.getFeedStatsCalls.get())
                assertEquals(1, spyDao.getFeedStatsByIdsCalls.get())

                val feedModal = streams.feedContextModal(FEED_A).first()
                assertEquals(6, feedModal.feed?.consumedCount)
                assertEquals(7, feedModal.feed?.entryCount)
                assertTrue(feedModal.feed!!.computeAffinity().hasVisualHint)
                assertEquals(0, spyDao.getFeedStatsCalls.get())
                assertEquals(2, spyDao.getFeedStatsByIdsCalls.get())
            } finally {
                env.close()
            }
        }

    private fun explainPlanRows(conn: SQLiteConnection, sql: String): List<String> {
        val rows = mutableListOf<String>()
        conn.prepare("EXPLAIN QUERY PLAN $sql").use { stmt ->
            while (stmt.step()) {
                rows.add(stmt.getText(3))
            }
        }
        return rows
    }

    private class CountingFeedStatsDao(private val delegate: RocheDao) : RocheDao by delegate {
        val getFeedStatsCalls = AtomicInteger(0)
        val getFeedStatsByIdsCalls = AtomicInteger(0)

        override suspend fun getFeedStats(): List<FeedStatsRow> {
            getFeedStatsCalls.incrementAndGet()
            return delegate.getFeedStats()
        }

        override suspend fun getFeedStatsByIds(feedIds: List<String>): List<FeedStatsRow> {
            getFeedStatsByIdsCalls.incrementAndGet()
            return delegate.getFeedStatsByIds(feedIds)
        }
    }

    private companion object {
        private const val FEED_A = "feed-aff-a"
        private const val FEED_B = "feed-aff-b"
    }
}
