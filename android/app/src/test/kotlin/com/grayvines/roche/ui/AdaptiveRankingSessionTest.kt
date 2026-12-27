package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.ProvisionalFocusRank
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ui.ranking.ActiveRankSessionUiState
import com.grayvines.roche.ui.ranking.RankSessionAction
import com.grayvines.roche.ui.ranking.provisionalRankAccessibilityText
import com.grayvines.roche.ui.ranking.provisionalRankSummaryText
import com.grayvines.roche.ui.ranking.rankHeaderActionLabel
import com.grayvines.roche.ui.ranking.rankRoundKickerLabel
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class AdaptiveRankingSessionTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private var viewModelOrNull: MainViewModel? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "adaptive_ranking_session.preferences_pb").also {
                    envOrNull = it
                }

    private val viewModel: MainViewModel
        get() =
            viewModelOrNull
                ?: MainViewModel(repository = env.repository, settingsRepository = env.settings)
                    .also { viewModelOrNull = it }

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        viewModelOrNull?.let { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModelOrNull = null
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `focused session adapts rounds and settles among local peers on a calibrated list`() =
        runTest {
            val calibrated = seedCalibratedAlbumLadder(count = 20)
            val focusId = seedSingleAlbum("Focus Album", "2026-12-20T12:00:00Z")
            val targetPos = 7 // 0-indexed (expected 1-indexed rank ~8)
            val oracleRank = buildOracleRanks(calibrated, focusId, targetPos)

            val listsJob = collectInBackground(viewModel.listsState)
            viewModel.listsState.first { it.catalog.lists.any { list -> list.entryCount >= 21 } }

            viewModel.dispatch(MainAction.StartRankingSession("albums", focusId))
            val settled = runFocusedOracleToSettlement(focusId, oracleRank)
            val settlement = requireNotNull(settled.settlement)

            assertEquals(focusId, settlement.entryId)
            assertTrue(
                settled.roundIndex in 3..8,
                "Expected adaptive settlement in 3..8 rounds, settled at round ${settled.roundIndex}",
            )
            assertTrue(
                settled.roundIndex < EpRankingEngine.focusedSafetyRoundCap(5),
                "Expected local settlement before hitting safety cap",
            )
            assertTrue(
                abs(settlement.rank - (targetPos + 1)) <= 3,
                "Expected rank near #${targetPos + 1}, got #${settlement.rank}",
            )
            listsJob.cancel()
        }

    @Test
    fun `focused round 1 never picks unranked albums when calibrated albums exist`() = runTest {
        val calibrated = seedCalibratedAlbumLadder(count = 12).toSet()
        val unranked =
            (1..20).map { idx ->
                seedSingleAlbum("Unranked $idx", "2026-12-01T00:00:%02dZ".format(idx))
            }
        val focusId = seedSingleAlbum("Brand New Album", "2026-12-21T12:00:00Z")

        val listsJob = collectInBackground(viewModel.listsState)
        viewModel.listsState.first {
            it.catalog.lists.any { list -> list.entryCount >= calibrated.size + unranked.size + 1 }
        }

        viewModel.dispatch(MainAction.StartRankingSession("albums", focusId))
        val session0 =
            requireNotNull(viewModel.rankSessionState.first { it?.cluster?.isNotEmpty() == true })

        assertEquals(5, session0.cluster.size)
        assertTrue(session0.cluster.any { it.entryId == focusId })
        val opponents = session0.cluster.map { it.entryId }.filter { it != focusId }
        assertTrue(
            opponents.all { it in calibrated },
            "Round 1 must only select calibrated opponents, got $opponents",
        )
        listsJob.cancel()
    }

    @Test
    fun `keep refining extends cap sets minRoundsBeforeSettle and undo restores state`() = runTest {
        val calibrated = seedCalibratedAlbumLadder(count = 20)
        val focusId = seedSingleAlbum("Refine Target", "2026-12-20T12:00:00Z")
        val oracleRank = buildOracleRanks(calibrated, focusId, targetPos = 10)

        val listsJob = collectInBackground(viewModel.listsState)
        viewModel.listsState.first { it.catalog.lists.any { list -> list.entryCount >= 21 } }

        viewModel.dispatch(MainAction.StartRankingSession("albums", focusId))
        val settled = runFocusedOracleToSettlement(focusId, oracleRank)
        val settledRound = settled.roundIndex
        val defaultCap = EpRankingEngine.focusedSafetyRoundCap(EpRankingEngine.MAX_K_DEFAULT)
        assertEquals(defaultCap, settled.roundCap)
        assertEquals(0, settled.minRoundsBeforeSettle)

        viewModel.dispatchRank(RankSessionAction.KeepRefining)
        val refined =
            requireNotNull(
                viewModel.rankSessionState.first { s ->
                    s != null && s.settlement == null && s.cluster.isNotEmpty()
                }
            )
        val expectedCap = settledRound + EpRankingEngine.FOCUSED_REFINE_EXTENSION_ROUNDS
        val expectedMinRounds = settledRound + EpRankingEngine.FOCUSED_REFINE_MIN_EXTRA_ROUNDS
        assertEquals(expectedCap, refined.roundCap)
        assertEquals(expectedMinRounds, refined.minRoundsBeforeSettle)
        assertTrue(refined.cluster.any { it.entryId == focusId })

        val nextOrdering =
            refined.cluster.sortedBy { oracleRank.getValue(it.entryId) }.map { listOf(it.entryId) }
        viewModel.dispatchRank(RankSessionAction.SubmitCluster(nextOrdering))
        val afterExtraRound =
            requireNotNull(viewModel.rankSessionState.first { it?.roundIndex == settledRound + 1 })
        assertNull(afterExtraRound.settlement)
        assertTrue(afterExtraRound.cluster.isNotEmpty())

        // Undo the refined round -> restores refined cap & minRoundsBeforeSettle.
        viewModel.dispatchRank(RankSessionAction.UndoLastRound)
        val afterFirstUndo =
            requireNotNull(viewModel.rankSessionState.first { it?.roundIndex == settledRound })
        assertEquals(expectedCap, afterFirstUndo.roundCap)
        assertEquals(expectedMinRounds, afterFirstUndo.minRoundsBeforeSettle)

        // Undo the pre-settlement round -> restores original default cap & 0 minRoundsBeforeSettle.
        viewModel.dispatchRank(RankSessionAction.UndoLastRound)
        val afterSecondUndo =
            requireNotNull(viewModel.rankSessionState.first { it?.roundIndex == settledRound - 1 })
        assertEquals(defaultCap, afterSecondUndo.roundCap)
        assertEquals(0, afterSecondUndo.minRoundsBeforeSettle)
        listsJob.cancel()
    }

    @Test
    fun `unfocused mixed list prioritizes calibrated items and introduces recent unranked without islands`() =
        runTest {
            val calibrated = seedCalibratedAlbumLadder(count = 16).toSet()
            val oldUnranked =
                (1..24).map { idx ->
                    seedSingleAlbum("Old Unranked $idx", "2024-01-%02dT10:00:00Z".format(idx))
                }
            val recentUnranked =
                (1..8).map { idx ->
                    seedSingleAlbum("Recent $idx", "2026-12-%02dT10:00:00Z".format(18 + idx))
                }
            val allUnranked = (oldUnranked + recentUnranked).toSet()

            val recentFromDao =
                env.database
                    .dao()
                    .getRecentConsumedEntryIdsByKind(EntryKind.ALBUM.wireValue, limit = 10)
            assertEquals(recentUnranked.reversed(), recentFromDao.take(8))

            // Rounds 0 and 1: pure calibrated refinement (0 unranked items).
            for (round in listOf(0, 1)) {
                val cluster =
                    env.repository.catalog.selectNextRankCluster(
                        collectionIdOrSlug = "albums",
                        roundIndex = round,
                        maxK = 5,
                    )
                assertTrue(cluster.size in EpRankingEngine.MIN_K..5)
                assertTrue(
                    cluster.all { it.entryId in calibrated },
                    "Round $round should contain only calibrated items, got ${cluster.map { it.entryId }}",
                )
            }

            // Backlog rounds (roundIndex % 3 == 2): exactly 1 unranked + 4 calibrated anchors,
            // strongly favoring the top-8 most recently consumed unranked items (~85% vs 25%
            // uniform).
            var recentHits = 0
            val trials = 24
            repeat(trials) {
                val cluster =
                    env.repository.catalog.selectNextRankCluster(
                        collectionIdOrSlug = "albums",
                        roundIndex = 2,
                        maxK = 5,
                    )
                assertEquals(5, cluster.size)
                val unrankedInCluster = cluster.filter { it.entryId in allUnranked }
                val calibratedInCluster = cluster.filter { it.entryId in calibrated }
                assertEquals(
                    1,
                    unrankedInCluster.size,
                    "Backlog round must introduce at most 1 unranked item to avoid islands",
                )
                assertEquals(4, calibratedInCluster.size)
                if (unrankedInCluster.single().entryId in recentUnranked) {
                    recentHits += 1
                }
            }
            assertTrue(
                recentHits >= 14,
                "Expected recent unranked bias on backlog rounds, got $recentHits/$trials",
            )

            // Unfocused skip on a backlog round uses forceRandomNext=true and jumps to calibrated.
            val skippedFromBacklog =
                env.repository.catalog.selectNextRankCluster(
                    collectionIdOrSlug = "albums",
                    roundIndex = 2,
                    forceRandomNext = true,
                    maxK = 5,
                )
            assertTrue(skippedFromBacklog.size in EpRankingEngine.MIN_K..5)
            assertTrue(skippedFromBacklog.all { it.entryId in calibrated })
        }

    @Test
    fun `large banded collection hydrates recently consumed unranked entries for backlog rounds`() =
        runTest {
            val catalog = env.repository.catalog
            catalog.ensureSystemSeeded()
            val dao = env.database.dao()

            val entries = ArrayList<EntryEntity>(518)
            val logs = ArrayList<ConsumptionLogEntity>(518)
            for (idx in 1..510) {
                val id = "old-book-%03d".format(idx)
                entries.add(
                    EntryEntity(
                        id = id,
                        kind = EntryKind.BOOK.wireValue,
                        title = "Old Book %03d".format(idx),
                        createdAt = "2024-01-01T00:00:00Z",
                        updatedAt = "2024-01-01T00:00:00Z",
                        hlc = "001700000000000-0000-test",
                    )
                )
                logs.add(
                    ConsumptionLogEntity(
                        id = "log-$id",
                        entryId = id,
                        ts = "2024-01-01T00:00:00Z",
                        status = "consumed",
                        createdAt = "2024-01-01T00:00:00Z",
                        hlc = "001700000000000-0000-test",
                    )
                )
            }
            val recentIds =
                (1..8).map { idx ->
                    val id = "recent-book-%02d".format(idx)
                    val ts = "2026-12-26T12:00:%02dZ".format(idx)
                    entries.add(
                        EntryEntity(
                            id = id,
                            kind = EntryKind.BOOK.wireValue,
                            title = "Recent Book $idx",
                            createdAt = ts,
                            updatedAt = ts,
                            hlc = "001798000000000-0000-test",
                        )
                    )
                    logs.add(
                        ConsumptionLogEntity(
                            id = "log-$id",
                            entryId = id,
                            ts = ts,
                            status = "consumed",
                            createdAt = ts,
                            hlc = "001798000000000-0000-test",
                        )
                    )
                    id
                }
            env.database.inWriteTx {
                dao.upsertEntries(entries)
                dao.upsertConsumptionLogs(logs)
            }

            // Calibrate 12 books so the banded list has a real main component.
            val calibratedIds = (1..12).map { "old-book-%03d".format(it) }
            for (start in 0 until calibratedIds.size - 1 step 2) {
                val end = minOf(start + 5, calibratedIds.size)
                if (end - start >= 2) {
                    catalog.recordComparison(calibratedIds.subList(start, end).map(::listOf))
                }
            }

            var recentSeen = 0
            repeat(15) {
                val cluster =
                    catalog.selectNextRankCluster(
                        collectionIdOrSlug = "books",
                        roundIndex = 2,
                        maxK = 5,
                    )
                assertEquals(5, cluster.size)
                if (cluster.any { it.entryId in recentIds }) {
                    recentSeen += 1
                }
            }
            assertTrue(
                recentSeen >= 5,
                "Expected recent unranked books to be hydrated on >500 banded list, saw $recentSeen/15",
            )
        }

    @Test
    fun `rank sheet header and kicker labels use Stop Placing and omit fixed round totals`() {
        val focusedRound0 =
            ActiveRankSessionUiState(
                collectionIdOrSlug = "albums",
                collectionTitle = "Albums",
                focusEntryId = "a1",
                roundIndex = 0,
                roundCap = 10,
            )
        val focusedRound2 = focusedRound0.copy(roundIndex = 2)
        val unfocusedRound2 = focusedRound2.copy(focusEntryId = null)

        assertEquals("Done", rankHeaderActionLabel(focusedRound0))
        assertEquals("Stop Placing", rankHeaderActionLabel(focusedRound2))
        assertEquals("Done", rankHeaderActionLabel(unfocusedRound2))

        val round0Label = rankRoundKickerLabel(focusedRound0)
        val round2Label = rankRoundKickerLabel(focusedRound2)
        assertEquals("Round 1", round0Label)
        assertEquals("Round 3", round2Label)
        assertFalse(round2Label.contains("of 5"))
        assertFalse(round2Label.contains("of 10"))

        assertEquals(
            "~#4 of 20",
            provisionalRankSummaryText(ProvisionalFocusRank(rank = 4, totalCount = 20, tier = 'A')),
        )
        val sparseProvisional =
            ProvisionalFocusRank(rank = 4, totalCount = 130, tier = 'A', comparedCount = 31)
        assertEquals("~#4 of 31 ranked", provisionalRankSummaryText(sparseProvisional))
        assertEquals(
            "Provisional rank about 4 of 31 ranked, Tier A",
            provisionalRankAccessibilityText(sparseProvisional),
        )
    }

    private suspend fun seedCalibratedAlbumLadder(count: Int): List<String> {
        val ids =
            (0 until count).map { idx ->
                seedSingleAlbum(
                    title = "Calibrated %02d".format(idx),
                    tsIso = "2025-01-%02dT12:00:00Z".format(idx % 28 + 1),
                )
            }
        for (start in 0 until ids.size - 1 step 2) {
            val end = minOf(start + 5, ids.size)
            if (end - start >= 2) {
                env.repository.catalog.recordComparison(ids.subList(start, end).map(::listOf))
            }
        }
        // Cross-ladder anchors give realistic score separation across the list.
        val strides = listOf(0, 4, 8, 12, 16)
        for (offset in 0..2) {
            val group = strides.mapNotNull { base -> ids.getOrNull(base + offset) }
            if (group.size >= 2) {
                env.repository.catalog.recordComparison(group.map(::listOf))
            }
        }
        return ids
    }

    private suspend fun seedSingleAlbum(title: String, tsIso: String): String {
        val id =
            env.repository.catalog.logEntry(
                input = UpsertCatalogEntryInput(kind = EntryKind.ALBUM, title = title),
                status = ConsumptionStatus.CONSUMED,
            )
        val log = env.database.dao().getConsumptionLogsForEntry(id).first()
        env.repository.catalog.updateConsumptionLog(logId = log.id, tsIso = tsIso)
        return id
    }

    private suspend fun buildOracleRanks(
        calibratedIds: List<String>,
        focusId: String,
        targetPos: Int,
    ): Map<String, Int> {
        val ranked = env.repository.catalog.loadCollectionPage("albums", limit = 100).entries
        val calibratedOrder = ranked.map { it.entry.id }.filter { it in calibratedIds }
        val result = LinkedHashMap<String, Int>(calibratedOrder.size + 1)
        calibratedOrder.forEachIndexed { idx, id ->
            result[id] = if (idx < targetPos) idx else idx + 1
        }
        result[focusId] = targetPos
        return result
    }

    private suspend fun runFocusedOracleToSettlement(
        focusId: String,
        oracleRank: Map<String, Int>,
    ): ActiveRankSessionUiState {
        var current =
            requireNotNull(
                viewModel.rankSessionState.first {
                    it != null && (it.cluster.isNotEmpty() || it.settlement != null)
                }
            )
        repeat(12) {
            if (current.settlement != null) return current
            val nextRound = current.roundIndex + 1
            val ordering =
                current.cluster
                    .sortedBy { oracleRank.getValue(it.entryId) }
                    .map { listOf(it.entryId) }
            viewModel.dispatchRank(RankSessionAction.SubmitCluster(ordering))
            current =
                requireNotNull(
                    viewModel.rankSessionState.first { s ->
                        s != null && s.roundIndex == nextRound
                    }
                )
        }
        assertNotNull(current.settlement, "Focused session for $focusId did not settle")
        return current
    }
}
