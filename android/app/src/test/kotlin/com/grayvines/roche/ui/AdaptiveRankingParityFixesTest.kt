package com.grayvines.roche.ui

import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.catalog.normalizeComparisonTsForSort
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.ranking.sessionFacedIds
import java.io.File
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AdaptiveRankingParityFixesTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "adaptive_ranking_parity.preferences_pb").also {
                    envOrNull = it
                }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `sparse library hides round 0 provisional rank and settles strictly inside compared pool`() =
        runTest {
            val calibrated = seedCalibratedAlbums(count = 30)
            val unranked = seedBulkConsumedEntries(EntryKind.ALBUM, prefix = "unr-alb", count = 100)
            val focusId =
                seedSingleEntry(EntryKind.ALBUM, "Mid Focus Album", "2026-12-26T12:00:00Z")
            val comparedPool = calibrated.toSet() + focusId

            val fm = createFeatureModel(this)
            assertTrue(fm.openSession("albums", focusId))
            val round0 = requireNotNull(fm.session.value)
            assertNull(
                round0.provisionalRank,
                "Uncompared focus must hide Round 0 provisional rank",
            )
            assertNull(env.repository.catalog.resolveProvisionalFocusRank("albums", focusId))

            val opponents = round0.cluster.map { it.entryId }.filter { it != focusId }
            val belowMedianOrdering = (opponents + focusId).map(::listOf)
            fm.submitCluster(belowMedianOrdering)

            val round1 = requireNotNull(fm.session.value)
            val provisional = requireNotNull(round1.provisionalRank)
            assertTrue(provisional.isCompared)
            assertEquals(31, provisional.comparedCount)
            assertEquals(131, provisional.totalCount)
            assertTrue(
                provisional.rank in 1..31,
                "Expected compared rank in 1..31, got ${provisional.rank}",
            )
            assertNotNull(provisional.tier)

            fm.finishEarly()
            val settled = requireNotNull(fm.session.value)
            val settlement = requireNotNull(settled.settlement)
            assertTrue(settlement.isCompared)
            assertEquals(31, settlement.comparedCount)
            assertEquals(131, settlement.totalCount)
            assertTrue(settlement.rank in 1..31)
            assertNotNull(settlement.tier)
            assertTrue(settlement.neighbors.size in 2..3)
            assertTrue(
                settlement.neighbors.all { it.entry.id in comparedPool },
                "Settlement neighbors must exclude unranked entries, got ${settlement.neighbors.map { it.entry.id }}",
            )
            assertTrue(settlement.neighbors.none { it.entry.id in unranked })
            assertEquals(settlement.rank, settled.provisionalRank?.rank)

            // Verify the same compared-pool invariants on a >500 banded sparse collection.
            val bandedCalibrated =
                seedBulkConsumedEntries(EntryKind.BOOK, prefix = "cal-bk", count = 30)
            seedBulkConsumedEntries(EntryKind.BOOK, prefix = "unr-bk", count = 510)
            val bandedFocus =
                seedSingleEntry(EntryKind.BOOK, "ZZZ Banded Focus", "2026-12-26T12:00:00Z")
            calibrateLadder(bandedCalibrated)
            assertNull(env.repository.catalog.resolveProvisionalFocusRank("books", bandedFocus))

            env.repository.catalog.recordComparison(
                listOf(
                    listOf(bandedCalibrated[12]),
                    listOf(bandedCalibrated[15]),
                    listOf(bandedFocus),
                    listOf(bandedCalibrated[25]),
                )
            )
            val bandedSettle =
                requireNotNull(env.repository.catalog.resolveEntrySettlement(bandedFocus, "books"))
            val bandedComparedSet = bandedCalibrated.toSet() + bandedFocus
            assertTrue(bandedSettle.isCompared)
            assertEquals(31, bandedSettle.comparedCount)
            assertEquals(541, bandedSettle.totalCount)
            assertTrue(bandedSettle.rank in 1..31)
            assertTrue(bandedSettle.neighbors.all { it.entry.id in bandedComparedSet })
        }

    @Test
    fun `recent consumed queries scope by kind and collection and exclude merged entries`() =
        runTest {
            val catalog = env.repository.catalog
            catalog.ensureSystemSeeded()
            val dao = env.database.dao()

            val alb1 = seedSingleEntry(EntryKind.ALBUM, "Album 1", "2026-12-20T10:00:00Z")
            val alb2 = seedSingleEntry(EntryKind.ALBUM, "Album 2", "2026-12-21T10:00:00Z")
            val alb3 = seedSingleEntry(EntryKind.ALBUM, "Album 3", "2026-12-22T10:00:00Z")
            val mergedAlb = seedSingleEntry(EntryKind.ALBUM, "Merged Alb", "2026-12-26T23:59:59Z")
            val mergedRow = requireNotNull(dao.getEntryById(mergedAlb))
            dao.upsertEntry(mergedRow.copy(mergedIntoId = alb1))

            // 150 newer song plays must not push albums out of the kind-scoped query.
            val songs = ArrayList<EntryEntity>(150)
            val songLogs = ArrayList<ConsumptionLogEntity>(150)
            for (i in 1..150) {
                val id = "recent-song-%03d".format(i)
                val ts = "2026-12-25T%02d:%02d:00Z".format(i / 60, i % 60)
                songs.add(
                    EntryEntity(
                        id = id,
                        kind = EntryKind.SONG.wireValue,
                        title = "Song $i",
                        createdAt = ts,
                        updatedAt = ts,
                        hlc = "001798000000000-0000-test",
                    )
                )
                songLogs.add(
                    ConsumptionLogEntity(
                        id = "log-$id",
                        entryId = id,
                        ts = ts,
                        status = "consumed",
                        createdAt = ts,
                        hlc = "001798000000000-0000-test",
                    )
                )
            }
            env.database.inWriteTx {
                dao.upsertEntries(songs)
                dao.upsertConsumptionLogs(songLogs)
            }

            val recentAlbums = dao.getRecentConsumedEntryIdsByKind(EntryKind.ALBUM.wireValue, 64)
            assertEquals(listOf(alb3, alb2, alb1), recentAlbums)

            val manualColId = catalog.createCustomList("Favorites", CollectionRole.LIST)
            catalog.addCollectionEntry(manualColId, alb1)
            catalog.addCollectionEntry(manualColId, alb3)
            catalog.addCollectionEntry(manualColId, mergedAlb)
            val recentManual = dao.getRecentConsumedEntryIdsInCollection(manualColId, 64)
            assertEquals(listOf(alb3, alb1), recentManual)

            val bounded = dao.getRecentConsumedEntryIdsBounded(scanWindow = 200).distinct()
            assertFalse(mergedAlb in bounded)
            assertEquals("recent-song-150", bounded.first())
        }

    @Test
    fun `mixed precision comparison timestamps sort strictly chronologically in SQL and Kotlin`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            val earlierTs = "2026-12-26T12:00:00Z"
            val laterTs = "2026-12-26T12:00:00.100Z"
            val ordJson = """[["e1"],["e2"]]"""
            env.database.inWriteTx {
                dao.insertComparisonsIgnore(
                    listOf(
                        ComparisonEntity(
                            id = "global-later",
                            ts = laterTs,
                            scopeCollectionId = null,
                            orderingJson = ordJson,
                            createdAt = laterTs,
                            hlc = "001798000000100-0000-test",
                        ),
                        ComparisonEntity(
                            id = "global-earlier",
                            ts = earlierTs,
                            scopeCollectionId = null,
                            orderingJson = ordJson,
                            createdAt = earlierTs,
                            hlc = "001798000000000-0000-test",
                        ),
                        ComparisonEntity(
                            id = "scoped-later",
                            ts = laterTs,
                            scopeCollectionId = UP_NEXT_COLLECTION_ID,
                            orderingJson = ordJson,
                            createdAt = laterTs,
                            hlc = "001798000000100-0000-test",
                        ),
                        ComparisonEntity(
                            id = "scoped-earlier",
                            ts = earlierTs,
                            scopeCollectionId = UP_NEXT_COLLECTION_ID,
                            orderingJson = ordJson,
                            createdAt = earlierTs,
                            hlc = "001798000000000-0000-test",
                        ),
                    )
                )
            }

            assertEquals(
                listOf("global-earlier", "global-later"),
                dao.getGlobalComparisons().map { it.id },
            )
            assertEquals(
                listOf("scoped-earlier", "scoped-later"),
                dao.getScopedComparisonsIn(listOf(UP_NEXT_COLLECTION_ID)).map { it.id },
            )
            assertTrue(
                normalizeComparisonTsForSort(earlierTs) < normalizeComparisonTsForSort(laterTs)
            )
        }

    @Test
    fun `keep refining on a 5-item list honors minRoundsBeforeSettle and respects max custom rounds`() =
        runTest {
            assertEquals(50, EpRankingEngine.MAX_FOCUSED_CUSTOM_ROUNDS)
            val calibrated = seedCalibratedAlbums(count = 4)
            val focusId = seedSingleEntry(EntryKind.ALBUM, "Fifth Focus", "2026-12-26T12:00:00Z")
            val messages = mutableListOf<String>()
            val fm = createFeatureModel(this, onMessage = messages::add)

            assertTrue(fm.openSession("albums", focusId))
            val r0 = requireNotNull(fm.session.value)
            assertEquals(5, r0.cluster.size)

            // Round 0: place focus #1 -> settles immediately on a 5-item list.
            fm.submitCluster((listOf(focusId) + calibrated).map(::listOf))
            val settled1 = requireNotNull(fm.session.value)
            assertEquals(1, settled1.roundIndex)
            val firstSettlement = requireNotNull(settled1.settlement)
            assertTrue(firstSettlement.rank in 1..2)
            assertEquals(firstSettlement.rank, settled1.provisionalRank?.rank)

            // Keep Refining: minRoundsBeforeSettle = 1 + 2 = 3, roundCap = 1 + 5 = 6.
            fm.keepRefining()
            val ref1 = requireNotNull(fm.session.value)
            assertNull(ref1.settlement)
            assertEquals(6, ref1.roundCap)
            assertEquals(3, ref1.minRoundsBeforeSettle)
            assertTrue(ref1.cluster.size in EpRankingEngine.MIN_K..5)
            assertEquals(firstSettlement.rank, ref1.provisionalRank?.rank)

            // Submit Round 1 reversing focus to last -> roundIndex = 2 < 3 -> must stay active and
            // refresh provisionalRank downward.
            fm.submitCluster((calibrated + focusId).map(::listOf))
            val ref2 = requireNotNull(fm.session.value)
            assertEquals(2, ref2.roundIndex)
            assertNull(ref2.settlement, "Keep Refining must honor minRoundsBeforeSettle on round 2")
            assertTrue(ref2.cluster.size in EpRankingEngine.MIN_K..5)
            val ref2Rank = requireNotNull(ref2.provisionalRank).rank
            assertTrue(ref2Rank > firstSettlement.rank)

            // Submit Round 2 -> roundIndex = 3 == minRoundsBeforeSettle -> settles cleanly.
            fm.submitCluster((calibrated + focusId).map(::listOf))
            val settled3 = requireNotNull(fm.session.value)
            assertEquals(3, settled3.roundIndex)
            assertNotNull(settled3.settlement)
            assertEquals(settled3.settlement?.rank, settled3.provisionalRank?.rank)

            // Drive session up to MAX_FOCUSED_CUSTOM_ROUNDS = 50 and verify clamping + guard.
            val maxCustomRounds = EpRankingEngine.MAX_FOCUSED_CUSTOM_ROUNDS
            while (fm.session.value?.let { it.roundIndex < maxCustomRounds } == true) {
                val cur = requireNotNull(fm.session.value)
                if (cur.settlement != null) {
                    fm.keepRefining()
                    val afterRef = requireNotNull(fm.session.value)
                    assertTrue(afterRef.roundCap <= EpRankingEngine.MAX_FOCUSED_CUSTOM_ROUNDS)
                    assertTrue(afterRef.minRoundsBeforeSettle <= afterRef.roundCap)
                } else {
                    fm.submitCluster(cur.cluster.map { listOf(it.entryId) })
                }
            }
            val atMax = requireNotNull(fm.session.value)
            assertEquals(EpRankingEngine.MAX_FOCUSED_CUSTOM_ROUNDS, atMax.roundIndex)
            if (atMax.settlement == null) fm.finishEarly()
            val settledAtMax = requireNotNull(fm.session.value)
            assertNotNull(settledAtMax.settlement)
            fm.keepRefining()
            assertNotNull(fm.session.value?.settlement)
            assertTrue(
                fm.session.value?.inlineNotice?.contains("Maximum", ignoreCase = true) == true
            )
        }

    @Test
    fun `setClusterSize reload clears skippedOpponents and preserves loadedMaxK on empty fallback`() =
        runTest {
            val albumIds =
                seedBulkConsumedEntries(EntryKind.ALBUM, prefix = "resize-alb", count = 5)
            val fm = createFeatureModel(this)
            env.settings.update { it.copy(rankClusterSize = 3) }

            assertTrue(fm.openSession("albums", null))
            fm.skipCluster()
            val afterSkip = requireNotNull(fm.session.value)
            assertTrue(afterSkip.skippedOpponents.isNotEmpty())

            fm.setClusterSize(clusterSize = 5, reloadCluster = true)
            val afterGrow = requireNotNull(fm.session.value)
            assertEquals(5, afterGrow.loadedMaxK)
            assertEquals(5, afterGrow.cluster.size)
            assertTrue(afterGrow.skippedOpponents.isEmpty())

            // Empty reload fallback preserves previous loadedMaxK & cluster while clearing skips.
            val colId = env.repository.catalog.createCustomList("Tiny Reload", CollectionRole.LIST)
            env.repository.catalog.addCollectionEntry(colId, albumIds[0])
            env.repository.catalog.addCollectionEntry(colId, albumIds[1])
            env.settings.update { it.copy(rankClusterSize = 2) }
            assertTrue(fm.openSession(colId, albumIds[0]))
            val beforeRemove = requireNotNull(fm.session.value)
            assertEquals(2, beforeRemove.loadedMaxK)
            env.repository.catalog.removeCollectionEntry(colId, albumIds[1])

            fm.setClusterSize(clusterSize = 4, reloadCluster = true)
            val afterFallback = requireNotNull(fm.session.value)
            assertEquals(4, afterFallback.targetClusterSize)
            assertEquals(2, afterFallback.loadedMaxK)
            assertEquals(beforeRemove.cluster, afterFallback.cluster)
            assertTrue(afterFallback.skippedOpponents.isEmpty())
        }

    @Test
    fun `manual x exclusions hiding all focused opponents fall back cleanly instead of settling`() =
        runTest {
            val calibrated = seedCalibratedAlbums(count = 4)
            val focusId =
                seedSingleEntry(EntryKind.ALBUM, "Excluded Test Focus", "2026-12-26T12:00:00Z")

            val withAllExcluded =
                env.repository.catalog.selectNextRankClusterWithReason(
                    collectionIdOrSlug = "albums",
                    focusEntryId = focusId,
                    excludedOpponentIds = calibrated.toSet(),
                )
            assertTrue(withAllExcluded.candidates.isEmpty())
            assertEquals(
                EpRankingEngine.FocusedSettlementReason.INSUFFICIENT_ITEMS,
                withAllExcluded.settlementReason,
            )

            // Focus session where user excludes remaining opponents via `×` falls back instead of
            // settling on Round 1.
            val fm = createFeatureModel(this)
            assertTrue(fm.openSession("albums", focusId))
            val r0 = requireNotNull(fm.session.value)
            val opps = r0.cluster.map { it.entryId }.filter { it != focusId }
            fm.submitCluster(
                ordering = listOf(listOf(focusId), listOf(opps.first())),
                excludedEntryIds = opps.drop(1).toSet(),
            )
            val r1 = requireNotNull(fm.session.value)
            assertNull(r1.settlement, "Manual x exclusions must fall back instead of settling")
            assertTrue(r1.cluster.size >= EpRankingEngine.MIN_K)
            assertTrue(r1.cluster.any { it.entryId in opps.drop(1) })
        }

    @Test
    fun `unfocused consecutive rounds from 4 and 5 compared plus 50 uncompared never settle`() =
        runTest {
            // Case 1: compared.len() == 4 + 50 uncompared at k = 5.
            val fourCompared = seedCalibratedAlbums(count = 4)
            seedBulkConsumedEntries(EntryKind.ALBUM, prefix = "unr4", count = 50)
            val fm = createFeatureModel(this)
            assertTrue(fm.openSession("albums", null))
            repeat(5) { round ->
                val cur = requireNotNull(fm.session.value) { "Settled prematurely at round $round" }
                assertTrue(cur.cluster.size in EpRankingEngine.MIN_K..5)
                fm.submitCluster(cur.cluster.map { listOf(it.entryId) })
            }
            assertNotNull(fm.session.value)

            // Case 2: compared.len() == 5 + 50 uncompared at k = 5 (fresh custom list).
            val colId = env.repository.catalog.createCustomList("Bootstrap 5", CollectionRole.LIST)
            val fiveIds =
                (1..5).map { idx ->
                    seedSingleEntry(EntryKind.BOOK, "Boot $idx", "2026-01-0${idx}T10:00:00Z").also {
                        env.repository.catalog.addCollectionEntry(colId, it)
                    }
                }
            val fiftyUncomp = seedBulkConsumedEntries(EntryKind.BOOK, prefix = "unr5", count = 50)
            for (id in fiftyUncomp) {
                env.repository.catalog.addCollectionEntry(colId, id)
            }
            env.repository.catalog.recordComparison(fiveIds.map(::listOf))
            assertTrue(fourCompared.size == 4)

            assertTrue(fm.openSession(colId, null))
            var introducedUncompared = false
            repeat(5) { round ->
                val cur = requireNotNull(fm.session.value) { "Settled prematurely at round $round" }
                assertTrue(cur.cluster.size in EpRankingEngine.MIN_K..5)
                if (cur.cluster.any { it.entryId in fiftyUncomp }) {
                    introducedUncompared = true
                }
                fm.submitCluster(cur.cluster.map { listOf(it.entryId) })
            }
            assertNotNull(fm.session.value)
            assertTrue(introducedUncompared)
        }

    @Test
    fun `openSession canonicalizes merged focusEntryId so sessionFacedIds excludes focus`() =
        runTest {
            val albums = seedCalibratedAlbums(count = 5)
            val canonFocus = albums.first()
            val aliasId = "merged-focus-alias"
            env.database.inWriteTx {
                env.database
                    .dao()
                    .upsertEntry(
                        EntryEntity(
                            id = aliasId,
                            kind = EntryKind.ALBUM.wireValue,
                            title = "Duplicate Focus",
                            mergedIntoId = canonFocus,
                            createdAt = "2026-12-26T10:00:00Z",
                            updatedAt = "2026-12-26T10:00:00Z",
                        )
                    )
            }
            val fm = createFeatureModel(this)
            assertTrue(fm.openSession("albums", aliasId))
            val session0 = requireNotNull(fm.session.value)
            assertEquals(canonFocus, session0.focusEntryId)

            fm.submitCluster(session0.cluster.map { listOf(it.entryId) })
            val session1 = requireNotNull(fm.session.value)
            assertFalse(canonFocus in session1.sessionFacedIds())
        }

    private fun createFeatureModel(
        scope: TestScope,
        onMessage: (String) -> Unit = {},
    ): RankSessionFeatureModel =
        RankSessionFeatureModel(
            scope = scope,
            catalog = env.repository.catalog,
            settingsRepository = env.settings,
            onShowStatusMessage = onMessage,
        )

    private suspend fun seedCalibratedAlbums(count: Int): List<String> {
        val ids = seedBulkConsumedEntries(EntryKind.ALBUM, prefix = "cal-alb", count = count)
        calibrateLadder(ids)
        return ids
    }

    private suspend fun calibrateLadder(ids: List<String>) {
        for (start in 0 until ids.size - 1 step 2) {
            val end = minOf(start + 5, ids.size)
            if (end - start >= 2) {
                env.repository.catalog.recordComparison(ids.subList(start, end).map(::listOf))
            }
        }
        val stride = maxOf(1, ids.size / 5)
        val anchors = (0 until ids.size step stride).take(5).map { ids[it] }
        if (anchors.size >= 2) {
            env.repository.catalog.recordComparison(anchors.map(::listOf))
        }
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
