package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.clearAudioQueueInTx
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.moveAudioQueueEntryToEndInTx
import com.grayvines.roche.data.local.removeAudioQueueEntryInTx
import com.grayvines.roche.data.local.reorderAudioQueueInTx
import com.grayvines.roche.data.local.restoreAudioQueueInTx
import com.grayvines.roche.data.local.restoreAudioQueueItemInTx
import kotlinx.coroutines.withContext

/**
 * Synced audio queue persistence backed by `UP_NEXT_COLLECTION_ID` in Room `collection_entries`.
 * Every mutation executes inside [RocheDatabase.inWriteTx] with HLC ticks, tombstone discipline,
 * and [LocalMutationNotifier.notifyLocalMutation] so queue edits replicate across peers.
 */
class AudioQueueStore
internal constructor(
    private val catalog: CatalogStore,
    private val localPeerIdProvider: suspend () -> String,
    private val mutationNotifier: LocalMutationNotifier,
    private val dispatchers: RocheDispatchers = RocheDispatchers.Default,
) {
    private val database: RocheDatabase = catalog.database
    private val dao = database.dao()

    suspend fun getQueueEntryIds(): List<String> =
        withContext(dispatchers.default) { database.collectionDao().getAudioQueueEntryIds() }

    suspend fun enqueue(
        entryId: String,
        placement: AudioQueuePlacement = AudioQueuePlacement.END,
        activeEntryId: String? = null,
    ): List<String> =
        mutateQueue({ it.changed }) { nodeId ->
                dao.enqueueAudioEntryInTx(
                    entryId = entryId,
                    placement = placement,
                    activeEntryId = activeEntryId,
                    nodeId = nodeId,
                )
            }
            .queueEntryIds

    suspend fun reorder(orderedEntryIds: List<String>): List<String> =
        mutateQueue({ it.changed }) { nodeId ->
                dao.reorderAudioQueueInTx(orderedEntryIds, nodeId = nodeId)
            }
            .queueEntryIds

    suspend fun remove(entryId: String): Pair<Int, List<String>> =
        mutateQueue({ it.first >= 0 }) { nodeId ->
            dao.removeAudioQueueEntryInTx(entryId, nodeId = nodeId)
        }

    suspend fun moveToEnd(entryId: String): List<String> =
        mutateQueue({ it.changed }) { nodeId ->
                dao.moveAudioQueueEntryToEndInTx(entryId, nodeId = nodeId)
            }
            .queueEntryIds

    suspend fun clear(): List<String> =
        mutateQueue(List<String>::isNotEmpty) { nodeId -> dao.clearAudioQueueInTx(nodeId = nodeId) }

    suspend fun restoreQueue(orderedEntryIds: List<String>): List<String> =
        mutateQueue({ it.changed }) { nodeId ->
                dao.restoreAudioQueueInTx(orderedEntryIds, nodeId = nodeId)
            }
            .queueEntryIds

    suspend fun restoreItemAtIndex(entryId: String, previousIndex: Int): List<String> =
        mutateQueue({ it.changed }) { nodeId ->
                dao.restoreAudioQueueItemInTx(
                    entryId = entryId,
                    previousIndex = previousIndex,
                    nodeId = nodeId,
                )
            }
            .queueEntryIds

    private suspend inline fun <T> mutateQueue(
        crossinline didChange: (T) -> Boolean,
        crossinline block: suspend (nodeId: String) -> T,
    ): T =
        withContext(dispatchers.default) {
            catalog.ensureSystemSeeded()
            val nodeId = localPeerIdProvider()
            val result = database.inWriteTx { block(nodeId) }
            if (didChange(result)) {
                mutationNotifier.notifyLocalMutation()
            }
            result
        }
}
