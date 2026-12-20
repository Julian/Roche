package com.grayvines.roche.data.local

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Single reentrant coroutine write lock shared across every local database writer for a
 * [RocheDatabase] instance. Cross-coroutine writers serialize strictly; same-coroutine nested calls
 * re-enter without deadlocking.
 */
class DbWriteLock {
    private val mutex = Mutex()

    internal val isLocked: Boolean
        get() = mutex.isLocked

    private class HeldElement(val owner: DbWriteLock) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<HeldElement>
    }

    internal suspend fun isHeldByCurrentCoroutine(): Boolean {
        val held = currentCoroutineContext()[HeldElement]
        return held != null && held.owner === this
    }

    suspend fun <T> withLock(block: suspend () -> T): T {
        if (isHeldByCurrentCoroutine()) {
            return block()
        }
        return mutex.withLock { withContext(HeldElement(this)) { block() } }
    }

    /**
     * Re-enters if the current coroutine already owns this lock; otherwise tries to acquire the
     * lock without suspending and returns `null` when another writer holds it.
     */
    suspend fun <T> tryWithLock(block: suspend () -> T): T? {
        if (isHeldByCurrentCoroutine()) {
            return block()
        }
        if (!mutex.tryLock()) return null
        return try {
            withContext(HeldElement(this)) { block() }
        } finally {
            mutex.unlock()
        }
    }

    internal suspend fun <T> withWriteTx(
        dao: SyncDao,
        block: suspend () -> T,
    ): T = withLock { dao.executeInTransaction(block) }
}
