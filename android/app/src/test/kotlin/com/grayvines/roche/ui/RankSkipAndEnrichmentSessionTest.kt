package com.grayvines.roche.ui

import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.RankCandidatePoolSnapshot
import com.grayvines.roche.data.catalog.UpdateCatalogEntryInput
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ranking.EpRankingEngine
import com.grayvines.roche.ranking.RankBoardState
import com.grayvines.roche.ui.catalog.shouldAutoEnrichForRanking
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.ranking.RankSessionMetadataEnricher
import com.grayvines.roche.ui.ranking.RankUnblockedClusterFallback
import com.grayvines.roche.ui.ranking.UnblockedClusterRequest
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class RankSkipAndEnrichmentSessionTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(tempDir, "rank_skip_enrich_session.preferences_pb").also {
                    envOrNull = it
                }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `skipping pairs in general mode never re-shows them across skips and submits`() = runTest {
        seedEntries(EntryKind.ARTIST, count = 6, prefix = "Artist")
        env.settings.update { it.copy(rankClusterSize = 2) }
        val fm = createFeatureModel(this)

        assertTrue(fm.openSession("artists", null))
        val skippedPairs = LinkedHashSet<Set<String>>()

        // Skip 3 pairs in a row, then submit, then alternate skips and submits.
        repeat(3) {
            val cur = requireNotNull(fm.session.value)
            val pair = cur.cluster.map { it.entryId }.toSet()
            assertEquals(2, pair.size)
            assertFalse(pair in skippedPairs, "Pair $pair reappeared before skip")
            skippedPairs.add(pair)
            fm.skipCluster()
        }

        for (step in 0 until 4) {
            val cur = fm.session.value ?: break
            val pair = cur.cluster.map { it.entryId }.toSet()
            assertEquals(2, pair.size)
            assertFalse(
                pair in skippedPairs,
                "Previously skipped pair $pair reappeared at step $step",
            )
            if (step % 2 == 0) {
                fm.submitCluster(cur.cluster.map { listOf(it.entryId) })
            } else {
                skippedPairs.add(pair)
                fm.skipCluster()
            }
        }
        val finalSession = fm.session.value
        if (finalSession != null) {
            val finalPair = finalSession.cluster.map { it.entryId }.toSet()
            assertFalse(finalPair in skippedPairs)
        }
    }

    @Test
    fun `skipping a pair in focused mode never re-shows it after submitting another pair`() =
        runTest {
            val ids = seedEntries(EntryKind.ALBUM, count = 10, prefix = "Album")
            val calibrated = ids.drop(1)
            for (start in 0 until calibrated.size - 1 step 2) {
                val end = minOf(start + 5, calibrated.size)
                if (end - start >= 2) {
                    env.repository.catalog.recordComparison(
                        calibrated.subList(start, end).map(::listOf)
                    )
                }
            }
            val focusId = ids.first()
            env.settings.update { it.copy(rankClusterSize = 2) }
            val fm = createFeatureModel(this)

            assertTrue(fm.openSession("albums", focusId))
            val skippedPairs = LinkedHashSet<Set<String>>()

            val round0Pair = requireNotNull(fm.session.value).cluster.map { it.entryId }.toSet()
            assertEquals(2, round0Pair.size)
            assertTrue(focusId in round0Pair)
            skippedPairs.add(round0Pair)

            fm.skipCluster()
            val afterSkip0 = requireNotNull(fm.session.value)
            val pairToSubmit = afterSkip0.cluster.map { it.entryId }.toSet()
            assertFalse(pairToSubmit in skippedPairs)

            // Submit the alternate pair and verify round 1 does NOT re-deal the skipped pair.
            fm.submitCluster(afterSkip0.cluster.map { listOf(it.entryId) })
            val round1 = requireNotNull(fm.session.value)
            val round1Pair = round1.cluster.map { it.entryId }.toSet()
            assertFalse(
                round1Pair in skippedPairs,
                "Skipped pair $round0Pair reappeared right after submit!",
            )

            // Skip round 1's pair too, then submit the next pair, then check round 2.
            skippedPairs.add(round1Pair)
            fm.skipCluster()
            val afterSkip1 = requireNotNull(fm.session.value)
            assertFalse(afterSkip1.cluster.map { it.entryId }.toSet() in skippedPairs)
            fm.submitCluster(afterSkip1.cluster.map { listOf(it.entryId) })

            val round2 = fm.session.value
            if (round2 != null && round2.cluster.isNotEmpty()) {
                val round2Pair = round2.cluster.map { it.entryId }.toSet()
                assertFalse(round2Pair in skippedPairs)
            }
        }

    @Test
    fun `exhausting all pairs on 3-item list refuses to repeat and shows inline notice`() =
        runTest {
            seedEntries(EntryKind.MOVIE, count = 3, prefix = "Film")
            env.settings.update { it.copy(rankClusterSize = 2) }
            val fm = createFeatureModel(this)

            assertTrue(fm.openSession("movies", null))
            val seen =
                mutableListOf(requireNotNull(fm.session.value).cluster.map { it.entryId }.toSet())

            repeat(2) {
                fm.skipCluster()
                val cur = requireNotNull(fm.session.value)
                val pair = cur.cluster.map { it.entryId }.toSet()
                assertEquals(2, pair.size)
                assertFalse(pair in seen)
                assertNull(cur.inlineNotice)
                seen.add(pair)
            }
            assertEquals(3, seen.toSet().size)

            // All C(3, 2) = 3 pairs have been seen; next skip must NOT repeat a skipped pair.
            fm.skipCluster()
            val exhausted = requireNotNull(fm.session.value)
            assertEquals(2, exhausted.skipCount)
            assertEquals(seen.last(), exhausted.cluster.map { it.entryId }.toSet())
            assertNotNull(exhausted.inlineNotice)
        }

    @Test
    fun `ranking session enriches missing artist artwork and refreshes board in place`() = runTest {
        val ids = seedEntries(EntryKind.ARTIST, count = 2, prefix = "Artist")
        val enrichGate = CompletableDeferred<Unit>()
        val claimedHistory = mutableListOf<List<String>>()
        val enricher =
            object : RankSessionMetadataEnricher {
                override suspend fun claimNeedyEntryIds(entryIds: List<String>): List<String> {
                    claimedHistory.add(entryIds)
                    return entryIds
                }

                override suspend fun enrichClaimedEntries(entryIds: List<String>) {
                    enrichGate.await()
                    for (id in entryIds) {
                        env.repository.catalog.updateEntry(
                            entryId = id,
                            input =
                                UpdateCatalogEntryInput(
                                    thumbnailUrl = "https://example.com/art/$id.jpg",
                                    summary = "Acclaimed artist bio for $id",
                                ),
                        )
                    }
                }
            }
        val fm = createFeatureModel(this, metadataEnricher = enricher)
        assertTrue(fm.openSession("artists", null))
        advanceUntilIdle()

        val loadingSession = requireNotNull(fm.session.value)
        assertEquals(ids.toSet(), loadingSession.enrichingEntryIds)
        assertTrue(loadingSession.cluster.all { it.thumbnailUrl == null })

        // Simulate user reordering the board while enrichment is still in flight.
        val userBoard =
            RankBoardState.fromCandidates(loadingSession.cluster)
                .moveUp(loadingSession.cluster[1].entryId)
        val reorderedIds = userBoard.toOrderingGroups()

        enrichGate.complete(Unit)
        advanceUntilIdle()

        val enrichedSession =
            requireNotNull(fm.session.first { it != null && it.enrichingEntryIds.isEmpty() })
        assertTrue(enrichedSession.enrichingEntryIds.isEmpty())
        assertEquals(1, claimedHistory.size)
        assertTrue(
            enrichedSession.cluster.all {
                it.thumbnailUrl == "https://example.com/art/${it.entryId}.jpg" &&
                    it.summary == "Acclaimed artist bio for ${it.entryId}"
            }
        )

        // Refreshing the board in-place brings in artwork without resetting user order.
        val refreshedBoard = userBoard.refreshCandidates(enrichedSession.cluster)
        assertEquals(reorderedIds, refreshedBoard.toOrderingGroups())
        assertTrue(
            refreshedBoard.rows().all {
                it.candidate.thumbnailUrl?.startsWith("https://example.com/art/") == true
            }
        )
    }

    @Test
    fun `shouldAutoEnrichForRanking flags un-fetched artists and albums and skips complete ones`() {
        val bareArtist =
            CatalogEntryItem(
                id = "art-1",
                kind = EntryKind.ARTIST,
                title = "Miles Davis",
                creators = emptyList(),
                url = null,
                publishedAt = null,
                releaseYear = null,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
            )
        assertTrue(shouldAutoEnrichForRanking(bareArtist, hasBearerToken = true))
        assertFalse(shouldAutoEnrichForRanking(bareArtist, hasBearerToken = false))
        assertFalse(
            shouldAutoEnrichForRanking(
                bareArtist.copy(
                    thumbnailUrl = "https://example.com/miles.jpg",
                    summary = "Jazz trumpeter and composer.",
                ),
                hasBearerToken = true,
            )
        )

        val bareAlbum =
            CatalogEntryItem(
                id = "alb-1",
                kind = EntryKind.ALBUM,
                title = "Kind of Blue",
                creators = listOf("Miles Davis"),
                url = null,
                publishedAt = null,
                releaseYear = null,
                summary = null,
                thumbnailUrl = null,
                identifiers = emptyList(),
            )
        assertTrue(shouldAutoEnrichForRanking(bareAlbum, hasBearerToken = true))
        assertFalse(
            shouldAutoEnrichForRanking(
                bareAlbum.copy(
                    thumbnailUrl = "https://example.com/kob.jpg",
                    releaseYear = null,
                ),
                hasBearerToken = true,
            )
        )
    }

    @Test
    fun `deterministic fallback strictly enforces confusability at k=3 and scans past 64 seeds`() {
        val separatedScores =
            (0 until 80).associate { idx ->
                val id = "sep-$idx"
                id to EpRankingEngine.Score(mean = idx * 8.0, variance = 0.05)
            }
        val tiedIds = listOf("tie-a", "tie-b")
        val allScores =
            separatedScores +
                mapOf(
                    "tie-a" to EpRankingEngine.Score(mean = 1000.0, variance = 0.04),
                    "tie-b" to EpRankingEngine.Score(mean = 1000.01, variance = 0.04),
                )
        val snapshot =
            RankCandidatePoolSnapshot(
                resolvedFocusId = null,
                isPriorityScope = false,
                memberIds = separatedScores.keys.toList() + tiedIds,
                scores = allScores,
                orderings = emptyList(),
                recentUncomparedIds = emptyList(),
            )

        // At k=3 with requireMinConfusability=true, fallback must NOT sweep non-confusable items;
        // it must find the sole confusable pair past the first 64 separated items.
        val found =
            RankUnblockedClusterFallback.findUnblocked(
                UnblockedClusterRequest(
                    snapshot = snapshot,
                    desiredK = 3,
                    baseExcluded = emptySet(),
                    requireMinConfusability = true,
                )
            )
        assertNotNull(found)
        assertEquals(tiedIds.toSet(), found!!.orderedIds.toSet())

        // Once the sole confusable pair is skipped, strict fallback must return null (settle).
        val settled =
            RankUnblockedClusterFallback.findUnblocked(
                UnblockedClusterRequest(
                    snapshot = snapshot,
                    desiredK = 3,
                    baseExcluded = emptySet(),
                    skippedClusters = listOf(tiedIds.toSet()),
                    requireMinConfusability = true,
                )
            )
        assertNull(settled)
    }

    @Test
    fun `song ranking candidates inherit parent album cover artwork`() = runTest {
        val albumId =
            env.repository.catalog.logEntry(
                input =
                    UpsertCatalogEntryInput(
                        kind = EntryKind.ALBUM,
                        title = "In Rainbows",
                        creators = listOf("Radiohead"),
                        thumbnailUrl = "https://is1-ssl.mzstatic.com/in-rainbows.jpg",
                    ),
                status = ConsumptionStatus.CONSUMED,
            )
        for (idx in 1..3) {
            val songId =
                env.repository.catalog.logEntry(
                    input =
                        UpsertCatalogEntryInput(
                            kind = EntryKind.SONG,
                            title = "Track $idx",
                            creators = listOf("Radiohead"),
                        ),
                    status = ConsumptionStatus.CONSUMED,
                )
            env.database
                .dao()
                .upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = albumId,
                        entryId = songId,
                        position = idx.toDouble(),
                        addedAt = "2026-12-27T00:00:00Z",
                        hlc = "001798329600000-0000-test",
                    )
                )
        }
        val fm = createFeatureModel(this)
        assertTrue(fm.openSession("songs", null))
        val cluster = requireNotNull(fm.session.value).cluster
        assertTrue(cluster.size >= 2)
        assertTrue(
            cluster.all { it.thumbnailUrl == "https://is1-ssl.mzstatic.com/in-rainbows.jpg" }
        )
    }

    @Test
    fun `deterministic fallback stays fast on 600 tied uncompared items with skipped pairs`() {
        val ids = (0 until 600).map { idx -> "tied-%04d".format(idx) }
        val scores = ids.associateWith { EpRankingEngine.Score(mean = 0.0, variance = 1.0) }
        val snapshot =
            RankCandidatePoolSnapshot(
                memberIds = ids,
                scores = scores,
                orderings = emptyList(),
                isPriorityScope = false,
                resolvedFocusId = null,
                recentUncomparedIds = emptyList(),
            )
        val picked =
            RankUnblockedClusterFallback.findUnblocked(
                UnblockedClusterRequest(
                    snapshot = snapshot,
                    desiredK = 2,
                    baseExcluded = emptySet(),
                    skippedClusters = listOf(setOf("tied-0000", "tied-0001")),
                    judgedClusters = emptyList(),
                    allowJudgedFallback = false,
                    requireMinConfusability = true,
                )
            )
        assertNotNull(picked)
        assertEquals(2, picked!!.orderedIds.size)
        assertFalse(picked.orderedIds.toSet() == setOf("tied-0000", "tied-0001"))
    }

    private fun createFeatureModel(
        scope: TestScope,
        metadataEnricher: RankSessionMetadataEnricher? = null,
    ): RankSessionFeatureModel =
        RankSessionFeatureModel(
            scope = scope,
            catalog = env.repository.catalog,
            settingsRepository = env.settings,
            onShowStatusMessage = {},
            metadataEnricher = metadataEnricher,
        )

    private suspend fun seedEntries(
        kind: EntryKind,
        count: Int,
        prefix: String,
    ): List<String> =
        (1..count).map { idx ->
            env.repository.catalog.logEntry(
                input =
                    UpsertCatalogEntryInput(
                        kind = kind,
                        title = "$prefix $idx",
                        creators =
                            if (kind == EntryKind.ARTIST) emptyList() else listOf("Creator $idx"),
                    ),
                status = ConsumptionStatus.CONSUMED,
            )
        }
}
