package com.grayvines.roche.data

import com.grayvines.roche.data.boards.ProjectedBoardsSnapshot
import com.grayvines.roche.data.boards.RawBoardTables
import com.grayvines.roche.data.boards.mergeLiveBoardDiscussions
import com.grayvines.roche.data.boards.projectBoardsSnapshot
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.ResolvedOverviewSnapshot
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.toCatalogStamp
import com.grayvines.roche.data.remote.PeerNodeDto
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class UnifiedSnapshotLoader(
    private val dao: RocheDao,
    private val catalog: CatalogStore,
    private val entryCache: InboxEntryCache,
) {
    private val loadMutex = Mutex()
    private var cachedStamp: RepositoryStampRow? = null
    private var cachedInboxState: CachedInboxBase? = null
    private var cachedBoardTables: CachedBoardTablesState? = null
    private var cachedBoardsState: CachedBoardsBase? = null

    @Volatile
    internal var unifiedTxCount: Int = 0
        private set

    @Volatile
    internal var inboxProjectionRebuilds: Int = 0
        private set

    private sealed interface InboxTxRead {
        data class Cached(val state: CachedInboxBase) : InboxTxRead

        data class Fresh(val stamp: InboxInputStamp, val tables: ProjectedInboxTables) : InboxTxRead
    }

    private data class BoardsResolution(
        val state: CachedBoardsBase,
        val nextTables: CachedBoardTablesState?,
    )

    private data class SnapshotTxResult(
        val stamp: RepositoryStampRow,
        val inbox: InboxTxRead,
        val boards: BoardsResolution,
        val catalog: ResolvedOverviewSnapshot,
    )

    /**
     * Loads a transactionally consistent workspace snapshot (inbox, boards, and catalog overview)
     * in a single SQLite read transaction. Lock order is strictly `loadMutex` ->
     * `catalog.snapshotCacheMutex` -> Room read transaction, matching standalone
     * [CatalogStore.getOrBuildCatalogSnapshot] (`snapshotCacheMutex` -> Room read transaction).
     */
    suspend fun loadSnapshot(
        activePeers: List<PeerNodeDto>,
        observedStamp: RepositoryStampRow? = null,
    ): RepositorySnapshot {
        catalog.ensureSystemSeeded()
        return loadMutex.withLock {
            catalog.withSnapshotCacheLock { loadSnapshotLocked(activePeers, observedStamp) }
        }
    }

    private suspend fun loadSnapshotLocked(
        activePeers: List<PeerNodeDto>,
        observedStamp: RepositoryStampRow?,
    ): RepositorySnapshot {
        tryShortCircuitLocked(observedStamp, activePeers)?.let {
            return it
        }
        catalog.prewarmGlobalEpIfNeededLocked()
        val txResult = dao.executeInReadTransaction {
            val currentStamp = dao.getRepositoryStamp()
            SnapshotTxResult(
                stamp = currentStamp,
                inbox = resolveInboxTablesInTx(currentStamp),
                boards = resolveBoardsProjectionInTx(currentStamp),
                catalog = catalog.resolveOverviewInTxLocked(currentStamp.toCatalogStamp()),
            )
        }
        return commitSnapshotLocked(txResult, activePeers)
    }

    private fun tryShortCircuitLocked(
        observedStamp: RepositoryStampRow?,
        activePeers: List<PeerNodeDto>,
    ): RepositorySnapshot? {
        val lastStamp = cachedStamp
        if (observedStamp == null || observedStamp != lastStamp) return null
        val existingInbox = cachedInboxState ?: return null
        val existingBoards = cachedBoardsState ?: return null
        val cachedCatalog =
            catalog.hitCachedOverviewLocked(observedStamp.toCatalogStamp()) ?: return null
        return assembleSnapshot(
            stamp = lastStamp,
            inboxBase = existingInbox.base,
            boardsProjection = existingBoards.projected,
            catalogSnap = cachedCatalog,
            activePeers = activePeers,
        )
    }

    private fun commitSnapshotLocked(
        txResult: SnapshotTxResult,
        activePeers: List<PeerNodeDto>,
    ): RepositorySnapshot {
        val inboxState =
            when (val inbox = txResult.inbox) {
                is InboxTxRead.Cached -> {
                    inbox.state
                }
                is InboxTxRead.Fresh -> {
                    val base =
                        buildSnapshot(
                            items = inbox.tables.items,
                            feeds = inbox.tables.feeds,
                            tags = inbox.tables.tags,
                            itemTags = inbox.tables.itemTags,
                            activePeers = emptyList(),
                            entryCache = entryCache,
                            audioQueueEntryIds = inbox.tables.audioQueueEntryIds,
                        )
                    CachedInboxBase(stamp = inbox.stamp, base = base)
                }
            }
        cachedStamp = txResult.stamp
        cachedInboxState = inboxState
        txResult.boards.nextTables?.let { cachedBoardTables = it }
        cachedBoardsState = txResult.boards.state
        unifiedTxCount += 1
        if (txResult.inbox is InboxTxRead.Fresh) {
            inboxProjectionRebuilds += 1
        }
        val catalogSnap = catalog.commitOverviewSnapshotLocked(txResult.catalog)
        return assembleSnapshot(
            stamp = txResult.stamp,
            inboxBase = inboxState.base,
            boardsProjection = txResult.boards.state.projected,
            catalogSnap = catalogSnap,
            activePeers = activePeers,
        )
    }

    private fun assembleSnapshot(
        stamp: RepositoryStampRow,
        inboxBase: RepositorySnapshot,
        boardsProjection: ProjectedBoardsSnapshot,
        catalogSnap: CatalogSnapshot,
        activePeers: List<PeerNodeDto>,
    ): RepositorySnapshot =
        inboxBase.copy(
            entries = mergeLiveBoardDiscussions(inboxBase.entries, boardsProjection),
            activePeers = activePeers,
            catalog = catalogSnap,
            boards = boardsProjection.boards,
            boardItems = boardsProjection.boardItems,
            boardItemStates = boardsProjection.boardItemStates,
            diaryRevisionStamp = "${stamp.logsStamp}|${stamp.entriesStamp}",
            catalogRevisionStamp = formatCatalogRevisionStamp(stamp),
        )

    private suspend fun resolveInboxTablesInTx(stamp: RepositoryStampRow): InboxTxRead {
        val inboxStamp = stamp.toInboxInputStamp()
        val existing = cachedInboxState
        if (existing != null && existing.stamp == inboxStamp) {
            return InboxTxRead.Cached(existing)
        }
        // Release the previous cached inbox snapshot before querying and allocating fresh rows so
        // old and new full entry lists are not pinned together during rebuilds.
        cachedInboxState = null
        val feeds = dao.getAllFeeds()
        val tables =
            ProjectedInboxTables(
                items = loadBulkPreviewItems(dao, feeds),
                feeds = feeds,
                tags = dao.getAllTags(),
                itemTags = dao.getAllItemTags(),
                audioQueueEntryIds = dao.getAudioQueueEntryIds(),
            )
        return InboxTxRead.Fresh(stamp = inboxStamp, tables = tables)
    }

    private suspend fun resolveBoardsProjectionInTx(stamp: RepositoryStampRow): BoardsResolution {
        val boardsStamp = stamp.toBoardsInputStamp()
        val existing = cachedBoardsState
        if (existing != null && existing.stamp == boardsStamp) {
            return BoardsResolution(state = existing, nextTables = null)
        }
        val prevTables = cachedBoardTables
        val prevStamp = prevTables?.stamp
        val boardTables =
            RawBoardTables(
                boards =
                    reloadSlice(
                        stamp.boardsStamp != prevStamp?.boardsStamp,
                        prevTables?.tables?.boards,
                    ) {
                        dao.getAllBoards()
                    },
                boardItems =
                    reloadSlice(
                        stamp.boardItemsStamp != prevStamp?.boardItemsStamp,
                        prevTables?.tables?.boardItems,
                    ) {
                        dao.getAllBoardItems()
                    },
                boardItemStates =
                    reloadSlice(
                        stamp.boardItemStatesStamp != prevStamp?.boardItemStatesStamp,
                        prevTables?.tables?.boardItemStates,
                    ) {
                        dao.getAllBoardItemStates()
                    },
            )
        val projected = projectBoardsSnapshot(dao, boardTables)
        return BoardsResolution(
            state = CachedBoardsBase(stamp = boardsStamp, projected = projected),
            nextTables = CachedBoardTablesState(stamp = stamp, tables = boardTables),
        )
    }

    private suspend fun <T> reloadSlice(
        changed: Boolean,
        previous: T?,
        loader: suspend () -> T,
    ): T = if (!changed && previous != null) previous else loader()
}

