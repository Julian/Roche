@file:Suppress("MagicNumber")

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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EpParallelAndComponentCacheTest {
    @Test
    fun `parallel EP matches sequential EP on dense cyclic graph with upsets and ties`() {
        val n = 60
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
        assertCombinedMatchesSequential("dense60", n, pairs, 1e-6)
        assertNotNull(
            EpGaussianMath.epPairwiseComponentParallel(n, pairs, EpRankingEngine.PRIOR_ALPHA, 100)
        )
    }

    @Test
    fun `parallel EP handles single edges heavy duplicates upsets width 64 and fallback`() {
        assertCombinedMatchesSequential("single_edge", 2, listOf(0 to 1), 1e-6)
        assertCombinedMatchesSequential("single_tie", 2, listOf(0 to 1, 1 to 0), 1e-6)

        val dup100 = List(100) { 0 to 1 }
        assertCombinedMatchesSequential("dup_100", 2, dup100, 2e-6)
        assertNotNull(
            EpGaussianMath.epPairwiseComponentParallel(2, dup100, EpRankingEngine.PRIOR_ALPHA, 100)
        )

        val dup1000 = List(1000) { 0 to 1 }
        assertCombinedMatchesSequential("dup_1000", 2, dup1000, 1e-6)

        val upsetChain = buildList {
            repeat(10) {
                for (i in 0 until 15) add(i to i + 1)
            }
            add(15 to 0)
        }
        assertCombinedMatchesSequential("upset_chain_16", 16, upsetChain, 1e-6)

        val width64Strict = ArrayList<Pair<Int, Int>>()
        val width64Tie = ArrayList<Pair<Int, Int>>()
        for (w in 0 until EpRankingEngine.MAX_COMPARISON_WIDTH) {
            for (l in w + 1 until EpRankingEngine.MAX_COMPARISON_WIDTH) {
                width64Strict.add(w to l)
                width64Tie.add(w to l)
                width64Tie.add(l to w)
            }
        }
        assertCombinedMatchesSequential(
            "width64_strict",
            EpRankingEngine.MAX_COMPARISON_WIDTH,
            width64Strict,
            1e-6,
        )
        assertCombinedMatchesSequential(
            "width64_tie",
            EpRankingEngine.MAX_COMPARISON_WIDTH,
            width64Tie,
            1e-6,
        )
    }

    @Test
    fun `cholesky workspace reuses cleanly after non-SPD failure`() {
        val ws = EpCholeskyWorkspace(2)
        val mean = DoubleArray(2)
        val cov = DoubleArray(4)

        // Non-SPD matrix: [[1, 2], [2, 1]]
        doubleArrayOf(1.0, 2.0, 2.0, 1.0).copyInto(ws.sys)
        assertFalse(ws.factorInvertAndSolve(cov, doubleArrayOf(1.0, 1.0), mean))

        // Valid SPD matrix: [[4, 1], [1, 3]]
        doubleArrayOf(4.0, 1.0, 1.0, 3.0).copyInto(ws.sys)
        assertTrue(ws.factorInvertAndSolve(cov, doubleArrayOf(5.0, 4.0), mean))
        assertTrue(abs(mean[0] - 1.0) < 1e-12)
        assertTrue(abs(mean[1] - 1.0) < 1e-12)
        assertTrue(abs(cov[0] - 3.0 / 11.0) < 1e-12)
        assertTrue(abs(cov[1] + 1.0 / 11.0) < 1e-12)
        assertTrue(abs(cov[3] - 4.0 / 11.0) < 1e-12)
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
                            cache.resolveGlobal(listOf(compA, compB), MergeRedirectIndex.EMPTY)
                        },
                        async {
                            cache.resolveGlobal(listOf(compA, compB), MergeRedirectIndex.EMPTY)
                        },
                    )
                    .awaitAll()
            assertEquals(2, cache.stats.componentSolves)
            assertEquals(results[0].scores, results[1].scores)

            // Touch compA so compB becomes least recently used, then insert compC (cap=2 evicts B).
            cache.resolveGlobal(listOf(compA), MergeRedirectIndex.EMPTY)
            assertEquals(2, cache.stats.componentSolves)
            cache.resolveGlobal(listOf(compA, compC), MergeRedirectIndex.EMPTY)
            assertEquals(3, cache.stats.componentSolves)

            // Updating B adds a new component solve while A remains cached.
            val updated =
                cache.resolveGlobal(listOf(compA, compB, compB2), MergeRedirectIndex.EMPTY)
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
                async(Dispatchers.IO) { cache.resolveGlobal(comparisons, MergeRedirectIndex.EMPTY) }
            assertTrue(enteredSolve.await(5, TimeUnit.SECONDS))

            val cancelledWaiter =
                launch(Dispatchers.IO) {
                    cache.resolveGlobal(comparisons, MergeRedirectIndex.EMPTY)
                }
            val activeWaiter =
                async(Dispatchers.IO) { cache.resolveGlobal(comparisons, MergeRedirectIndex.EMPTY) }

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

        val first = cache.resolveGlobal(listOf(comp), MergeRedirectIndex.EMPTY)
        assertEquals(1, cache.stats.componentSolves)
        assertEquals(EpRankingEngine.Score(), first.scores.getValue("x1"))
        assertEquals(EpRankingEngine.Score(), first.scores.getValue("x2"))

        // Changing scope key with an unrelated component must reuse the cached null result for x.
        val second = cache.resolveGlobal(listOf(comp, compExtra), MergeRedirectIndex.EMPTY)
        assertEquals(2, cache.stats.componentSolves)
        assertEquals(EpRankingEngine.Score(), second.scores.getValue("x1"))
    }

    private fun assertCombinedMatchesSequential(
        label: String,
        nItems: Int,
        pairs: List<Pair<Int, Int>>,
        tol: Double,
    ) {
        val combined =
            EpGaussianMath.epPairwiseComponent(nItems, pairs, EpRankingEngine.PRIOR_ALPHA, 100)
        val sequential =
            EpGaussianMath.epPairwiseComponentSequential(
                nItems,
                pairs,
                EpRankingEngine.PRIOR_ALPHA,
                100,
            )
        assertNotNull(combined, "$label: combined solver returned null")
        assertNotNull(sequential, "$label: sequential solver returned null")
        val (cMean, cVar) = combined!!
        val (sMean, sVar) = sequential!!
        for (i in 0 until nItems) {
            assertTrue(
                abs(cMean[i] - sMean[i]) <= tol,
                "$label item $i mean diverged: combined=${cMean[i]} sequential=${sMean[i]}",
            )
            assertTrue(
                abs(cVar[i] - sVar[i]) <= tol,
                "$label item $i var diverged: combined=${cVar[i]} sequential=${sVar[i]}",
            )
        }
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
