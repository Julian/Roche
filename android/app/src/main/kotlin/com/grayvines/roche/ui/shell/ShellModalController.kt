package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.ResolvedFoundInLink
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.EntryContextModalData
import com.grayvines.roche.data.FeedContextModalData
import com.grayvines.roche.data.InboxBatchDismissSummary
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
import com.grayvines.roche.model.FeedLinksOverviewState
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.LinkCandidate
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.ui.boards.BoardPaginationState
import com.grayvines.roche.ui.boards.BoardsFeatureModel
import com.grayvines.roche.ui.boards.applyOptimisticBoardDismissToItems
import com.grayvines.roche.ui.boards.applyOptimisticBoardDismissToPagination
import com.grayvines.roche.ui.boards.applyOptimisticBoardDismissToSummaries
import com.grayvines.roche.ui.boards.hasEphemeralItems
import com.grayvines.roche.ui.boards.reconcileBoardPaginationFromDao
import com.grayvines.roche.ui.catalog.CatalogCollectionFeatureModel
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.catalog.CatalogDetailFeatureModel
import com.grayvines.roche.ui.catalog.CatalogDetailLoadedState
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import com.grayvines.roche.ui.diary.DiaryFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest

private const val LINK_ENTRY_SEARCH_DEBOUNCE_MS = 200L

private data class ModalDataPayload(
    val activeTab: AppTab = AppTab.HOME,
    val tags: List<TagItem> = emptyList(),
    val feeds: List<FeedItem> = emptyList(),
    val feedBatchDismissSummary: InboxBatchDismissSummary? = null,
    val subscribedFeedIds: Set<String> = emptySet(),
    val boards: List<BoardSummary> = emptyList(),
    val boardItems: Map<String, List<BoardItemView>> = emptyMap(),
    val boardPagination: Map<String, BoardPaginationState> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
    val loadedDetail: CatalogDetailLoadedState? = null,
    val detailLogs: EntryDiaryLogsResult? = null,
    val contextMembership: CatalogEntryContextMembership? = null,
    val editingEntry: CatalogEntryItem? = null,
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val entryById: Map<String, InboxEntry> = emptyMap(),
    val contextSheetFoundInLinks: List<ResolvedFoundInLink>? = null,
    val linkEntryCandidates: List<LinkCandidate> = emptyList(),
    val isLinkEntrySearching: Boolean = false,
    val linkEntryErrorMessage: String? = null,
    val feedLinksOverview: FeedLinksOverviewState = FeedLinksOverviewState(),
    val isFeedLinksLoading: Boolean = false,
    val feedLinksErrorMessage: String? = null,
    val fallback: ModalCatalogFallback = ModalCatalogFallback(),
)

private data class ModalCatalogFallback(
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val diaryEntries: List<DiaryEntryItem> = emptyList(),
    val searchCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
    val browseCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
)

private data class ModalSignals(
    val enrichingCatalogEntryIds: Set<String>,
    val manualRefreshingCatalogEntryIds: Set<String>,
    val refreshingBoardIds: Set<String>,
    val inFlightOfflineEntryIds: Set<String>,
    val isScanningSimulcasts: Boolean = false,
    val isScanningRebroadcasts: Boolean = false,
    val isMutatingFeedLinks: Boolean = false,
)

/**
 * Destination-scoped state holder for overlay modal sheets. Gates all database subscriptions via
 * `flatMapLatest` on [ActiveModalSheet]: when no modal is open (`activeModal == null`), executes
 * **ZERO** database queries on cold start or idle navigation.
 */
