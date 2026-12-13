package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.clearAudioQueueInTx
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.mergeLegacyAudioQueueInTx
import com.grayvines.roche.data.local.moveAudioQueueEntryToEndInTx
import com.grayvines.roche.data.local.removeAudioQueueEntryInTx
import com.grayvines.roche.data.local.reorderAudioQueueInTx
import com.grayvines.roche.data.local.restoreAudioQueueInTx
import com.grayvines.roche.data.local.restoreAudioQueueItemInTx

/**
 * Synced audio queue persistence backed by `UP_NEXT_COLLECTION_ID` in Room `collection_entries`.
 * Every mutation executes inside [RocheDatabase.inWriteTx] with HLC ticks, tombstone discipline,
 * and [LocalMutationNotifier.notifyLocalMutation] so queue edits replicate across peers.
 */
class AudioQueueStore
internal constructor(
    private val database: RocheDatabase,
    private val catalog: CatalogStore,
    private val localPeerIdProvider: suspend () -> String,
    private val mutationNotifier: LocalMutationNotifier,
) {
    private val dao = database.dao()

    suspend fun getQueueEntryIds(): List<String> = dao.getAudioQueueEntryIds()

    suspend fun enqueue(
        entryId: String,
        placement: AudioQueuePlacement = AudioQueuePlacement.END,
        activeEntryId: String? = null,
    ): List<String> {
        catalog.ensureSystemSeeded()
        val nodeId = localPeerIdProvider()
        val result = database.inWriteTx {
            dao.enqueueAudioEntryInTx(
                entryId = entryId,
                placement = placement,
                activeEntryId = activeEntryId,
                nodeId = nodeId,
            )
        }
        if (result.changed) {
            mutationNotifier.notifyLocalMutation()
        }
        return result.queueEntryIds
    }

    suspend fun reorder(orderedEntryIds: List<String>): List<String> {
        catalog.ensureSystemSeeded()
        val nodeId = localPeerIdProvider()
        val result = database.inWriteTx {
            dao.reorderAudioQueueInTx(orderedEntryIds, nodeId = nodeId)
        }
        if (result.changed) {
            mutationNotifier.notifyLocalMutation()
        }
        return result.queueEntryIds
    }

    suspend fun remove(entryId: String): Pair<Int, List<String>> {
        catalog.ensureSystemSeeded()
        val nodeId = localPeerIdProvider()
        val result = database.inWriteTx { dao.removeAudioQueueEntryInTx(entryId, nodeId = nodeId) }
        if (result.first >= 0) {
            mutationNotifier.notifyLocalMutation()
        }
        return result
    }

    suspend fun moveToEnd(entryId: String): List<String> {
        catalog.ensureSystemSeeded()
        val nodeId = localPeerIdProvider()
        val result = database.inWriteTx {
            dao.moveAudioQueueEntryToEndInTx(entryId, nodeId = nodeId)
        }
        if (result.changed) {
            mutationNotifier.notifyLocalMutation()
        }
        return result.queueEntryIds
    }

    suspend fun clear(): List<String> {
        catalog.ensureSystemSeeded()
        val nodeId = localPeerIdProvider()
        val removedIds = database.inWriteTx { dao.clearAudioQueueInTx(nodeId = nodeId) }
        if (removedIds.isNotEmpty()) {
            mutationNotifier.notifyLocalMutation()
        }
        return removedIds
    }

    suspend fun restoreQueue(orderedEntryIds: List<String>): List<String> {
        catalog.ensureSystemSeeded()
        val nodeId = localPeerIdProvider()
        val result = database.inWriteTx {
            dao.restoreAudioQueueInTx(orderedEntryIds, nodeId = nodeId)
        }
        if (result.changed) {
            mutationNotifier.notifyLocalMutation()
        }
        return result.queueEntryIds
    }

    suspend fun restoreItemAtIndex(entryId: String, previousIndex: Int): List<String> {
        catalog.ensureSystemSeeded()
        val nodeId = localPeerIdProvider()
        val result = database.inWriteTx {
            dao.restoreAudioQueueItemInTx(
                entryId = entryId,
                previousIndex = previousIndex,
                nodeId = nodeId,
            )
        }
        if (result.changed) {
            mutationNotifier.notifyLocalMutation()
        }
        return result.queueEntryIds
    }

    suspend fun mergeLegacyQueueIds(legacyIds: List<String>): List<String> {
        if (legacyIds.isEmpty()) return dao.getAudioQueueEntryIds()
        catalog.ensureSystemSeeded()
        val nodeId = localPeerIdProvider()
        val result = database.inWriteTx {
            dao.mergeLegacyAudioQueueInTx(legacyIds, nodeId = nodeId)
        }
        if (result.changed) {
            mutationNotifier.notifyLocalMutation()
        }
        return result.queueEntryIds
    }
}
