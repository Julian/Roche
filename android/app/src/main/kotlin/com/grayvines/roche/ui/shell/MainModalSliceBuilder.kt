package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.RepositorySnapshot
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.EntryDiaryLogsResult
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.settings.redactedForUi
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.ui.boards.BoardPaginationState
import com.grayvines.roche.ui.boards.hasEphemeralItems
import com.grayvines.roche.ui.boards.reconcileBoardPaginationMap
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogDetailLoadedState
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

internal data class ModalCoreKey(
    val tags: List<TagItem> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
    val boards: List<BoardSummary> = emptyList(),
    val boardItems: Map<String, List<BoardItemView>> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val ephemeralSnapshot: RepositorySnapshot? = null,
)

internal data class ModalOverlayGateKey(
    val isFeedContext: Boolean,
    val isAddSheet: Boolean,
    val isCatalogOverlay: Boolean,
    val hasCatalogDetail: Boolean,
    val hasCatalogEntryContext: Boolean,
    val hasEditingCatalogEntry: Boolean,
) {
    val isAnyActive: Boolean
        get() {
            val hasFeedOrAdd = isFeedContext || isAddSheet
            val hasDetailOrEdit = hasCatalogDetail || hasEditingCatalogEntry
            val hasContextOrOverlay = isCatalogOverlay || hasCatalogEntryContext
            return hasFeedOrAdd || hasDetailOrEdit || hasContextOrOverlay
        }
}

internal data class ModalCatalogOverlayFallback(
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val diaryEntries: List<DiaryEntryItem> = emptyList(),
    val searchCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
    val browseCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
)

private data class ModalGatedPayload(
    val activeTab: AppTab = AppTab.HOME,
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
    val loadedDetail: CatalogDetailLoadedState? = null,
    val detailLogs: EntryDiaryLogsResult? = null,
    val contextMembership: CatalogEntryContextMembership? = null,
    val editingEntry: CatalogEntryItem? = null,
    val fallback: ModalCatalogOverlayFallback = ModalCatalogOverlayFallback(),
)

private data class ModalActiveEnvelope(
    val activeModal: ActiveModalSheet?,
    val gated: ModalGatedPayload,
)

private data class ModalShellSignals(
    val enrichingCatalogEntryIds: Set<String>,
    val boardPaginationByBoardId: Map<String, BoardPaginationState>,
    val refreshingBoardIds: Set<String>,
    val inFlightOfflineEntryIds: Set<String>,
)

private fun ActiveModalSheet?.toOverlayGateKey(): ModalOverlayGateKey =
    ModalOverlayGateKey(
        isFeedContext = this is ActiveModalSheet.FeedContext,
        isAddSheet = this is ActiveModalSheet.AddUrlOrFeed,
        isCatalogOverlay = isCatalogOverlayModal,
        hasCatalogDetail = catalogDetailEntryId != null,
        hasCatalogEntryContext = catalogEntryContextEntryId != null,
        hasEditingCatalogEntry = editingCatalogEntryId != null,
    )

private fun toModalCoreKey(core: CoreEntriesDerived?, hasEphemeralBoards: Boolean): ModalCoreKey =
    if (core == null) {
        ModalCoreKey()
    } else {
        ModalCoreKey(
            tags = core.snapshot.tags,
            feeds = core.snapshot.feeds,
            boards = core.snapshot.boards,
            boardItems = core.snapshot.boardItems,
            audioQueueEntryIds = core.queueItemIds,
            catalog = core.catalogProjections.catalog,
            entryById = core.entryProjections.entryById,
            ephemeralSnapshot = if (hasEphemeralBoards) core.snapshot else null,
        )
    }

@OptIn(ExperimentalCoroutinesApi::class)
internal fun buildModalStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<ModalUiState> {
    val modalCoreFlow =
        combine(
                coreEntries.flow.map { it.core },
                deps.boardsFeature.state.map { it.hasEphemeralItems() }.distinctUntilChanged(),
                ::toModalCoreKey,
            )
            .distinctUntilChanged()
    val activeModalFlow = deps.transientState.map { it.activeModal }.distinctUntilChanged()
    val activeModalWithGatedFlow =
        activeModalFlow
            .map { it.toOverlayGateKey() }
            .distinctUntilChanged()
            .flatMapLatest { gate ->
                combine(
                    activeModalFlow.filter { it.toOverlayGateKey() == gate },
                    buildModalGatedPayloadFlow(deps, gate),
                    ::ModalActiveEnvelope,
                )
            }
            .distinctUntilChanged()
    return combine(
            modalCoreFlow,
            deps.settingsForUi,
            activeModalWithGatedFlow,
            buildModalShellSignalsFlow(deps),
            ::assembleModalUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            buildCurrentModalUiState(deps, coreEntries)
        }
}

