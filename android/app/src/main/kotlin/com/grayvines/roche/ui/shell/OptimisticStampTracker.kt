package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.KeyedMutexMap
import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.DomainStreams
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

internal class OptimisticStampTracker<T : Any>(
    private val host: MainViewModel,
    private val readOverlayMap: (TransientUiState) -> Map<String, T>,
    private val updateOverlayMap: (TransientUiState, Map<String, T>) -> TransientUiState,
) {
    private val stateLock = Any()
    private var nextOpId = 0L
    private val inFlightCounts = HashMap<String, Int>()
    private val latestTargets = HashMap<String, T>()
    private val latestOpIds = HashMap<String, Long>()
    private val requiredStamps = HashMap<String, ArchiveRevisionStamp>()
    private val entryLocks = KeyedMutexMap<String>()
    private val _inFlightTotal = MutableStateFlow(0)
    private val _finishTick = MutableStateFlow(0L)
    val finishTick: StateFlow<Long> = _finishTick

    fun begin(entryId: String, target: T? = null): Long =
        synchronized(stateLock) {
            nextOpId += 1L
            val id = nextOpId
            inFlightCounts[entryId] = (inFlightCounts[entryId] ?: 0) + 1
            if (target != null) {
                latestTargets[entryId] = target
            } else {
                latestTargets.remove(entryId)
            }
            latestOpIds[entryId] = id
            requiredStamps.remove(entryId)
            _inFlightTotal.update { it + 1 }
            id
        }

    suspend fun awaitInFlightSettled() {
        _inFlightTotal.first { it == 0 }
    }

    suspend fun <R> withEntryLock(entryId: String, block: suspend () -> R): R =
        entryLocks.withKeyLock(entryId) { block() }

    suspend fun <R> withEntryLockWithTarget(entryId: String, block: suspend (T?) -> R): R =
        entryLocks.withKeyLock(entryId) {
            val latest = synchronized(stateLock) { latestTargets[entryId] }
            block(latest)
        }

    fun isCurrentTarget(entryId: String, opId: Long): Boolean =
        synchronized(stateLock) { latestOpIds[entryId] == opId }

    fun hasPendingRequiredStamp(entryId: String): Boolean =
        synchronized(stateLock) { requiredStamps[entryId]?.isZero == false }

    fun finish(
        entryId: String,
        opId: Long,
        expectedValue: T,
        forceClear: Boolean = false,
        requiredStamp: ArchiveRevisionStamp = ArchiveRevisionStamp.ZERO,
    ) {
        val (remaining, wasLatestOp) =
            synchronized(stateLock) {
                val result = recordFinishStateLocked(entryId, opId, forceClear, requiredStamp)
                _inFlightTotal.update { (it - 1).coerceAtLeast(0) }
                result
            }
        if (remaining == 0) {
            if (forceClear && wasLatestOp) {
                clearValueIfIdle(entryId, expectedValue)
            } else {
                _finishTick.update { it + 1L }
                reconcile()
            }
        }
    }

    private fun recordFinishStateLocked(
        entryId: String,
        opId: Long,
        forceClear: Boolean,
        requiredStamp: ArchiveRevisionStamp,
    ): Pair<Int, Boolean> {
        val wasLatestOp = latestOpIds[entryId] == opId
        val next = ((inFlightCounts[entryId] ?: 1) - 1).coerceAtLeast(0)
        if (!forceClear && !requiredStamp.isZero) {
            val prev = requiredStamps[entryId]
            requiredStamps[entryId] = prev?.maxWith(requiredStamp) ?: requiredStamp
        }
        if (next == 0) {
            inFlightCounts.remove(entryId)
            latestTargets.remove(entryId)
            latestOpIds.remove(entryId)
            if (forceClear && wasLatestOp) {
                requiredStamps.remove(entryId)
            } else if (entryId !in requiredStamps) {
                requiredStamps[entryId] = ArchiveRevisionStamp.ZERO
            }
        } else {
            inFlightCounts[entryId] = next
        }
        return next to wasLatestOp
    }

    fun reconcile() {
        val removedStamps = HashMap<String, ArchiveRevisionStamp>()
        host.updateTransient { current ->
            removedStamps.clear()
            val currentOpt = readOverlayMap(current)
            if (currentOpt.isEmpty()) {
                current
            } else {
                collectSettledStamps(currentOpt.keys, removedStamps)
                if (removedStamps.isEmpty()) {
                    current
                } else {
                    updateOverlayMap(current, currentOpt - removedStamps.keys)
                }
            }
        }
        if (removedStamps.isNotEmpty()) {
            synchronized(stateLock) {
                for ((id, stamp) in removedStamps) {
                    requiredStamps.remove(id, stamp)
                }
            }
        }
    }

    private fun collectSettledStamps(
        keys: Set<String>,
        out: MutableMap<String, ArchiveRevisionStamp>,
    ) {
        val streams = host.repository.domainStreams
        synchronized(stateLock) {
            for (id in keys) {
                val required = requiredStamps[id]
                val settled =
                    inFlightCounts[id] ?: 0 == 0 &&
                        required != null &&
                        streams.areActiveArchiveSlicesHydratedAt(required)
                if (settled) {
                    out[id] = checkNotNull(required)
                }
            }
        }
    }

    private fun clearValueIfIdle(entryId: String, expectedValue: T) {
        host.updateTransient { current ->
            val canClear =
                synchronized(stateLock) {
                    inFlightCounts[entryId] ?: 0 == 0 &&
                        requiredStamps[entryId] == null &&
                        readOverlayMap(current)[entryId] == expectedValue
                }
            if (canClear) {
                updateOverlayMap(current, readOverlayMap(current) - entryId)
            } else {
                current
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun observeSettledOptimisticEntriesNarrow(
    transientState: StateFlow<TransientUiState>,
    domainStreams: DomainStreams,
    finishTick: StateFlow<Long>,
    hasOptimisticEntries: (TransientUiState) -> Boolean,
    onCheckSettlement: () -> Unit,
) {
    transientState
        .map(hasOptimisticEntries)
        .distinctUntilChanged()
        .flatMapLatest { hasOptimistic ->
            if (!hasOptimistic) {
                emptyFlow()
            } else {
                combine(domainStreams.hydrationRevision, finishTick) { hydration, tick ->
                    hydration to tick
                }
            }
        }
        .collect { onCheckSettlement() }
}