internal fun formatCatalogRevisionStamp(stamp: RepositoryStampRow): String =
    "${stamp.entriesStamp}|${stamp.identsStamp}|${stamp.specsStamp}|" +
        "${stamp.membersStamp}|${stamp.generatorsStamp}|${stamp.logsStamp}|${stamp.comparisonsStamp}"

internal data class InboxInputStamp(
    val entriesStamp: Long,
    val identsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val statesStamp: Long,
    val contentsStamp: Long,
    val feedsStamp: Long,
    val entryLinksStamp: Long = 0L,
)

internal data class BoardsInputStamp(
    val boardsStamp: Long,
    val boardItemsStamp: Long,
    val boardItemStatesStamp: Long,
    val entriesStamp: Long,
    val identsStamp: Long,
    val specsStamp: Long,
    val membersStamp: Long,
    val logsStamp: Long,
    val statesStamp: Long,
    val feedsStamp: Long,
)

internal data class CachedBoardTablesState(
    val stamp: RepositoryStampRow,
    val tables: RawBoardTables,
)

internal data class CachedBoardsBase(
    val stamp: BoardsInputStamp,
    val projected: ProjectedBoardsSnapshot,
)

internal data class CachedInboxBase(val stamp: InboxInputStamp, val base: RepositorySnapshot)

internal data class ProjectedInboxTables(
    val items: List<InboxItemRow>,
    val feeds: List<FeedRow>,
    val tags: List<TagRow>,
    val itemTags: List<ItemTagRow>,
    val audioQueueEntryIds: List<String> = emptyList(),
)

internal fun RepositoryStampRow.toInboxInputStamp(): InboxInputStamp =
    InboxInputStamp(
        entriesStamp = entriesStamp,
        identsStamp = identsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        statesStamp = statesStamp,
        contentsStamp = contentsStamp,
        feedsStamp = feedsStamp,
        entryLinksStamp = entryLinksStamp,
    )

internal fun RepositoryStampRow.toBoardsInputStamp(): BoardsInputStamp =
    BoardsInputStamp(
        boardsStamp = boardsStamp,
        boardItemsStamp = boardItemsStamp,
        boardItemStatesStamp = boardItemStatesStamp,
        entriesStamp = entriesStamp,
        identsStamp = identsStamp,
        specsStamp = specsStamp,
        membersStamp = membersStamp,
        logsStamp = logsStamp,
        statesStamp = statesStamp,
        feedsStamp = feedsStamp,
    )
