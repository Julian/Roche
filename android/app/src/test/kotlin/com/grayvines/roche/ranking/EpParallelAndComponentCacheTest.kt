package com.grayvines.roche.ranking

import com.grayvines.roche.data.catalog.EP_CACHE_BLOB_VERSION
import com.grayvines.roche.data.catalog.EpScoreCache
import com.grayvines.roche.data.catalog.computeComponentDigest
import com.grayvines.roche.data.catalog.decodeComponentScores
import com.grayvines.roche.data.catalog.encodeComponentScores
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EpParallelAndComponentCacheTest {
    @Test
    fun `FFI EP solver converges cleanly on dense cyclic graph with upsets and ties`() {
        val n = 60
        val items = List(n) { idx -> "item_%02d".format(idx) }
        val pairs = ArrayList<Pair<Int, Int>>()
        var state = 0x5EED_CAFE_BABE_1234L
        repeat(450) {
            state = state * 6_364_136_223_846_793_005L + 1L
            val a = ((state ushr 32) % n.toLong()).toInt()
            state = state * 6_364_136_223_846_793_005L + 1L
            val b = ((state ushr 32) % n.toLong()).toInt()
            if (a != b) {
                val upset = state and 0xFL == 0L
                val tie = state and 0x1FL == 1L
                val (w, l) = if ((a < b) xor upset) a to b else b to a
                pairs.add(w to l)
                if (tie) pairs.add(l to w)
            }
        }
        val solved =
            assertNotNullAndValid(
                label = "dense60",
                component = EpRankingEngine.EpComponent(items = items, pairs = pairs),
            )
        // Top ground-truth items outrank bottom ground-truth items despite ~6% upsets.
        assertTrue(solved.first().mean > solved.last().mean)
    }

    @Test
    fun `FFI EP solver handles single edges heavy duplicates upsets width 64 and fallback`() {
        val singleEdge =
            assertNotNullAndValid(
                "single_edge",
                EpRankingEngine.EpComponent(listOf("a", "b"), listOf(0 to 1)),
            )
        assertTrue(singleEdge[0].mean > singleEdge[1].mean)

        val singleTie =
            assertNotNullAndValid(
                "single_tie",
                EpRankingEngine.EpComponent(listOf("a", "b"), listOf(0 to 1, 1 to 0)),
            )
        assertEquals(0.0, singleTie[0].mean, 1e-12)
        assertEquals(0.0, singleTie[1].mean, 1e-12)

        val dup100 =
            assertNotNullAndValid(
                "dup_100",
                EpRankingEngine.EpComponent(listOf("a", "b"), List(100) { 0 to 1 }),
            )
        assertTrue(dup100[0].mean > dup100[1].mean)

        // Extreme multiplicity exercises Rust's parallel-to-sequential EP fallback cleanly.
        val dup1000 =
            assertNotNullAndValid(
                "dup_1000",
                EpRankingEngine.EpComponent(listOf("a", "b"), List(1000) { 0 to 1 }),
            )
        assertTrue(dup1000[0].mean > dup1000[1].mean)

        val upsetChain = buildList {
            repeat(10) {
                for (i in 0 until 15) add(i to i + 1)
            }
            add(15 to 0)
        }
        val upsetSolved =
            assertNotNullAndValid(
                "upset_chain_16",
                EpRankingEngine.EpComponent(List(16) { "u$it" }, upsetChain),
            )
        assertTrue(upsetSolved[0].mean > upsetSolved[15].mean)

        val width64Items = List(EpRankingEngine.MAX_COMPARISON_WIDTH) { "w%02d".format(it) }
        val width64Strict = ArrayList<Pair<Int, Int>>()
        val width64Tie = ArrayList<Pair<Int, Int>>()
        for (w in 0 until EpRankingEngine.MAX_COMPARISON_WIDTH) {
            for (l in w + 1 until EpRankingEngine.MAX_COMPARISON_WIDTH) {
                width64Strict.add(w to l)
                width64Tie.add(w to l)
                width64Tie.add(l to w)
            }
        }
        val strictSolved =
            assertNotNullAndValid(
                "width64_strict",
                EpRankingEngine.EpComponent(width64Items, width64Strict),
            )
        assertTrue(strictSolved.first().mean > strictSolved.last().mean)
        val tieSolved =
            assertNotNullAndValid(
                "width64_tie",
                EpRankingEngine.EpComponent(width64Items, width64Tie),
            )
        assertTrue(tieSolved.all { abs(it.mean) <= 1e-12 })
    }

    @Test
    fun `FFI facade handles invalid components, bounds, error messages, and seeded selection`() {
        assertNull(
            EpRankingEngine.solveEpComponent(EpRankingEngine.EpComponent(emptyList(), emptyList()))
        )
        assertNull(
            EpRankingEngine.solveEpComponent(
                EpRankingEngine.EpComponent(listOf("a", "b"), emptyList())
            )
        )
        assertNull(
            EpRankingEngine.solveEpComponent(
                EpRankingEngine.EpComponent(listOf("a", "b"), listOf(-1 to 1))
            )
        )
        assertNull(
            EpRankingEngine.solveEpComponent(
                EpRankingEngine.EpComponent(listOf("a", "b"), listOf(0 to 2))
            )
        )
        assertNull(
            EpRankingEngine.solveEpComponent(
                EpRankingEngine.EpComponent(listOf("a", "b"), listOf(0 to 0))
            )
        )

        val err =
            EpRankingEngine.validateOrdering(listOf(listOf("a"), listOf("a"))).exceptionOrNull()
        assertNotNull(err)
        assertTrue(err is IllegalArgumentException)
        assertTrue(err?.message?.contains("repeat entry ID 'a'") == true)

        assertEquals('D', EpRankingEngine.tierLabel(0))
        assertEquals('S', EpRankingEngine.tierLabel(4))
        assertEquals('S', EpRankingEngine.tierLabel(99))
        assertEquals('S', EpRankingEngine.tierLabel(-1))
        assertEquals(emptyMap<String, Int>(), EpRankingEngine.rescaleToQuantiles(emptyMap(), 5))
        assertEquals(
            emptyMap<String, Int>(),
            EpRankingEngine.rescaleToQuantiles(mapOf("a" to EpRankingEngine.Score()), 0),
        )

        val scores =
            mapOf(
                "a" to EpRankingEngine.Score(mean = 0.2, variance = 0.5),
                "b" to EpRankingEngine.Score(mean = 0.1, variance = 0.5),
                "c" to EpRankingEngine.Score(mean = 0.0, variance = 0.5),
            )
        val first =
            EpRankingEngine.selectClusterPrioritized(
                scores = scores,
                itemIds = listOf("a", "b", "c"),
                maxK = 2,
                forceRandomSeed = true,
                random = Random(99),
            )
        val second =
            EpRankingEngine.selectClusterPrioritized(
                scores = scores,
                itemIds = listOf("a", "b", "c"),
                maxK = 2,
                forceRandomSeed = true,
                random = Random(99),
            )
        assertEquals(first, second)
    }

    @Test
    fun `component digest matches Rust cross-platform golden SHA-256 vector`() {
        val comp =
            EpRankingEngine.EpComponent(
                items = listOf("entry-a", "entry-b", "entry-c"),
                pairs = listOf(0 to 1, 1 to 2, 0 to 2),
            )
        assertEquals(
            "dd07aebc18b0e00b8a99c5b049b5c8c5c9fb7b94dfab9e5fb31bdb03041848d4",
            computeComponentDigest(comp).toHexString(),
        )
    }

    @Test
    fun `component score blob decoder rejects corrupt truncated and non-finite inputs`() {
        val scores =
            listOf(
                EpRankingEngine.Score(mean = 1.25, variance = 0.5),
                EpRankingEngine.Score(mean = -0.75, variance = 0.25),
            )
        val blob = encodeComponentScores(scores)
        assertEquals(
            scores,
            decodeComponentScores(blob, storedItemCount = 2, expectedItemCount = 2),
        )

        assertNull(decodeComponentScores(ByteArray(0), 2, 2))
        assertNull(decodeComponentScores(byteArrayOf(EP_CACHE_BLOB_VERSION, 0), 2, 2))
        assertNull(
            decodeComponentScores(byteArrayOf((EP_CACHE_BLOB_VERSION + 1).toByte(), 1), 2, 2)
        )
        assertNull(decodeComponentScores(blob, 1, 2))
        assertNull(decodeComponentScores(blob, 2, 1))
        assertNull(decodeComponentScores(blob.copyOf(blob.size - 1), 2, 2))
        assertNull(decodeComponentScores(blob + byteArrayOf(0), 2, 2))

        val nanBlob = encodeComponentScores(listOf(EpRankingEngine.Score(Double.NaN, 0.5)))
        assertNull(decodeComponentScores(nanBlob, 1, 1))
        val negVarBlob = encodeComponentScores(listOf(EpRankingEngine.Score(0.0, -0.1)))
        assertNull(decodeComponentScores(negVarBlob, 1, 1))
    }

    @Test
    fun `component cache reuses untouched components evicts LRU and coalesces concurrent callers`() =
        runTest {
            val cache = EpScoreCache(maxCachedComponents = 2)
            val compA = makeGlobalComp("c1", "2026-01-01T00:00:00Z", """[["a1"],["a2"]]""")
            val compB = makeGlobalComp("c2", "2026-01-02T00:00:00Z", """[["b1"],["b2"]]""")
            val compC = makeGlobalComp("c3", "2026-01-03T00:00:00Z", """[["c1"],["c2"]]""")
            val compB2 = makeGlobalComp("c4", "2026-01-04T00:00:00Z", """[["b2"],["b3"]]""")

            // Concurrent callers resolving the same cold comparisons coalesce to 2 solves total.
            val results =
                listOf(
                        async {
                            cache.resolveGlobalInternal(
                                listOf(compA, compB),
                                MergeRedirectIndex.EMPTY,
                            )
                        },
                        async {
                            cache.resolveGlobalInternal(
                                listOf(compA, compB),
                                MergeRedirectIndex.EMPTY,
                            )
                        },
                    )
                    .awaitAll()
            assertEquals(2, cache.stats.componentSolves)
            assertEquals(results[0].scores, results[1].scores)

            // Touch compA so compB becomes least recently used, then insert compC (cap=2 evicts B).
            cache.resolveGlobalInternal(listOf(compA), MergeRedirectIndex.EMPTY)
            assertEquals(2, cache.stats.componentSolves)
            cache.resolveGlobalInternal(listOf(compA, compC), MergeRedirectIndex.EMPTY)
            assertEquals(3, cache.stats.componentSolves)

            // Updating B adds a new component solve while A remains cached.
            val updated =
                cache.resolveGlobalInternal(listOf(compA, compB, compB2), MergeRedirectIndex.EMPTY)
            assertEquals(4, cache.stats.componentSolves)
            assertTrue(updated.scores.getValue("b1").mean > updated.scores.getValue("b3").mean)
        }

    @Test
    fun `waiter cancellation does not spin and concurrent waiter coalesces with active leader`() =
        runBlocking {
            val enteredSolve = CountDownLatch(1)
            val releaseSolve = CountDownLatch(1)
            val cache =
                EpScoreCache(
                    solveComponentFn = { component ->
                        enteredSolve.countDown()
                        assertTrue(releaseSolve.await(5, TimeUnit.SECONDS))
                        EpRankingEngine.solveEpComponent(component)
                    }
                )
            // Build a 45-node chain (>= OFFLOAD_MIN_MAX_N) so the solver dispatches to
            // Dispatchers.Default and genuinely suspends while waiters join Claim.Wait.
            val comparisons =
                (0 until 44).map { idx ->
                    makeGlobalComp(
                        id = "chain-$idx",
                        ts = "2026-01-01T00:00:${"%02d".format(idx)}Z",
                        orderingJson = """[["n_$idx"],["n_${idx + 1}"]]""",
                    )
                }

            val leader =
                async(Dispatchers.IO) {
                    cache.resolveGlobalInternal(comparisons, MergeRedirectIndex.EMPTY)
                }
            assertTrue(enteredSolve.await(5, TimeUnit.SECONDS))

            val cancelledWaiter =
                launch(Dispatchers.IO) {
                    cache.resolveGlobalInternal(comparisons, MergeRedirectIndex.EMPTY)
                }
            val activeWaiter =
                async(Dispatchers.IO) {
                    cache.resolveGlobalInternal(comparisons, MergeRedirectIndex.EMPTY)
                }

            // Allow both waiters to register on Claim.Wait, then cancel one waiter while leader
            // is still blocked. Must terminate promptly without spinning.
            Thread.sleep(50)
            cancelledWaiter.cancel(CancellationException("user switched tab"))
            withTimeout(2_000L) { cancelledWaiter.join() }
            assertTrue(cancelledWaiter.isCancelled)

            releaseSolve.countDown()
            val leaderResult = withTimeout(5_000L) { leader.await() }
            val waiterResult = withTimeout(5_000L) { activeWaiter.await() }
            assertEquals(1, cache.stats.componentSolves)
            assertEquals(leaderResult.scores, waiterResult.scores)
            assertTrue(
                leaderResult.scores.getValue("n_0").mean > leaderResult.scores.getValue("n_44").mean
            )
        }

    @Test
    fun `negative cache reuses null component solves in memory with prior fallback`() = runTest {
        val cache = EpScoreCache(solveComponentFn = { null })
        val comp = makeGlobalComp("c-null", "2026-01-01T00:00:00Z", """[["x1"],["x2"]]""")
        val compExtra = makeGlobalComp("c-extra", "2026-01-02T00:00:00Z", """[["y1"],["y2"]]""")

        val first = cache.resolveGlobalInternal(listOf(comp), MergeRedirectIndex.EMPTY)
        assertEquals(1, cache.stats.componentSolves)
        assertEquals(EpRankingEngine.Score(), first.scores.getValue("x1"))
        assertEquals(EpRankingEngine.Score(), first.scores.getValue("x2"))

        // Changing scope key with an unrelated component must reuse the cached null result for x.
        val second = cache.resolveGlobalInternal(listOf(comp, compExtra), MergeRedirectIndex.EMPTY)
        assertEquals(2, cache.stats.componentSolves)
        assertEquals(EpRankingEngine.Score(), second.scores.getValue("x1"))
    }

    private fun assertNotNullAndValid(
        label: String,
        component: EpRankingEngine.EpComponent,
    ): List<EpRankingEngine.Score> {
        val solved = EpRankingEngine.solveEpComponent(component)
        assertNotNull(solved, "$label: FFI EP solver returned null")
        val scores = solved!!
        assertEquals(component.items.size, scores.size, "$label: score count mismatch")
        for ((idx, score) in scores.withIndex()) {
            assertTrue(
                score.mean.isFinite() && score.variance.isFinite() && score.variance >= 0.0,
                "$label item $idx produced non-finite or negative variance: $score",
            )
        }
        return scores
    }

    private fun makeGlobalComp(id: String, ts: String, orderingJson: String): ComparisonEntity =
        ComparisonEntity(
            id = id,
            ts = ts,
            scopeCollectionId = null,
            orderingJson = orderingJson,
            createdAt = ts,
            hlc = id,
        )
}
