package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.RocheDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val MULTI_PAGE_PULL_EMIT_INTERVAL_MS = 1_500L
private const val NANOS_PER_MILLI = 1_000_000L

internal fun monotonicMillis(): Long = System.nanoTime() / NANOS_PER_MILLI

class WorkspaceSnapshotStream
internal constructor(
    database: RocheDatabase,
    private val catalog: CatalogStore,
    private val syncManager: SyncManager,
    private val beforeSnapshotLoad: (suspend () -> Unit)? = null,
    private val multiPageEmitIntervalMs: Long = MULTI_PAGE_PULL_EMIT_INTERVAL_MS,
    private val clockMs: () -> Long = ::monotonicMillis,
) {
    private val dao = database.dao()
    private val entryCache = InboxEntryCache()

    init {
        require(catalog.writeLock === database.writeLock) {
            "CatalogStore must share database.writeLock"
        }
    }

    internal val unifiedSnapshotLoader =
        UnifiedSnapshotLoader(dao = dao, catalog = catalog, entryCache = entryCache)

    @Volatile
    internal var latestSnapshot: RepositorySnapshot? = null
        private set

    @OptIn(ExperimentalCoroutinesApi::class)
    val snapshot: Flow<RepositorySnapshot> =
        combine(
                dao.observeRepositoryStamp()
                    .onStart { catalog.ensureSystemSeeded() }
                    .distinctUntilChanged(),
                syncManager.activePeers,
                syncManager.isMultiPagePullActive,
            ) { stamp, activePeers, multiPagePullActive ->
                stamp to activePeers to multiPagePullActive
            }
            .throttleDuringMultiPagePull(
                intervalMs = multiPageEmitIntervalMs,
                clockMs = clockMs,
            )
            .distinctUntilChanged()
            .conflate()
            .mapLatest { (stamp, activePeers) ->
                beforeSnapshotLoad?.invoke()
                unifiedSnapshotLoader.loadSnapshot(activePeers, observedStamp = stamp).also { snap
                    ->
                    snap.visibleInboxUnreadCount
                    latestSnapshot = snap
                }
            }
            .flowOn(Dispatchers.Default)

    suspend fun prewarm(): RepositorySnapshot {
        syncManager.loadPersistedSyncStatus()
        return snapshot.first()
    }
}

private class PendingEmission<T>(val value: T)

private class MultiPageThrottleState<T>(
    private val intervalMs: Long,
    private val clockMs: () -> Long,
    private val scope: ProducerScope<T>,
) {
    private val mutex = Mutex()
    private var hasEmittedInitial = false
    private var lastEmitMs = 0L
    private var pending: PendingEmission<T>? = null
    @Volatile private var flushJob: Job? = null

    suspend fun onUpstream(value: T, multiPagePullActive: Boolean) {
        mutex.withLock {
            val elapsed = (clockMs() - lastEmitMs).coerceAtLeast(0L)
            val emitNow =
                !hasEmittedInitial ||
                    !multiPagePullActive ||
                    intervalMs <= 0L ||
                    elapsed >= intervalMs
            if (emitNow) {
                emitNowLocked(value)
            } else {
                pending = PendingEmission(value)
                scheduleFlushLocked(elapsed)
            }
        }
    }

    suspend fun flushRemaining() {
        mutex.withLock { pending?.let { emitNowLocked(it.value) } }
    }

    fun cancelPendingFlush() {
        flushJob?.cancel()
    }

    private fun scheduleFlushLocked(elapsed: Long) {
        if (flushJob != null) return
        val delayMs = (intervalMs - elapsed).coerceAtLeast(1L)
        flushJob = scope.launch { flushAfterDelay(delayMs) }
    }

    private suspend fun flushAfterDelay(delayMs: Long) {
        delay(delayMs)
        mutex.withLock {
            flushJob = null
            pending?.let { emitNowLocked(it.value) }
        }
    }

    private suspend fun emitNowLocked(value: T) {
        hasEmittedInitial = true
        pending = null
        lastEmitMs = clockMs()
        flushJob?.cancel()
        flushJob = null
        scope.send(value)
    }
}

internal fun <T> Flow<Pair<T, Boolean>>.throttleDuringMultiPagePull(
    intervalMs: Long = MULTI_PAGE_PULL_EMIT_INTERVAL_MS,
    clockMs: () -> Long = ::monotonicMillis,
): Flow<T> = channelFlow {
    val state = MultiPageThrottleState(intervalMs = intervalMs, clockMs = clockMs, scope = this)
    try {
        collect { (value, multiPagePullActive) ->
            state.onUpstream(value, multiPagePullActive)
        }
        state.flushRemaining()
    } finally {
        state.cancelPendingFlush()
    }
}
