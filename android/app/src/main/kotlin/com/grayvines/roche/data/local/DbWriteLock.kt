package com.grayvines.roche.data.local

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

private const val MAX_CONSECUTIVE_INTERACTIVE_GRANTS = 6

internal enum class DbWritePriority {
    INTERACTIVE,
    BACKGROUND,
}

/**
 * Single reentrant coroutine write lock shared across every local database writer for a
 * [RocheDatabase] instance. Cross-coroutine writers serialize strictly while prioritizing
 * [DbWritePriority.INTERACTIVE] user mutations ahead of queued [DbWritePriority.BACKGROUND] sync,
 * polling, and cache-maintenance writers; same-coroutine nested calls re-enter without deadlocking.
 */
class DbWriteLock {
    private class Waiter {
        val gate = CompletableDeferred<Unit>()
        var granted: Boolean = false
        var cancelled: Boolean = false
    }

    private val queueLock = Any()
    private var locked: Boolean = false
    private var consecutiveInteractiveGrants: Int = 0
    private val interactiveWaiters = ArrayDeque<Waiter>()
    private val backgroundWaiters = ArrayDeque<Waiter>()

    internal val isLocked: Boolean
        get() = synchronized(queueLock) { locked }

    private class HeldElement(val owner: DbWriteLock) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<HeldElement>
    }

    internal suspend fun isHeldByCurrentCoroutine(): Boolean {
        val held = currentCoroutineContext()[HeldElement]
        return held != null && held.owner === this
    }

    suspend fun <T> withLock(block: suspend () -> T): T =
        withLock(DbWritePriority.INTERACTIVE, block)

    internal suspend fun <T> withLock(
        priority: DbWritePriority,
        block: suspend () -> T,
    ): T {
        if (isHeldByCurrentCoroutine()) {
            return block()
        }
        acquire(priority)
        return try {
            withContext(HeldElement(this)) { block() }
        } finally {
            release()
        }
    }

    internal suspend fun <T> withBackgroundLock(block: suspend () -> T): T =
        withLock(DbWritePriority.BACKGROUND, block)

    /**
     * Re-enters if the current coroutine already owns this lock; otherwise tries to acquire the
     * lock without suspending and returns `null` when another writer holds it.
     */
    suspend fun <T> tryWithLock(block: suspend () -> T): T? {
        if (isHeldByCurrentCoroutine()) {
            return block()
        }
        val acquired =
            synchronized(queueLock) {
                if (locked) {
                    false
                } else {
                    locked = true
                    true
                }
            }
        if (!acquired) return null
        return try {
            withContext(HeldElement(this)) { block() }
        } finally {
            release()
        }
    }

    internal suspend fun <T> withWriteTx(
        dao: SyncDao,
        priority: DbWritePriority = DbWritePriority.INTERACTIVE,
        block: suspend () -> T,
    ): T = withLock(priority) { dao.executeInTransaction(block) }

    internal suspend fun <T> withBackgroundWriteTx(
        dao: SyncDao,
        block: suspend () -> T,
    ): T = withLock(DbWritePriority.BACKGROUND) { dao.executeInTransaction(block) }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun acquire(priority: DbWritePriority) {
        val waiter = tryAcquireOrEnqueue(priority) ?: return
        try {
            waiter.gate.await()
        } catch (t: Throwable) {
            val handedOff =
                synchronized(queueLock) {
                    waiter.cancelled = true
                    if (priority == DbWritePriority.INTERACTIVE) {
                        interactiveWaiters.remove(waiter)
                    } else {
                        backgroundWaiters.remove(waiter)
                    }
                    waiter.granted
                }
            if (handedOff) {
                release()
            }
            throw t
        }
    }

    private fun tryAcquireOrEnqueue(priority: DbWritePriority): Waiter? =
        synchronized(queueLock) {
            if (!locked) {
                locked = true
                null
            } else {
                Waiter().also { waiter ->
                    if (priority == DbWritePriority.INTERACTIVE) {
                        interactiveWaiters.addLast(waiter)
                    } else {
                        backgroundWaiters.addLast(waiter)
                    }
                }
            }
        }

    private fun release() {
        val next =
            synchronized(queueLock) {
                val candidate = pollNextActiveWaiterLocked()
                if (candidate != null) {
                    candidate.granted = true
                } else {
                    locked = false
                    consecutiveInteractiveGrants = 0
                }
                candidate
            }
        next?.gate?.complete(Unit)
    }

    internal fun pendingInteractiveWaiterCount(): Int =
        synchronized(queueLock) { interactiveWaiters.count { !it.cancelled } }

    internal fun pendingBackgroundWaiterCount(): Int =
        synchronized(queueLock) { backgroundWaiters.count { !it.cancelled } }

    private fun pollNextActiveWaiterLocked(): Waiter? {
        val hasBackground = backgroundWaiters.isNotEmpty()
        val preferBackground =
            consecutiveInteractiveGrants >= MAX_CONSECUTIVE_INTERACTIVE_GRANTS && hasBackground
        val first =
            if (preferBackground) {
                pollQueueLocked(backgroundWaiters)?.also { consecutiveInteractiveGrants = 0 }
            } else {
                pollQueueLocked(interactiveWaiters)?.also {
                    consecutiveInteractiveGrants =
                        if (backgroundWaiters.isNotEmpty()) consecutiveInteractiveGrants + 1 else 0
                }
            }
        return first
            ?: if (preferBackground) {
                pollQueueLocked(interactiveWaiters)?.also {
                    consecutiveInteractiveGrants =
                        if (backgroundWaiters.isNotEmpty()) consecutiveInteractiveGrants + 1 else 0
                }
            } else {
                pollQueueLocked(backgroundWaiters)?.also { consecutiveInteractiveGrants = 0 }
            }
    }

    private fun pollQueueLocked(queue: ArrayDeque<Waiter>): Waiter? {
        var found: Waiter? = null
        while (found == null && queue.isNotEmpty()) {
            val candidate = queue.removeFirst()
            if (!candidate.cancelled) {
                found = candidate
            }
        }
        return found
    }
}