internal class ShellModalController(
    private val env: DestinationUiEnv,
    private val boardsFeature: BoardsFeatureModel,
    private val diaryFeature: DiaryFeatureModel,
    private val catalogCollectionFeature: CatalogCollectionFeatureModel,
    private val catalogDetailFeature: CatalogDetailFeatureModel,
    private val searchFeature: SearchFeatureModel,
) {
    private val activeModalFlow: Flow<ActiveModalSheet?> =
        env.transientState.map { it.activeModal }.distinctUntilChanged()

    private val modalQueryFlow: Flow<ActiveModalSheet?> =
        activeModalFlow.map(::normalizeModalForQueryKey).distinctUntilChanged()

    private val signalsFlow: Flow<ModalSignals> =
        combine(
                env.transientState.map { it.enrichingCatalogEntryIds }.distinctUntilChanged(),
                env.transientState
                    .map { it.manualRefreshingCatalogEntryIds }
                    .distinctUntilChanged(),
                boardsFeature.state.map { it.refreshingBoardIds }.distinctUntilChanged(),
                env.inboxFeedsFeature.inFlightOfflineEntryIds,
                env.transientState
                    .map {
                        Triple(
                            it.isScanningSimulcasts,
                            it.isScanningRebroadcasts,
                            it.isMutatingFeedLinks,
                        )
                    }
                    .distinctUntilChanged(),
            ) { enriching, manualRefreshing, refreshingBoards, offlineInFlight, feedLinksBusy ->
                ModalSignals(
                    enrichingCatalogEntryIds = enriching,
                    manualRefreshingCatalogEntryIds = manualRefreshing,
                    refreshingBoardIds = refreshingBoards,
                    inFlightOfflineEntryIds = offlineInFlight,
                    isScanningSimulcasts = feedLinksBusy.first,
                    isScanningRebroadcasts = feedLinksBusy.second,
                    isMutatingFeedLinks = feedLinksBusy.third,
                )
            }
            .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val gatedPayloadFlow: Flow<Pair<ActiveModalSheet?, ModalDataPayload>> =
        modalQueryFlow
            .flatMapLatest { key ->
                combine(
                    activeModalFlow.filter { normalizeModalForQueryKey(it) == key },
                    buildPayloadFlowForModal(key),
                    ::Pair,
                )
            }
            .distinctUntilChanged()

    val state: StateFlow<ModalUiState> =
        combine(
                gatedPayloadFlow,
                env.settingsForUi,
                signalsFlow,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                val modal = env.transientState.value.activeModal
                assembleState(
                    modalAndPayload = modal to ModalDataPayload(),
                    rawSettings = env.currentRawSettings(),
                    signals =
                        ModalSignals(
                            enrichingCatalogEntryIds =
                                env.transientState.value.enrichingCatalogEntryIds,
                            manualRefreshingCatalogEntryIds =
                                env.transientState.value.manualRefreshingCatalogEntryIds,
                            refreshingBoardIds = boardsFeature.state.value.refreshingBoardIds,
                            inFlightOfflineEntryIds =
                                env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                            isScanningSimulcasts = env.transientState.value.isScanningSimulcasts,
                            isScanningRebroadcasts =
                                env.transientState.value.isScanningRebroadcasts,
                            isMutatingFeedLinks = env.transientState.value.isMutatingFeedLinks,
                        ),
                )
            }

    private fun buildPayloadFlowForModal(modal: ActiveModalSheet?): Flow<ModalDataPayload> =
        when (modal) {
            null,
            is ActiveModalSheet.CastPicker,
            is ActiveModalSheet.SmartTubeRemote,
            is ActiveModalSheet.AntennaPodImport,
            is ActiveModalSheet.CreateCustomList,
            is ActiveModalSheet.QuickLog,
            is ActiveModalSheet.PlayerSpeed,
            is ActiveModalSheet.PlayerDrawer -> flowOf(ModalDataPayload())
            is ActiveModalSheet.AddUrlOrFeed ->
                flowOf(ModalDataPayload(activeTab = env.navBackStack.value.activeTab))
            is ActiveModalSheet.EntryContext -> buildEntryContextFlow(modal.entryId)
            is ActiveModalSheet.LinkEntry ->
                buildLinkEntryFlow(modal.entryId, modal.query, modal.mode)
            is ActiveModalSheet.FeedContext -> buildFeedContextFlow(modal.feedId)
            is ActiveModalSheet.FeedLinks -> buildFeedLinksFlow()
            is ActiveModalSheet.AddBoard,
            is ActiveModalSheet.EditBoard -> buildBoardsOnlyModalFlow()
            is ActiveModalSheet.BoardStoryContext -> buildBoardContextModalFlow()
            is ActiveModalSheet.DrawNote,
            is ActiveModalSheet.CatalogDetail,
            is ActiveModalSheet.EditCatalogEntry,
            is ActiveModalSheet.CatalogEntryContext -> buildCatalogOverlayFlow(modal)
        }

    private fun buildEntryContextFlow(entryId: String): Flow<ModalDataPayload> =
        combine(
            env.domainStreams
                .entryContextModal(entryId)
                .onStart { emit(seedEntryContextModalData(entryId)) }
                .distinctUntilChanged(),
            env.optimisticFavoritesFlow,
            env.optimisticArchivesFlow,
        ) { data, optimisticFavorites, optimisticArchives ->
            val rawEntry = data.entry
            val archivePatch = optimisticArchives[entryId]
            val effectiveEntry =
                if (rawEntry == null || archivePatch?.isDeleted == true) {
                    null
                } else {
                    applySingleEntryOverlays(rawEntry, archivePatch, optimisticFavorites[entryId])
                }
            ModalDataPayload(
                tags = data.tags,
                feeds = data.feeds,
                audioQueueEntryIds = data.audioQueueEntryIds,
                catalog =
                    CatalogSnapshot(
                        wantEntryIds = if (data.isInWantQueue) setOf(entryId) else emptySet()
                    ),
                entryById = effectiveEntry?.let { mapOf(it.id to it) }.orEmpty(),
                contextSheetFoundInLinks = data.foundInLinks,
            )
        }

    private fun seedEntryContextModalData(entryId: String): EntryContextModalData {
        val cachedEntry = env.domainStreams.recentEntries.get(entryId)
        val cachedFeeds = env.domainStreams.latestFeeds
        val cachedInbox = env.domainStreams.latestInbox?.second
        val feeds = cachedFeeds?.feeds?.takeIf { it.isNotEmpty() } ?: cachedInbox?.feeds.orEmpty()
        val tags = cachedFeeds?.tags?.takeIf { it.isNotEmpty() } ?: cachedInbox?.tags.orEmpty()
        val queueIds =
            env.domainStreams.latestPlaybackAudio?.audioQueueEntryIds
                ?: env.domainStreams.latestQueue?.audioQueueEntryIds
                ?: cachedInbox?.audioQueueEntryIds.orEmpty()
        val wantIds =
            env.domainStreams.latestQueue?.catalog?.wantEntryIds
                ?: env.domainStreams.latestHome?.catalog?.wantEntryIds
                ?: env.domainStreams.latestCatalogOverview?.wantEntryIds
        return EntryContextModalData(
            entry = cachedEntry,
            feeds = feeds,
            tags = tags,
            audioQueueEntryIds = queueIds,
            isInWantQueue = wantIds?.contains(entryId) == true,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun buildLinkEntryFlow(
        entryId: String,
        query: String,
        mode: LinkEntrySheetMode,
    ): Flow<ModalDataPayload> =
        env.domainStreams.modalTargetEntryStamp.conflate().transformLatest {
            val cachedEntry = env.domainStreams.recentEntries.get(entryId)
            val baseEntries = cachedEntry?.let { mapOf(it.id to it) }.orEmpty()
            emit(ModalDataPayload(entryById = baseEntries, isLinkEntrySearching = true))
            if (query.isNotBlank()) {
                delay(LINK_ENTRY_SEARCH_DEBOUNCE_MS)
            }
            emit(loadLinkEntryModalPayload(entryId, query, mode, baseEntries))
        }

    private suspend fun loadLinkEntryModalPayload(
        entryId: String,
        query: String,
        mode: LinkEntrySheetMode,
        fallbackEntries: Map<String, InboxEntry>,
    ): ModalDataPayload = runSuspendCatching {
        val sourceEntry = env.repository.inbox.loadInboxEntry(entryId)
        val candidates =
            when (mode) {
                LinkEntrySheetMode.SIMULCAST ->
                    env.repository.simulcast.searchLinkCandidates(entryId, query)
                LinkEntrySheetMode.REBROADCAST ->
                    env.repository.rebroadcast.searchRebroadcastCandidates(entryId, query)
            }
        ModalDataPayload(
            entryById = sourceEntry?.let { mapOf(it.id to it) } ?: fallbackEntries,
            linkEntryCandidates = candidates,
            isLinkEntrySearching = false,
        )
    }
        .getOrElse { err ->
            ModalDataPayload(
                entryById = fallbackEntries,
                isLinkEntrySearching = false,
                linkEntryErrorMessage = err.message ?: "Could not search link candidates",
            )
        }

    private fun buildFeedContextFlow(feedId: String): Flow<ModalDataPayload> =
        combine(
            env.domainStreams
                .feedContextModal(feedId)
                .onStart {
                    val cachedFeeds = env.domainStreams.latestFeeds
                    val cachedInbox = env.domainStreams.latestInbox?.second
                    val feed =
                        cachedFeeds?.feeds?.firstOrNull { it.id == feedId }
                            ?: cachedInbox?.feeds?.firstOrNull { it.id == feedId }
                    if (feed != null) {
                        val tags =
                            cachedFeeds?.tags?.takeIf { it.isNotEmpty() }
                                ?: cachedInbox?.tags.orEmpty()
                        emit(
                            FeedContextModalData(
                                feed = feed,
                                tags = tags,
                                batchDismissSummary = null,
                            )
                        )
                    }
                }
                .distinctUntilChanged(),
            env.transientState
                .map { it.backfillingFeedId to it.feedBackfillCursors }
                .distinctUntilChanged(),
        ) { data, (backfillingId, cursors) ->
            ModalDataPayload(
                feeds = listOfNotNull(data.feed),
                tags = data.tags,
                feedBatchDismissSummary = data.batchDismissSummary,
                backfillingFeedId = backfillingId,
                feedBackfillCursors = cursors,
            )
        }

    private fun buildFeedLinksFlow(): Flow<ModalDataPayload> =
        env.domainStreams.feeds
            .conflate()
            .map { feedsData -> loadFeedLinksModalPayload(feedsData.feeds) }
            .onStart { emit(ModalDataPayload(isFeedLinksLoading = true)) }

    private suspend fun loadFeedLinksModalPayload(feeds: List<FeedItem>): ModalDataPayload =
        runSuspendCatching {
            val overview = env.repository.simulcast.loadFeedLinksOverview(feeds)
            ModalDataPayload(
                feeds = feeds,
                feedLinksOverview = overview,
                isFeedLinksLoading = false,
            )
        }
        .getOrElse { err ->
            ModalDataPayload(
                feeds = feeds,
                isFeedLinksLoading = false,
                feedLinksErrorMessage = err.message ?: "Could not load linked feeds",
            )
        }

    private fun buildBoardsOnlyModalFlow(): Flow<ModalDataPayload> =
        env.domainStreams.boards.map { projected ->
            ModalDataPayload(
                boards = projected.boards,
                boardItems = projected.boardItems,
            )
        }

    private fun buildBoardContextModalFlow(): Flow<ModalDataPayload> =
        combine(
                env.domainStreams.boards,
                env.domainStreams.catalogOverview,
                boardsFeature.state,
            ) { projected, catalog, boardsState ->
                Triple(projected, catalog, boardsState)
            }
            .conflate()
            .map { (projected, catalog, boardsState) ->
                val reconciledPag =
                    if (boardsState.hasEphemeralItems()) {
                        reconcileBoardPaginationFromDao(
                            paginationByBoardId = boardsState.paginationByBoardId,
                            boardsSnapshot = projected,
                            dao = env.domainStreams.dao,
                        )
                    } else {
                        boardsState.paginationByBoardId
                    }
                val optimisticDismiss = boardsState.optimisticDismissByKey
                ModalDataPayload(
                    boards =
                        applyOptimisticBoardDismissToSummaries(
                            boards = projected.boards,
                            rawBoardItemsByBoardId = projected.boardItems,
                            patches = optimisticDismiss,
                        ),
                    boardItems =
                        applyOptimisticBoardDismissToItems(
                            projected.boardItems,
                            optimisticDismiss,
                        ),
                    boardPagination =
                        applyOptimisticBoardDismissToPagination(reconciledPag, optimisticDismiss),
                    catalog = catalog,
                )
            }

    private fun buildCatalogOverlayFlow(modal: ActiveModalSheet): Flow<ModalDataPayload> {
        val revFlow = env.domainStreams.catalogRevisionStamp
        val readableTargetId = modal.catalogEntryContextEntryId ?: modal.catalogDetailEntryId
        val targetEntryFlow: Flow<Pair<Map<String, InboxEntry>, Set<String>>> =
            if (readableTargetId != null) {
                env.domainStreams.modalTargetEntryStamp.conflate().map {
                    val entries =
                        env.repository.inbox
                            .loadInboxEntry(readableTargetId)
                            ?.let { mapOf(it.id to it) }
                            .orEmpty()
                    val feedIds =
                        if (env.domainStreams.dao.feedExists(readableTargetId)) {
                            setOf(readableTargetId)
                        } else {
                            emptySet()
                        }
                    entries to feedIds
                }
            } else {
                flowOf(emptyMap<String, InboxEntry>() to emptySet())
            }
        return combine(
            env.domainStreams.catalogOverview,
            buildCatalogModalBundleFlow(modal, revFlow),
            combineCatalogFallbackFlow(),
            targetEntryFlow,
        ) { catalog, bundle, fallback, (targetEntries, subscribedFeedIds) ->
            ModalDataPayload(
                loadedDetail = bundle.detail,
                detailLogs = bundle.logs,
                editingEntry = bundle.editing,
                contextMembership = bundle.membership,
                catalog = catalog,
                entryById = targetEntries,
                subscribedFeedIds = subscribedFeedIds,
                fallback = fallback,
            )
        }
    }

    private fun buildCatalogModalBundleFlow(
        modal: ActiveModalSheet,
        revFlow: Flow<String>,
    ): Flow<CatalogModalBundle> {
        val epFlow = env.repository.catalog.epWarmupRevision
        val detailEntryId = modal.catalogDetailEntryId
        val editEntryId = modal.editingCatalogEntryId
        val contextEntryId = modal.catalogEntryContextEntryId
        val detailFlow: Flow<CatalogDetailLoadedState?> =
            if (detailEntryId != null) {
                catalogDetailFeature
                    .observeDetailSheet(revFlow, epFlow, flowOf(modal.catalogDetailStack))
                    .onStart { emit(catalogDetailFeature.loadedState.value) }
            } else {
                flowOf(null)
            }
        val logsFlow: Flow<EntryDiaryLogsResult?> =
            if (detailEntryId != null) {
                diaryFeature
                    .observeDetailLogs(
                        revisionStampFlow = env.domainStreams.diaryRevisionStamp,
                        epWarmupRevisionFlow = epFlow,
                        detailEntryIdFlow = flowOf(detailEntryId),
                    )
                    .onStart { emit(diaryFeature.detailLogsState.value) }
            } else {
                flowOf(null)
            }
        val editFlow: Flow<CatalogEntryItem?> =
            if (editEntryId != null) {
                catalogDetailFeature.observeEditingEntry(revFlow, flowOf(editEntryId)).onStart {
                    emit(catalogDetailFeature.editingEntryState.value)
                }
            } else {
                flowOf(null)
            }
        val membershipFlow: Flow<CatalogEntryContextMembership?> =
            if (contextEntryId != null) {
                catalogDetailFeature
                    .observeContextMembership(revFlow, flowOf(contextEntryId))
                    .onStart { emit(catalogDetailFeature.contextMembershipState.value) }
            } else {
                flowOf(null)
            }
        return combine(detailFlow, logsFlow, editFlow, membershipFlow, ::CatalogModalBundle)
    }

    private fun combineCatalogFallbackFlow(): Flow<ModalCatalogFallback> {
        val collectionsFlow =
            combine(
                catalogCollectionFeature.activeCollectionState,
                catalogCollectionFeature.starredCollectionState,
                catalogCollectionFeature.activeWantQueueState,
                ::Triple,
            )
        val entriesFlow =
            combine(
                diaryFeature.diaryState.map { it.entries }.distinctUntilChanged(),
                searchFeature.state
                    .map { it.workspaceSearch.matchedCatalogEntries }
                    .distinctUntilChanged(),
                catalogCollectionFeature.catalogBrowseState
                    .map { it.matches }
                    .distinctUntilChanged(),
                ::Triple,
            )
        return combine(collectionsFlow, entriesFlow) { collections, entries ->
            ModalCatalogFallback(
                activeCollection = collections.first,
                starredCollection = collections.second,
                activeWantQueue = collections.third,
                diaryEntries = entries.first,
                searchCatalogMatches = entries.second,
                browseCatalogMatches = entries.third,
            )
        }
    }

    private fun assembleState(
        modalAndPayload: Pair<ActiveModalSheet?, ModalDataPayload>,
        rawSettings: Settings,
        signals: ModalSignals,
    ): ModalUiState {
        val (activeModal, payload) = modalAndPayload
        val detailId = activeModal.catalogDetailEntryId
        val contextId = activeModal.catalogEntryContextEntryId
        val editId = activeModal.editingCatalogEntryId
        return ModalUiState(
            activeModal = activeModal,
            catalogDetail = payload.loadedDetail?.detail?.takeIf { it.entry.id == detailId },
            catalogDetailParsedMetadata =
                payload.loadedDetail?.parsedMetadata?.takeIf { it.entryId == detailId },
            catalogEntryContextMembership =
                payload.contextMembership?.takeIf { it.entryId == contextId },
            catalogDetailLogs = payload.detailLogs?.takeIf { it.entryId == detailId },
            editingCatalogEntry = payload.editingEntry?.takeIf { it.id == editId },
            enrichingCatalogEntryIds = signals.enrichingCatalogEntryIds,
            manualRefreshingCatalogEntryIds = signals.manualRefreshingCatalogEntryIds,
            hasBearerToken = rawSettings.bearerToken.isNotBlank(),
            activeTab = payload.activeTab,
            tags = payload.tags,
            feeds = payload.feeds,
            feedBatchDismissSummary = payload.feedBatchDismissSummary,
            subscribedFeedIds =
                payload.subscribedFeedIds.ifEmpty { payload.feeds.mapTo(HashSet()) { it.id } },
            boards = payload.boards,
            boardItemsByBoardId = payload.boardItems,
            boardPaginationByBoardId = payload.boardPagination,
            refreshingBoardIds = signals.refreshingBoardIds,
            inFlightOfflineEntryIds = signals.inFlightOfflineEntryIds,
            audioQueueEntryIds = payload.audioQueueEntryIds,
            backfillingFeedId = payload.backfillingFeedId,
            feedBackfillCursors = payload.feedBackfillCursors,
            activeCollection = payload.fallback.activeCollection,
            starredCollection = payload.fallback.starredCollection,
            activeWantQueue = payload.fallback.activeWantQueue,
            diaryEntries = payload.fallback.diaryEntries,
            searchCatalogMatches = payload.fallback.searchCatalogMatches,
            browseCatalogMatches = payload.fallback.browseCatalogMatches,
            catalog = payload.catalog,
            entryById = payload.entryById,
            contextSheetFoundInLinks = payload.contextSheetFoundInLinks,
            linkEntryCandidates = payload.linkEntryCandidates,
            isLinkEntrySearching = payload.isLinkEntrySearching,
            linkEntryErrorMessage = payload.linkEntryErrorMessage,
            feedLinksOverview = payload.feedLinksOverview,
            isFeedLinksLoading = payload.isFeedLinksLoading,
            feedLinksErrorMessage = payload.feedLinksErrorMessage,
            isScanningSimulcasts = signals.isScanningSimulcasts,
            isScanningRebroadcasts = signals.isScanningRebroadcasts,
            isMutatingFeedLinks = signals.isMutatingFeedLinks,
            settings = rawSettings.redactedForUi(),
        )
    }
}

internal fun normalizeModalForQueryKey(modal: ActiveModalSheet?): ActiveModalSheet? =
    if (modal is ActiveModalSheet.LinkEntry) modal.copy(hasUpdates = false) else modal

private data class CatalogModalBundle(
    val detail: CatalogDetailLoadedState?,
    val logs: EntryDiaryLogsResult?,
    val editing: CatalogEntryItem?,
    val membership: CatalogEntryContextMembership?,
)
