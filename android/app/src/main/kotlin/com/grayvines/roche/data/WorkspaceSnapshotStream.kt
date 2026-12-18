package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.RocheDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart

class WorkspaceSnapshotStream
internal constructor(
    database: RocheDatabase,
    private val catalog: CatalogStore,
    private val syncManager: SyncManager,
    private val beforeSnapshotLoad: (suspend () -> Unit)? = null,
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
            .throttleDuringMultiPagePull()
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

internal fun <T> Flow<Pair<T, Boolean>>.throttleDuringMultiPagePull(): Flow<T> = flow {
    var hasEmittedInitial = false
    var pending: PendingEmission<T>? = null
    collect { (value, multiPagePullActive) ->
        if (!hasEmittedInitial || !multiPagePullActive) {
            hasEmittedInitial = true
            pending = null
            emit(value)
        } else {
            pending = PendingEmission(value)
        }
    }
    pending?.let { emit(it.value) }
}