private fun buildCurrentModalUiState(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): ModalUiState {
    val local = deps.transientState.value
    val boards = deps.boardsFeature.state.value
    val envelope =
        ModalActiveEnvelope(
            activeModal = local.activeModal,
            gated = snapshotModalGatedPayload(deps, local.activeModal.toOverlayGateKey()),
        )
    val signals =
        ModalShellSignals(
            enrichingCatalogEntryIds = local.enrichingCatalogEntryIds,
            boardPaginationByBoardId = boards.paginationByBoardId,
            refreshingBoardIds = boards.refreshingBoardIds,
            inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
        )
    return assembleModalUiState(
        coreKey = toModalCoreKey(coreEntries.current().core, boards.hasEphemeralItems()),
        rawSettings = deps.currentRawSettings(),
        envelope = envelope,
        signals = signals,
    )
}

private fun buildModalShellSignalsFlow(deps: MainUiSliceDeps): Flow<ModalShellSignals> =
    combine(
            deps.transientState.map { it.enrichingCatalogEntryIds }.distinctUntilChanged(),
            deps.boardsFeature.state
                .map { it.paginationByBoardId to it.refreshingBoardIds }
                .distinctUntilChanged(),
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
        ) { enrichingIds, (paginationByBoardId, refreshingBoardIds), inFlight ->
            ModalShellSignals(
                enrichingCatalogEntryIds = enrichingIds,
                boardPaginationByBoardId = paginationByBoardId,
                refreshingBoardIds = refreshingBoardIds,
                inFlightOfflineEntryIds = inFlight,
            )
        }
        .distinctUntilChanged()

private fun buildModalGatedPayloadFlow(
    deps: MainUiSliceDeps,
    gate: ModalOverlayGateKey,
): Flow<ModalGatedPayload> {
    if (!gate.isAnyActive) return flowOf(ModalGatedPayload())
    val tabAndBackfillFlow = buildTabAndBackfillFlow(deps, gate)
    val detailFlow = buildDetailAndLogsFlow(deps, gate)
    val membershipFlow =
        if (gate.hasCatalogEntryContext) {
            deps.catalogDetailFeature.contextMembershipState
        } else {
            flowOf(null)
        }
    val editingFlow =
        if (gate.hasEditingCatalogEntry) {
            deps.catalogDetailFeature.editingEntryState
        } else {
            flowOf(null)
        }
    val fallbackFlow =
        if (gate.isCatalogOverlay) {
            combineCatalogOverlayFallback(deps)
        } else {
            flowOf(ModalCatalogOverlayFallback())
        }
    return combine(
        tabAndBackfillFlow,
        detailFlow,
        membershipFlow,
        editingFlow,
        fallbackFlow,
    ) { (activeTab, backfillId, cursors), (loadedDetail, logs), membership, editing, fallback ->
        ModalGatedPayload(
            activeTab = activeTab,
            backfillingFeedId = backfillId,
            feedBackfillCursors = cursors,
            loadedDetail = loadedDetail,
            detailLogs = logs,
            contextMembership = membership,
            editingEntry = editing,
            fallback = fallback,
        )
    }
}

private fun buildTabAndBackfillFlow(
    deps: MainUiSliceDeps,
    gate: ModalOverlayGateKey,
): Flow<Triple<AppTab, String?, Map<String, YoutubeBackfillCursor>>> {
    val activeTabFlow =
        if (gate.isAddSheet) {
            deps.navBackStack.map { it.activeTab }.distinctUntilChanged()
        } else {
            flowOf(AppTab.HOME)
        }
    val backfillFlow =
        if (gate.isFeedContext) {
            deps.transientState
                .map { it.backfillingFeedId to it.feedBackfillCursors }
                .distinctUntilChanged()
        } else {
            flowOf(null to emptyMap())
        }
    return combine(activeTabFlow, backfillFlow) { activeTab, (backfillId, cursors) ->
        Triple(activeTab, backfillId, cursors)
    }
}

private fun buildDetailAndLogsFlow(
    deps: MainUiSliceDeps,
    gate: ModalOverlayGateKey,
): Flow<Pair<CatalogDetailLoadedState?, EntryDiaryLogsResult?>> =
    if (gate.hasCatalogDetail) {
        combine(deps.catalogDetailFeature.loadedState, deps.diaryFeature.detailLogsState, ::Pair)
    } else {
        flowOf(null to null)
    }

private fun combineCatalogOverlayFallback(
    deps: MainUiSliceDeps
): Flow<ModalCatalogOverlayFallback> {
    val collectionsFlow =
        combine(
            deps.catalogCollectionFeature.activeCollectionState,
            deps.catalogCollectionFeature.starredCollectionState,
            deps.catalogCollectionFeature.activeWantQueueState,
            ::Triple,
        )
    val entriesFlow =
        combine(
            deps.diaryFeature.diaryState.map { it.entries }.distinctUntilChanged(),
            deps.searchFeature.state
                .map { it.workspaceSearch.matchedCatalogEntries }
                .distinctUntilChanged(),
            deps.catalogCollectionFeature.catalogBrowseState
                .map { it.matches }
                .distinctUntilChanged(),
            ::Triple,
        )
    return combine(collectionsFlow, entriesFlow) { collections, entries ->
        ModalCatalogOverlayFallback(
            activeCollection = collections.first,
            starredCollection = collections.second,
            activeWantQueue = collections.third,
            diaryEntries = entries.first,
            searchCatalogMatches = entries.second,
            browseCatalogMatches = entries.third,
        )
    }
}

