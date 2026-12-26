package com.grayvines.roche.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reference-counted per-key coroutine mutex map that evicts idle entries automatically. */
internal class KeyedMutexMap<K : Any> {
    private val guard = Any()
    private val locks = HashMap<K, Entry>()

    private class Entry {
        val mutex = Mutex()
        var waiters: Int = 0
    }

    internal suspend fun <T> withKeyLock(key: K, block: suspend () -> T): T {
        val entry =
            synchronized(guard) {
                val existing = locks.getOrPut(key) { Entry() }
                existing.waiters++
                existing
            }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            synchronized(guard) {
                entry.waiters--
                if (entry.waiters == 0) {
                    locks.remove(key, entry)
                }
            }
        }
    }
}
