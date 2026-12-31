package com.grayvines.roche.data

import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.TagItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

internal data class TestWorkspaceSnapshot(
    val entries: List<InboxEntry>,
    val feeds: List<FeedItem>,
    val tags: List<TagItem>,
    val activePeers: List<PeerNodeDto> = emptyList(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val boards: List<BoardSummary> = emptyList(),
    val boardItems: Map<String, List<BoardItemView>> = emptyMap(),
    val boardItemStates: Map<Pair<String, String>, BoardItemStateEntity> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
) {
    val visibleInboxUnreadCount: Int
        get() = entries.count { it.visibleInFeedInbox && it.isNew && !it.isShadowedInGlobalInbox }
}

internal suspend fun RocheRepository.loadTestWorkspaceSnapshot(): TestWorkspaceSnapshot {
    catalog.ensureSystemSeeded()
    val dao = domainStreams.dao
    val rawFeeds = dao.getAllFeeds()
    val liveIds = dao.getRecentLiveInboxEntryIds(Int.MAX_VALUE)
    val entries =
        hydratePreviewEntriesByIds(
            dao = dao,
            entryIds = liveIds,
            knownFeedsById = rawFeeds.associateBy { it.id },
            preserveOrder = true,
        )
    val feedsData = loadFeedsAndTagsDomainDataWithStats(dao).first
    val catalogSnap = catalog.getSnapshot()
    val boardsProj =
        domainStreams.loadBoardsProjected(dao.getRepositoryStamp().toBoardsInputStamp())
    return TestWorkspaceSnapshot(
        entries = entries,
        feeds = feedsData.feeds,
        tags = feedsData.tags,
        activePeers = sync.activePeers.value,
        catalog = catalogSnap,
        boards = boardsProj.boards,
        boardItems = boardsProj.boardItems,
        boardItemStates = boardsProj.boardItemStates,
        audioQueueEntryIds = dao.getAudioQueueEntryIds(),
    )
}

internal fun RocheRepository.observeTestWorkspaceSnapshot(): Flow<TestWorkspaceSnapshot> =
    combine(
            domainStreams.dao
                .observeRepositoryStamp()
                .onStart { catalog.ensureSystemSeeded() }
                .distinctUntilChanged(),
            sync.activePeers,
        ) { stamp, peers ->
            stamp to peers
        }
        .distinctUntilChanged()
        .map { loadTestWorkspaceSnapshot() }