private fun snapshotModalGatedPayload(
    deps: MainUiSliceDeps,
    gate: ModalOverlayGateKey,
): ModalGatedPayload {
    if (!gate.isAnyActive) return ModalGatedPayload()
    val local = deps.transientState.value
    return ModalGatedPayload(
        activeTab =
            if (gate.isAddSheet) {
                deps.navBackStack.value.activeTab
            } else {
                AppTab.HOME
            },
        backfillingFeedId =
            if (gate.isFeedContext) {
                local.backfillingFeedId
            } else {
                null
            },
        feedBackfillCursors =
            if (gate.isFeedContext) {
                local.feedBackfillCursors
            } else {
                emptyMap()
            },
        loadedDetail =
            if (gate.hasCatalogDetail) {
                deps.catalogDetailFeature.loadedState.value
            } else {
                null
            },
        detailLogs =
            if (gate.hasCatalogDetail) {
                deps.diaryFeature.detailLogsState.value
            } else {
                null
            },
        contextMembership =
            if (gate.hasCatalogEntryContext) {
                deps.catalogDetailFeature.contextMembershipState.value
            } else {
                null
            },
        editingEntry =
            if (gate.hasEditingCatalogEntry) {
                deps.catalogDetailFeature.editingEntryState.value
            } else {
                null
            },
        fallback = snapshotCatalogOverlayFallback(deps, gate.isCatalogOverlay),
    )
}

private fun snapshotCatalogOverlayFallback(
    deps: MainUiSliceDeps,
    isCatalogOverlay: Boolean,
): ModalCatalogOverlayFallback =
    if (isCatalogOverlay) {
        ModalCatalogOverlayFallback(
            activeCollection = deps.catalogCollectionFeature.activeCollectionState.value,
            starredCollection = deps.catalogCollectionFeature.starredCollectionState.value,
            activeWantQueue = deps.catalogCollectionFeature.activeWantQueueState.value,
            diaryEntries = deps.diaryFeature.diaryState.value.entries,
            searchCatalogMatches =
                deps.searchFeature.state.value.workspaceSearch.matchedCatalogEntries,
            browseCatalogMatches = deps.catalogCollectionFeature.catalogBrowseState.value.matches,
        )
    } else {
        ModalCatalogOverlayFallback()
    }

private fun assembleModalUiState(
    coreKey: ModalCoreKey,
    rawSettings: Settings,
    envelope: ModalActiveEnvelope,
    signals: ModalShellSignals,
): ModalUiState {
    val activeModal = envelope.activeModal
    val gated = envelope.gated
    val detailId = activeModal.catalogDetailEntryId
    val contextId = activeModal.catalogEntryContextEntryId
    val editId = activeModal.editingCatalogEntryId
    val reconciledPagination =
        coreKey.ephemeralSnapshot?.let { snapshot ->
            reconcileBoardPaginationMap(signals.boardPaginationByBoardId, snapshot)
        } ?: signals.boardPaginationByBoardId
    return ModalUiState(
        activeModal = activeModal,
        catalogDetail = gated.loadedDetail?.detail?.takeIf { it.entry.id == detailId },
        catalogDetailParsedMetadata =
            gated.loadedDetail?.parsedMetadata?.takeIf { it.entryId == detailId },
        catalogEntryContextMembership = gated.contextMembership?.takeIf { it.entryId == contextId },
        catalogDetailLogs = gated.detailLogs?.takeIf { it.entryId == detailId },
        editingCatalogEntry = gated.editingEntry?.takeIf { it.id == editId },
        enrichingCatalogEntryIds = signals.enrichingCatalogEntryIds,
        hasBearerToken = rawSettings.bearerToken.isNotBlank(),
        activeTab = gated.activeTab,
        tags = coreKey.tags,
        feeds = coreKey.feeds,
        boards = coreKey.boards,
        boardItemsByBoardId = coreKey.boardItems,
        boardPaginationByBoardId = reconciledPagination,
        refreshingBoardIds = signals.refreshingBoardIds,
        inFlightOfflineEntryIds = signals.inFlightOfflineEntryIds,
        audioQueueEntryIds = coreKey.audioQueueEntryIds,
        backfillingFeedId = gated.backfillingFeedId,
        feedBackfillCursors = gated.feedBackfillCursors,
        activeCollection = gated.fallback.activeCollection,
        starredCollection = gated.fallback.starredCollection,
        activeWantQueue = gated.fallback.activeWantQueue,
        diaryEntries = gated.fallback.diaryEntries,
        searchCatalogMatches = gated.fallback.searchCatalogMatches,
        browseCatalogMatches = gated.fallback.browseCatalogMatches,
        catalog = coreKey.catalog,
        entryById = coreKey.entryById,
        settings = rawSettings.redactedForUi(),
    )
}
