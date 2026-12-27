package com.grayvines.roche.ui

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RECENT_CONSUMED_IDS_BOUNDED_BY_KIND_SQL
import com.grayvines.roche.data.local.RECENT_CONSUMED_IDS_BOUNDED_SQL
import com.grayvines.roche.data.local.RECENT_CONSUMED_IDS_BY_KINDS_SQL
import com.grayvines.roche.data.local.RECENT_CONSUMED_IDS_IN_COLLECTION_SQL
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.ranking.ActiveRankSessionUiState
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.ranking.RankSkipClusterSelector
import com.grayvines.roche.ui.ranking.clusterSizeCountNote
import java.io.File
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AdaptiveRankingRoundTwoFixesTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "adaptive_ranking_r2.preferences_pb").also {
                    envOrNull = it
                }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `sparse entry detail uses full collection coordinates while focused settlement stays in compared pool`() =
        runTest {
            // Small collection (<= 500): 30 calibrated + 105 unranked + 1 focus ranked below
            // median.
            val calibrated = seedCalibratedEntries(EntryKind.ALBUM, prefix = "cal-alb", count = 30)
            val unranked = seedBulkConsumedEntries(EntryKind.ALBUM, prefix = "unr-alb", count = 105)
            val focusId =
                seedSingleEntry(EntryKind.ALBUM, "Below Median Focus", "2026-12-26T12:00:00Z")
            placeBelowMedian(calibrated, focusId)

            assertSparseDetailVsFocusedParity(
                slug = "albums",
                focusId = focusId,
                calibrated = calibrated,
                unranked = unranked,
                expectedTotal = 136,
            )

            // Large banded collection (> 500): 30 calibrated + 510 unranked + 1 focus below median.
            val bandedCal = seedCalibratedEntries(EntryKind.BOOK, prefix = "cal-bk", count = 30)
            val bandedUnr = seedBulkConsumedEntries(EntryKind.BOOK, prefix = "unr-bk", count = 510)
            val bandedFocus =
                seedSingleEntry(EntryKind.BOOK, "Below Median Banded", "2026-12-26T12:00:00Z")
            placeBelowMedian(bandedCal, bandedFocus)

            assertSparseDetailVsFocusedParity(
                slug = "books",
                focusId = bandedFocus,
                calibrated = bandedCal,
                unranked = bandedUnr,
                expectedTotal = 541,
            )
        }

    @Test
    fun `skipping a 6-item focused list at k=5 returns a full 5-card cluster`() = runTest {
        val calibrated = seedCalibratedEntries(EntryKind.ALBUM, prefix = "six-alb", count = 5)
        val focusId = seedSingleEntry(EntryKind.ALBUM, "Sixth Focus", "2026-12-26T12:00:00Z")
        val fm = createFeatureModel(this)

        assertTrue(fm.openSession("albums", focusId))
        val round0 = requireNotNull(fm.session.value)
        assertEquals(5, round0.cluster.size)
        val round0Ids = round0.cluster.map { it.entryId }.toSet()
        assertTrue(focusId in round0Ids)
        val missingInitially = (calibrated.toSet() - round0Ids).single()

        fm.skipCluster()
        val afterSkip1 = requireNotNull(fm.session.value)
        assertNull(afterSkip1.inlineNotice)
        assertEquals(5, afterSkip1.cluster.size, "Skip on 6-item list at k=5 must keep 5 cards")
        val skip1Ids = afterSkip1.cluster.map { it.entryId }.toSet()
        assertTrue(focusId in skip1Ids)
        assertNotEquals(round0Ids, skip1Ids)
        assertTrue(missingInitially in skip1Ids)

        // Skipping again still produces a full 5-card alternate cluster.
        fm.skipCluster()
        val afterSkip2 = requireNotNull(fm.session.value)
        assertNull(afterSkip2.inlineNotice)
        assertEquals(5, afterSkip2.cluster.size)
        assertNotEquals(skip1Ids, afterSkip2.cluster.map { it.entryId }.toSet())
    }

    @Test
    fun `skip relaxes prior-round excludedOpponents when primary match is repeat or short`() =
        runTest {
            val calibrated = seedCalibratedEntries(EntryKind.ALBUM, prefix = "rel-alb", count = 5)
            val focusId = seedSingleEntry(EntryKind.ALBUM, "Relax Focus", "2026-12-26T12:00:00Z")
            val priorExcluded = setOf(calibrated[3], calibrated[4])
            val currentIds = listOf(focusId, calibrated[0], calibrated[1])
            // Mark every non-current combination of the remaining 4 items as already visited so
            // baseExcluded = priorExcluded yields a non-null REPEAT match (never FRESH).
            val visitedRemainingCombos =
                listOf(
                    setOf(focusId, calibrated[0], calibrated[2]),
                    setOf(focusId, calibrated[1], calibrated[2]),
                    setOf(focusId, calibrated[0], calibrated[1], calibrated[2]),
                    setOf(focusId, calibrated[2]),
                )
            val session =
                ActiveRankSessionUiState(
                    collectionIdOrSlug = "albums",
                    collectionTitle = "Albums",
                    focusEntryId = focusId,
                    roundIndex = 0,
                    roundCap = 10,
                    targetClusterSize = 5,
                    loadedMaxK = 3,
                    collectionMemberCount = calibrated.size + 1,
                    skippedClusters = visitedRemainingCombos,
                    excludedOpponents = priorExcluded,
                )

            val selected =
                requireNotNull(
                    RankSkipClusterSelector.selectAlternate(
                        catalog = env.repository.catalog,
                        session = session,
                        activeEntryIds = currentIds,
                        manualExcludedIds = emptySet(),
                    )
                )
            assertEquals(
                5,
                selected.cluster.size,
                "Relaxing prior excludedOpponents should recover a fresh 5-card cluster",
            )
            val chosenIds = selected.cluster.map { it.entryId }.toSet()
            assertTrue(focusId in chosenIds)
            assertTrue(
                chosenIds.any { it in priorExcluded },
                "Expected relaxed skip to include a prior-round excluded opponent, got $chosenIds",
            )
            assertTrue(
                (selected.excludedOpponents intersect chosenIds).isEmpty(),
                "Chosen items must be removed from excludedOpponents",
            )
        }

    @Test
    fun `recent consumed bounded query uses status_ts index without full temp B-tree sort`() =
        runTest {
            val dbFile = File(tempDir, "recent_consumed_plan.db")
            val fileDb =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(BundledSQLiteDriver())
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                fileDb.inWriteTx {
                    val dao = fileDb.dao()
                    dao.upsertEntries(
                        listOf(
                            EntryEntity(
                                id = "s-1",
                                kind = EntryKind.SONG.wireValue,
                                title = "Song 1",
                                mergedIntoId = "",
                                createdAt = "2026-12-20T10:00:00Z",
                                updatedAt = "2026-12-20T10:00:00Z",
                            ),
                            EntryEntity(
                                id = "m-1",
                                kind = EntryKind.MOVIE.wireValue,
                                title = "Movie 1",
                                mergedIntoId = null,
                                createdAt = "2026-12-21T10:00:00Z",
                                updatedAt = "2026-12-21T10:00:00Z",
                            ),
                            EntryEntity(
                                id = "m-merged",
                                kind = EntryKind.MOVIE.wireValue,
                                title = "Merged Movie",
                                mergedIntoId = "m-1",
                                createdAt = "2026-12-22T10:00:00Z",
                                updatedAt = "2026-12-22T10:00:00Z",
                            ),
                        )
                    )
                    dao.upsertConsumptionLogs(
                        listOf(
                            ConsumptionLogEntity(
                                id = "l-1",
                                entryId = "s-1",
                                ts = "2026-12-20T10:00:00Z",
                                status = "consumed",
                                createdAt = "2026-12-20T10:00:00Z",
                            ),
                            ConsumptionLogEntity(
                                id = "l-2",
                                entryId = "m-1",
                                ts = "2026-12-21T10:00:00Z",
                                status = "consumed",
                                createdAt = "2026-12-21T10:00:00Z",
                            ),
                            ConsumptionLogEntity(
                                id = "l-3",
                                entryId = "m-merged",
                                ts = "2026-12-22T10:00:00Z",
                                status = "consumed",
                                createdAt = "2026-12-22T10:00:00Z",
                            ),
                        )
                    )
                }
                val dao = fileDb.dao()
                assertEquals(listOf("m-1", "s-1"), dao.getRecentConsumedEntryIdsBounded(512))
                assertEquals(
                    listOf("s-1"),
                    dao.getRecentConsumedEntryIdsBoundedByKind(EntryKind.SONG.wireValue, 512),
                )
            } finally {
                fileDb.close()
            }

            BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                val boundedPlan =
                    explainQueryPlan(
                        conn,
                        RECENT_CONSUMED_IDS_BOUNDED_SQL.replace(":scanWindow", "512"),
                    )
                assertTrue(
                    boundedPlan.any { "index_consumption_log_status_ts" in it },
                    "Expected status_ts index, got: $boundedPlan",
                )
                assertFalse(
                    boundedPlan.any { "USE TEMP B-TREE FOR ORDER BY" in it },
                    "Expected no full temp B-tree sort, got: $boundedPlan",
                )
                assertFalse(
                    boundedPlan.any { it.startsWith("SCAN cl") || it.startsWith("SCAN e") },
                    "Unexpected table scan: $boundedPlan",
                )

                val boundedKindPlan =
                    explainQueryPlan(
                        conn,
                        RECENT_CONSUMED_IDS_BOUNDED_BY_KIND_SQL.replace(":kind", "'song'")
                            .replace(":scanWindow", "512"),
                    )
                assertTrue(
                    boundedKindPlan.any { "index_consumption_log_status_ts" in it },
                    "Expected status_ts index for kind-bounded query, got: $boundedKindPlan",
                )
                assertFalse(
                    boundedKindPlan.any { "USE TEMP B-TREE FOR ORDER BY" in it },
                    "Expected no full temp B-tree sort for kind-bounded query: $boundedKindPlan",
                )

                val colPlan =
                    explainQueryPlan(
                        conn,
                        RECENT_CONSUMED_IDS_IN_COLLECTION_SQL.replace(":collectionId", "'col-1'")
                            .replace(":limit", "64"),
                    )
                assertTrue(
                    colPlan.any { "SEARCH ce USING" in it },
                    "Expected collection_entries-driven plan, got: $colPlan",
                )

                val multiKindPlan =
                    explainQueryPlan(
                        conn,
                        RECENT_CONSUMED_IDS_BY_KINDS_SQL.replace(":kinds", "'movie', 'tv'")
                            .replace(":limit", "64"),
                    )
                assertTrue(
                    multiKindPlan.any { "index_entries_kind_mergedIntoId" in it },
                    "Expected kind index for multi-kind query, got: $multiKindPlan",
                )
            }
        }

    @Test
    fun `multi-kind non-song dynamic list ignores song scrobbles when hydrating recent uncompared`() =
        runTest {
            val catalog = env.repository.catalog
            catalog.ensureSystemSeeded()
            val dao = env.database.dao()

            val movieId = seedSingleEntry(EntryKind.MOVIE, "Recent Movie", "2026-12-20T10:00:00Z")
            val tvId = seedSingleEntry(EntryKind.TV, "Recent Show", "2026-12-21T10:00:00Z")
            // 600 newer song scrobbles exceed RECENT_UNCOMPARED_SCAN_WINDOW (512).
            val songs = ArrayList<EntryEntity>(600)
            val logs = ArrayList<ConsumptionLogEntity>(600)
            for (i in 1..600) {
                val id = "scrobble-%04d".format(i)
                val ts = "2026-12-25T%02d:%02d:%02dZ".format(i / 60 % 24, i % 60, i % 60)
                songs.add(
                    EntryEntity(
                        id = id,
                        kind = EntryKind.SONG.wireValue,
                        title = "Track $i",
                        createdAt = ts,
                        updatedAt = ts,
                    )
                )
                logs.add(
                    ConsumptionLogEntity(
                        id = "log-$id",
                        entryId = id,
                        ts = ts,
                        status = "consumed",
                        createdAt = ts,
                    )
                )
            }
            val dynamicColId = "dyn-screen"
            env.database.inWriteTx {
                dao.upsertEntries(songs)
                dao.upsertConsumptionLogs(logs)
                dao.upsertEntry(
                    EntryEntity(
                        id = dynamicColId,
                        kind = EntryKind.COLLECTION.wireValue,
                        title = "Screen",
                        createdAt = "2026-12-01T00:00:00Z",
                        updatedAt = "2026-12-01T00:00:00Z",
                    )
                )
                dao.upsertCollectionSpec(
                    CollectionSpecEntity(
                        collectionId = dynamicColId,
                        slug = "screen",
                        role = CollectionRole.LIST.wireValue,
                        ruleJson = """{"kinds":["movie","tv"],"consumed":true}""",
                    )
                )
            }

            val snapshot =
                requireNotNull(catalog.loadRankCandidatePoolSnapshot(dynamicColId, null, 0))
            assertEquals(listOf(tvId, movieId), snapshot.recentUncomparedIds)
        }

    @Test
    fun `clusterSizeCountNote and setClusterSize partial reload loadedMaxK match Web parity`() =
        runTest {
            assertEquals("5 items", clusterSizeCountNote(5, 5, activeSize = 5, 0))
            assertEquals("3 of 5 shown", clusterSizeCountNote(3, 5, activeSize = 3, 0))
            assertEquals("2 of 3 (1 excluded)", clusterSizeCountNote(2, 5, activeSize = 3, 1))
            assertEquals("4 of 5 (1 excluded)", clusterSizeCountNote(4, 5, activeSize = 5, 1))
            assertEquals("3 of 4 (1 excluded)", clusterSizeCountNote(3, 4, activeSize = 5, 1))

            // Growing targetClusterSize to 5 on a 3-item list records loadedMaxK = 3 (actual
            // cluster size), not 5.
            val colId = env.repository.catalog.createCustomList("Three Items", CollectionRole.LIST)
            val ids = seedBulkConsumedEntries(EntryKind.MOVIE, prefix = "three-mv", count = 3)
            for (id in ids) {
                env.repository.catalog.addCollectionEntry(colId, id)
            }
            env.settings.update { it.copy(rankClusterSize = 2) }
            val fm = createFeatureModel(this)
            assertTrue(fm.openSession(colId, null))
            assertEquals(2, requireNotNull(fm.session.value).loadedMaxK)

            fm.setClusterSize(clusterSize = 5, reloadCluster = true)
            val grown = requireNotNull(fm.session.value)
            assertEquals(5, grown.targetClusterSize)
            assertEquals(3, grown.cluster.size)
            assertEquals(3, grown.loadedMaxK)
        }

    private suspend fun assertSparseDetailVsFocusedParity(
        slug: String,
        focusId: String,
        calibrated: List<String>,
        unranked: List<String>,
        expectedTotal: Int,
    ) {
        val catalog = env.repository.catalog
        val comparedPool = calibrated.toSet() + focusId

        val provisional = requireNotNull(catalog.resolveProvisionalFocusRank(slug, focusId))
        val settlement = requireNotNull(catalog.resolveEntrySettlement(focusId, slug))
        assertTrue(provisional.isCompared)
        assertEquals(31, provisional.comparedCount)
        assertEquals(expectedTotal, provisional.totalCount)
        assertEquals(provisional.rank, settlement.rank)
        assertEquals(provisional.tier, settlement.tier)
        assertTrue(
            settlement.rank in 16..31,
            "Expected below-median compared rank in 16..31, got ${settlement.rank}",
        )
        assertTrue(settlement.neighbors.size in 2..3)
        assertTrue(settlement.neighbors.all { it.entry.id in comparedPool })
        assertTrue(settlement.neighbors.none { it.entry.id in unranked })

        val page = catalog.loadCollectionPage(slug, limit = expectedTotal + 10)
        val pageRow = requireNotNull(page.entries.firstOrNull { it.entry.id == focusId })
        assertTrue(
            pageRow.mean < 0.0,
            "Expected negative mean for below-median album, got ${pageRow.mean}",
        )
        assertTrue(
            pageRow.rank > unranked.size,
            "Expected full-collection rank after ${unranked.size} unranked items, got ${pageRow.rank}",
        )
        assertNotEquals(settlement.rank, pageRow.rank)

        val detail = requireNotNull(catalog.loadEntryDetail(focusId))
        val appearance =
            requireNotNull(detail.appearances.firstOrNull { it.collectionId == page.collectionId })
        assertEquals(pageRow.rank, appearance.rank)
        assertEquals(expectedTotal, appearance.totalCount)
        assertEquals(pageRow.tier, appearance.tier)
        assertEquals(pageRow.scoreOutOfTen, appearance.scoreOutOfTen)
    }

    private suspend fun placeBelowMedian(calibrated: List<String>, focusId: String) {
        // Place focus strictly below items 15..19 and above items 21..25 so mean < 0 (~#20 of 31).
        env.repository.catalog.recordComparison(
            listOf(
                listOf(calibrated[15]),
                listOf(calibrated[17]),
                listOf(calibrated[18]),
                listOf(focusId),
                listOf(calibrated[23]),
            )
        )
        env.repository.catalog.recordComparison(
            listOf(
                listOf(calibrated[16]),
                listOf(calibrated[19]),
                listOf(focusId),
                listOf(calibrated[22]),
                listOf(calibrated[25]),
            )
        )
    }

    private fun createFeatureModel(scope: TestScope): RankSessionFeatureModel =
        RankSessionFeatureModel(
            scope = scope,
            catalog = env.repository.catalog,
            settingsRepository = env.settings,
            onShowStatusMessage = {},
        )

    private suspend fun seedCalibratedEntries(
        kind: EntryKind,
        prefix: String,
        count: Int,
    ): List<String> {
        val ids = seedBulkConsumedEntries(kind, prefix = prefix, count = count)
        for (start in 0 until ids.size - 1 step 2) {
            val end = minOf(start + 5, ids.size)
            if (end - start >= 2) {
                env.repository.catalog.recordComparison(ids.subList(start, end).map(::listOf))
            }
        }
        if (ids.size > 5) {
            val stride = maxOf(1, ids.size / 5)
            val anchors = (0 until ids.size step stride).take(5).map { ids[it] }
            if (anchors.size >= 2) {
                env.repository.catalog.recordComparison(anchors.map(::listOf))
            }
        }
        return ids
    }

    private suspend fun seedBulkConsumedEntries(
        kind: EntryKind,
        prefix: String,
        count: Int,
    ): List<String> {
        env.repository.catalog.ensureSystemSeeded()
        val dao = env.database.dao()
        val entries = ArrayList<EntryEntity>(count)
        val logs = ArrayList<ConsumptionLogEntity>(count)
        val ids = ArrayList<String>(count)
        for (idx in 1..count) {
            val id = "$prefix-%03d".format(idx)
            val ts = "2024-01-%02dT%02d:00:00Z".format((idx - 1) % 28 + 1, idx % 24)
            entries.add(
                EntryEntity(
                    id = id,
                    kind = kind.wireValue,
                    title = "${if (idx % 2 == 0) "AAA" else "ZZZ"} $prefix %03d".format(idx),
                    createdAt = ts,
                    updatedAt = ts,
                    hlc = "001700000000000-0000-test",
                )
            )
            logs.add(
                ConsumptionLogEntity(
                    id = "log-$id",
                    entryId = id,
                    ts = ts,
                    status = "consumed",
                    createdAt = ts,
                    hlc = "001700000000000-0000-test",
                )
            )
            ids.add(id)
        }
        env.database.inWriteTx {
            dao.upsertEntries(entries)
            dao.upsertConsumptionLogs(logs)
        }
        return ids
    }

    private suspend fun seedSingleEntry(kind: EntryKind, title: String, tsIso: String): String {
        val id =
            env.repository.catalog.logEntry(
                input = UpsertCatalogEntryInput(kind = kind, title = title),
                status = ConsumptionStatus.CONSUMED,
            )
        val log = env.database.dao().getConsumptionLogsForEntry(id).first()
        env.repository.catalog.updateConsumptionLog(logId = log.id, tsIso = tsIso)
        return id
    }
}

private fun explainQueryPlan(conn: SQLiteConnection, sql: String): List<String> =
    conn.prepare("EXPLAIN QUERY PLAN $sql").use { stmt ->
        buildList {
            while (stmt.step()) {
                add(stmt.getText(3))
            }
        }
    }
