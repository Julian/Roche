@file:Suppress("MagicNumber", "TooManyFunctions")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DiaryDao
import com.grayvines.roche.data.local.EpComponentCacheEntity
import com.grayvines.roche.ranking.EpRankingEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

private const val INITIAL_COMPONENT_MAP_CAP = 32
private const val MAX_CONCURRENT_EP_WORKERS = 4
private const val OFFLOAD_MIN_MAX_N = 40
private const val OFFLOAD_CUBIC_WORK = 64_000L
private const val MILLIS_PER_SECOND = 1_000L

@JvmInline internal value class CachedComponentSolve(val scores: List<EpRankingEngine.Score>?)

/**
 * Per-component EP solve LRU, in-flight [CompletableDeferred] coalescer, bounded
 * [Dispatchers.Default] worker pool, and SQLite `ep_component_cache` bridge.
 *
 * The internal lock is held strictly for O(1) map operations—never across DB I/O or EP math.
 */
internal class EpComponentSolver(
    private val maxCachedComponents: Int = MAX_CACHED_EP_COMPONENTS,
    private val writeLock: DbWriteLock? = null,
    private val solveComponentFn: (EpRankingEngine.EpComponent) -> List<EpRankingEngine.Score>? =
        EpRankingEngine::solveEpComponent,
) {
    private sealed interface Claim {
        data class Hit(val solve: CachedComponentSolve) : Claim

        data class Leader(val deferred: CompletableDeferred<CachedComponentSolve>) : Claim

        data class Wait(val deferred: CompletableDeferred<CachedComponentSolve>) : Claim
    }

    private data class ClaimedBatch(
        val resolved: MutableList<Pair<IndexedEpComponent, CachedComponentSolve>>,
        val leaders: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>,
        val waiters: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>,
    )

    private data class PersistedSplit(
        val toSolve: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>,
        val staleTouches: List<ByteArray>,
    )

    private val lock = Any()
    private val componentCache =
        object :
            LinkedHashMap<ComponentDigest, CachedComponentSolve>(
                INITIAL_COMPONENT_MAP_CAP,
                0.75f,
                true,
            ) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<ComponentDigest, CachedComponentSolve>?
            ): Boolean = size > maxCachedComponents
        }
    private val inFlight = HashMap<ComponentDigest, CompletableDeferred<CachedComponentSolve>>()
    private val solveSemaphore = Semaphore(MAX_CONCURRENT_EP_WORKERS)
    private var solveCount: Int = 0

    val componentSolves: Int
        get() = synchronized(lock) { solveCount }

    suspend fun resolveComponents(
        requested: List<IndexedEpComponent>,
        dao: DiaryDao?,
        persistToSqlite: Boolean,
    ): List<Pair<IndexedEpComponent, CachedComponentSolve>> {
        val pending = ArrayList(requested)
        val resolved = ArrayList<Pair<IndexedEpComponent, CachedComponentSolve>>(requested.size)
        while (pending.isNotEmpty()) {
            val batch = claimBatch(pending)
            pending.clear()
            resolved.addAll(batch.resolved)
            if (batch.leaders.isNotEmpty()) {
                resolveLeaderBatch(batch.leaders, dao, persistToSqlite, resolved)
            }
            awaitWaiters(batch.waiters, resolved, pending)
        }
        return resolved
    }

    private fun claimBatch(requested: List<IndexedEpComponent>): ClaimedBatch {
        val resolved = ArrayList<Pair<IndexedEpComponent, CachedComponentSolve>>()
        val leaders =
            ArrayList<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>()
        val waiters =
            ArrayList<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>()
        synchronized(lock) {
            for (indexed in requested) {
                when (val claim = claimSingleLocked(indexed.digest)) {
                    is Claim.Hit -> resolved.add(indexed to claim.solve)
                    is Claim.Leader -> leaders.add(indexed to claim.deferred)
                    is Claim.Wait -> waiters.add(indexed to claim.deferred)
                }
            }
        }
        return ClaimedBatch(resolved, leaders, waiters)
    }

    private fun claimSingleLocked(digest: ComponentDigest): Claim {
        val hit = componentCache[digest]
        if (hit != null) return Claim.Hit(hit)
        val existing = inFlight[digest]
        if (existing != null) return Claim.Wait(existing)
        val deferred = CompletableDeferred<CachedComponentSolve>()
        inFlight[digest] = deferred
        return Claim.Leader(deferred)
    }

    private fun publishSolve(
        digest: ComponentDigest,
        deferred: CompletableDeferred<CachedComponentSolve>,
        solve: CachedComponentSolve,
    ) {
        synchronized(lock) {
            componentCache[digest] = solve
            inFlight.remove(digest, deferred)
        }
        deferred.complete(solve)
    }

    private fun abortUncompleted(
        leaders: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>
    ) {
        val uncompleted = ArrayList<CompletableDeferred<CachedComponentSolve>>()
        synchronized(lock) {
            for ((indexed, deferred) in leaders) {
                if (!deferred.isCompleted) {
                    inFlight.remove(indexed.digest, deferred)
                    uncompleted.add(deferred)
                }
            }
        }
        for (deferred in uncompleted) {
            deferred.cancel()
        }
    }

    private suspend fun awaitWaiters(
        waiters: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>,
        resolvedOut: MutableList<Pair<IndexedEpComponent, CachedComponentSolve>>,
        retryOut: MutableList<IndexedEpComponent>,
    ) {
        for ((indexed, deferred) in waiters) {
            val awaited =
                try {
                    deferred.await()
                } catch (_: CancellationException) {
                    // Rethrow immediately if the waiter itself was cancelled (avoiding a spin
                    // loop);
                    // only re-enqueue if the leader's deferred was cancelled while waiter is
                    // active.
                    currentCoroutineContext().ensureActive()
                    null
                }
            if (awaited != null) {
                resolvedOut.add(indexed to awaited)
            } else {
                retryOut.add(indexed)
            }
        }
    }

    private suspend fun resolveLeaderBatch(
        leaders: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>,
        dao: DiaryDao?,
        persistToSqlite: Boolean,
        resolvedOut: MutableList<Pair<IndexedEpComponent, CachedComponentSolve>>,
    ) {
        val nowSec = System.currentTimeMillis() / MILLIS_PER_SECOND
        try {
            val split = hydratePersistedHits(leaders, dao, nowSec, resolvedOut)
            if (dao != null && persistToSqlite && split.staleTouches.isNotEmpty()) {
                touchPersistedComponents(dao, split.staleTouches, nowSec, writeLock)
            }
            if (split.toSolve.isNotEmpty()) {
                solveAndPersistMisses(split.toSolve, dao, persistToSqlite, nowSec, resolvedOut)
            }
        } finally {
            abortUncompleted(leaders)
        }
    }

    private suspend fun hydratePersistedHits(
        leaders: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>,
        dao: DiaryDao?,
        nowSec: Long,
        resolvedOut: MutableList<Pair<IndexedEpComponent, CachedComponentSolve>>,
    ): PersistedSplit {
        val persisted =
            if (dao != null) {
                loadPersistedComponentScores(dao, leaders.map { it.first.digest })
            } else {
                emptyMap()
            }
        val toSolve =
            ArrayList<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>()
        val staleTouches = ArrayList<ByteArray>()
        for ((indexed, deferred) in leaders) {
            val hit = persisted[indexed.digest]
            val decoded = hit?.let {
                decodeComponentScores(it.scoresBlob, it.itemCount, indexed.component.items.size)
            }
            if (decoded != null) {
                if (nowSec - hit.updatedAt >= EP_CACHE_TOUCH_INTERVAL_SECS) {
                    staleTouches.add(indexed.digest.bytes)
                }
                val solve = CachedComponentSolve(decoded)
                publishSolve(indexed.digest, deferred, solve)
                resolvedOut.add(indexed to solve)
            } else {
                toSolve.add(indexed to deferred)
            }
        }
        return PersistedSplit(toSolve, staleTouches)
    }

    @Suppress("LongParameterList")
    private suspend fun solveAndPersistMisses(
        misses: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>,
        dao: DiaryDao?,
        persistToSqlite: Boolean,
        nowSec: Long,
        resolvedOut: MutableList<Pair<IndexedEpComponent, CachedComponentSolve>>,
    ) {
        val solved = solveLeaderMisses(misses)
        val toPersist = ArrayList<EpComponentCacheEntity>(solved.size)
        for ((indexed, solve) in solved) {
            resolvedOut.add(indexed to solve)
            val compScores = solve.scores
            if (compScores != null) {
                toPersist.add(
                    EpComponentCacheEntity(
                        digest = indexed.digest.bytes,
                        itemCount = indexed.component.items.size,
                        scoresBlob = encodeComponentScores(compScores),
                        updatedAt = nowSec,
                    )
                )
            }
        }
        if (dao != null && persistToSqlite && toPersist.isNotEmpty()) {
            persistSolvedComponents(dao, toPersist, MAX_PERSISTED_EP_COMPONENTS, writeLock)
        }
    }

    private suspend fun solveLeaderMisses(
        misses: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>
    ): List<Pair<IndexedEpComponent, CachedComponentSolve>> {
        solveSemaphore.acquire()
        if (!shouldOffload(misses)) {
            return try {
                solveBucket(misses)
            } finally {
                solveSemaphore.release()
            }
        }
        val desiredWorkers =
            minOf(
                Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
                MAX_CONCURRENT_EP_WORKERS,
                misses.size,
            )
        var permits = 1
        while (permits < desiredWorkers && solveSemaphore.tryAcquire()) {
            permits += 1
        }
        return try {
            val buckets = partitionBuckets(misses, permits)
            withContext(Dispatchers.Default) {
                coroutineScope {
                    buckets
                        .filter { it.isNotEmpty() }
                        .map { bucket -> async { solveBucket(bucket) } }
                        .awaitAll()
                        .flatten()
                }
            }
        } finally {
            repeat(permits) { solveSemaphore.release() }
        }
    }

    private suspend fun solveBucket(
        bucket: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>
    ): List<Pair<IndexedEpComponent, CachedComponentSolve>> = bucket.map { (indexed, deferred) ->
        currentCoroutineContext().ensureActive()
        synchronized(lock) { solveCount += 1 }
        val solve = CachedComponentSolve(solveComponentFn(indexed.component))
        publishSolve(indexed.digest, deferred, solve)
        indexed to solve
    }

    private fun shouldOffload(
        misses: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>
    ): Boolean {
        var maxN = 0
        var totalWork = 0L
        for ((indexed, _) in misses) {
            val n = indexed.component.items.size
            if (n > maxN) maxN = n
            val nLong = n.toLong()
            totalWork += nLong * nLong * nLong + indexed.component.pairs.size.toLong()
        }
        return maxN >= OFFLOAD_MIN_MAX_N || totalWork >= OFFLOAD_CUBIC_WORK
    }

    private fun partitionBuckets(
        misses: List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>,
        workerCount: Int,
    ): List<List<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>> {
        val ranked =
            misses
                .mapIndexed { idx, pair ->
                    val n = pair.first.component.items.size.toLong()
                    val work = n * n * n + pair.first.component.pairs.size.toLong()
                    Triple(idx, work, pair)
                }
                .sortedWith(
                    compareByDescending<Triple<Int, Long, *>> { it.second }.thenBy { it.first }
                )
        val buckets =
            List(workerCount) {
                ArrayList<Pair<IndexedEpComponent, CompletableDeferred<CachedComponentSolve>>>()
            }
        val loads = LongArray(workerCount)
        for ((_, work, item) in ranked) {
            var target = 0
            for (i in 1 until workerCount) {
                if (loads[i] < loads[target]) target = i
            }
            loads[target] += work
            buckets[target].add(item)
        }
        return buckets
    }
}
