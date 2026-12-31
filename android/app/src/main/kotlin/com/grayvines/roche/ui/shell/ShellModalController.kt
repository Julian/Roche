package com.grayvines.roche.ui.shell

import com.grayvines.roche.core.ResolvedFoundInLink
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.EntryContextModalData
import com.grayvines.roche.data.FeedContextModalData
import com.grayvines.roche.data.InboxBatchDismissSummary
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardSummary
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.CatalogSnapshot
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
import com.grayvines.roche.ui.catalog.CatalogDetailFeatureModel
import com.grayvines.roche.ui.catalog.CatalogEntryContextMembership
import com.grayvines.roche.ui.catalog.CatalogFallbackSnapshot
import com.grayvines.roche.ui.catalog.combineCatalogFallbackSnapshotFlow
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
    val viewingFeedId: String? = null,
    val refreshingFeedIds: Set<String> = emptySet(),
    val subscribedFeedIds: Set<String> = emptySet(),
    val boards: List<BoardSummary> = emptyList(),
    val boardItems: Map<String, List<BoardItemView>> = emptyMap(),
    val boardPagination: Map<String, BoardPaginationState> = emptyMap(),
    val audioQueueEntryIds: List<String> = emptyList(),
    val backfillingFeedId: String? = null,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor> = emptyMap(),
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
    val fallback: CatalogFallbackSnapshot = CatalogFallbackSnapshot(),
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
            ) { enriching, manualRefreshing, refreshingBoards, inFlightOffline, feedLinksBusy ->
                ModalSignals(
                    enrichingCatalogEntryIds = enriching,
                    manualRefreshingCatalogEntryIds = manualRefreshing,
                    refreshingBoardIds = refreshingBoards,
                    inFlightOfflineEntryIds = inFlightOffline,
                    isScanningSimulcasts = feedLinksBusy.first,
                    isScanningRebroadcasts = feedLinksBusy.second,
                    isMutatingFeedLinks = feedLinksBusy.third,
                )
            }
            .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<ModalUiState> =
        modalQueryFlow
            .flatMapLatest { key ->
                if (key !is ActiveModalSheet.CatalogEntryContext) {
                    catalogDetailFeature.clearContextMembershipState()
                }
                if (key == null) {
                    flowOf(ModalUiState())
                } else {
                    val modalAndPayloadFlow =
                        combine(
                            activeModalFlow.filter { normalizeModalForQueryKey(it) == key },
                            buildPayloadFlowForModal(key),
                            ::Pair,
                        )
                    val baseModalFlow =
                        combine(
                                modalAndPayloadFlow,
                                env.settingsForUi,
                                signalsFlow,
                                ::assembleState,
                            )
                            .distinctUntilChanged()
                    if (key is ActiveModalSheet.EntryContext) {
                        val entryProgressFlow =
                            env.inboxFeedsFeature.offlineDownloadProgressByEntryId
                                .map { all ->
                                    all[key.entryId]?.let { mapOf(key.entryId to it) }.orEmpty()
                                }
                                .distinctUntilChanged()
                        combine(baseModalFlow, entryProgressFlow) { base, progress ->
                            base.copy(offlineDownloadProgressByEntryId = progress)
                        }
                    } else {
                        baseModalFlow
                    }
                }
            }
            .distinctUntilChanged()
            .stateInDestination(env) {
                val modal = env.transientState.value.activeModal
                if (modal == null) {
                    ModalUiState()
                } else {
                    val initialFeedContextId = modal.feedContextId
                    val initialRefreshingFeeds =
                        if (
                            initialFeedContextId != null &&
                                initialFeedContextId in env.transientState.value.refreshingFeedIds
                        ) {
                            setOf(initialFeedContextId)
                        } else {
                            emptySet()
                        }
                    val base =
                        assembleState(
                            modalAndPayload =
                                modal to
                                    ModalDataPayload(
                                        activeTab = env.navBackStack.value.activeTab,
                                        viewingFeedId =
                                            if (
                                                initialFeedContextId != null ||
                                                    modal.entryContextId != null
                                            ) {
                                                env.navBackStack.value.topScopedFeedId
                                            } else {
                                                null
                                            },
                                        refreshingFeedIds = initialRefreshingFeeds,
                                    ),
                            rawSettings = env.currentRawSettings(),
                            signals =
                                ModalSignals(
                                    enrichingCatalogEntryIds =
                                        env.transientState.value.enrichingCatalogEntryIds,
                                    manualRefreshingCatalogEntryIds =
                                        env.transientState.value.manualRefreshingCatalogEntryIds,
                                    refreshingBoardIds =
                                        boardsFeature.state.value.refreshingBoardIds,
                                    inFlightOfflineEntryIds =
                                        env.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                                    isScanningSimulcasts =
                                        env.transientState.value.isScanningSimulcasts,
                                    isScanningRebroadcasts =
                                        env.transientState.value.isScanningRebroadcasts,
                                    isMutatingFeedLinks =
                                        env.transientState.value.isMutatingFeedLinks,
                                ),
                        )
                    val entryProgress =
                        (modal as? ActiveModalSheet.EntryContext)?.entryId?.let { entryId ->
                            env.inboxFeedsFeature.offlineDownloadProgressByEntryId.value[entryId]
                                ?.let { mapOf(entryId to it) }
                        } ?: emptyMap()
                    base.copy(offlineDownloadProgressByEntryId = entryProgress)
                }
            }

    private fun buildPayloadFlowForModal(modal: ActiveModalSheet?): Flow<ModalDataPayload> =
        when (modal) {
            null,
            is ActiveModalSheet.CastPicker,
            is ActiveModalSheet.SmartTubeRemote,
            is ActiveModalSheet.SmartTubeCastConflict,
            is ActiveModalSheet.CastAudioConflict,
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
            env.navBackStack.map { it.topScopedFeedId }.distinctUntilChanged(),
        ) { data, optimisticFavorites, optimisticArchives, viewingFeedId ->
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
                viewingFeedId = viewingFeedId,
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
                .map {
                    FeedContextTransientSlice(
                        backfillingFeedId = it.backfillingFeedId,
                        cursors = it.feedBackfillCursors,
                        isRefreshing = feedId in it.refreshingFeedIds,
                    )
                }
                .distinctUntilChanged(),
            env.navBackStack.map { it.topScopedFeedId }.distinctUntilChanged(),
        ) { data, transient, viewingFeedId ->
            ModalDataPayload(
                feeds = listOfNotNull(data.feed),
                tags = data.tags,
                feedBatchDismissSummary = data.batchDismissSummary,
                viewingFeedId = viewingFeedId,
                refreshingFeedIds = if (transient.isRefreshing) setOf(feedId) else emptySet(),
                backfillingFeedId = transient.backfillingFeedId,
                feedBackfillCursors = transient.cursors,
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
        val readableTargetId = modal.catalogEntryContextEntryId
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
            combineCatalogFallbackSnapshotFlow(
                catalogCollectionFeature = catalogCollectionFeature,
                diaryFeature = diaryFeature,
                searchFeature = searchFeature,
            ),
            targetEntryFlow,
        ) { catalog, bundle, fallback, (targetEntries, subscribedFeedIds) ->
            ModalDataPayload(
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
        val editEntryId = modal.editingCatalogEntryId
        val contextEntryId = modal.catalogEntryContextEntryId
        val editFlow: Flow<CatalogEntryItem?> =
            if (editEntryId != null) {
                val liveDetailEntry =
                    if (env.navBackStack.value.selectedCatalogDetailEntryId == editEntryId) {
                        catalogDetailFeature.loadedState.value.detail?.entry?.takeIf {
                            it.id == editEntryId
                        }
                    } else {
                        null
                    }
                catalogDetailFeature.observeEditingEntry(revFlow, flowOf(editEntryId)).onStart {
                    if (liveDetailEntry != null) {
                        emit(liveDetailEntry)
                    }
                }
            } else {
                flowOf(null)
            }
        val membershipFlow: Flow<CatalogEntryContextMembership?> =
            if (contextEntryId != null) {
                catalogDetailFeature
                    .observeContextMembership(revFlow, flowOf(contextEntryId))
                    .onStart {
                        emit(
                            catalogDetailFeature.contextMembershipState.value?.takeIf {
                                it.entryId == contextEntryId
                            }
                        )
                    }
            } else {
                flowOf(null)
            }
        return combine(editFlow, membershipFlow, ::CatalogModalBundle)
    }

    private fun assembleState(
        modalAndPayload: Pair<ActiveModalSheet?, ModalDataPayload>,
        rawSettings: Settings,
        signals: ModalSignals,
    ): ModalUiState {
        val (activeModal, payload) = modalAndPayload
        val contextId = activeModal.catalogEntryContextEntryId
        val editId = activeModal.editingCatalogEntryId
        return ModalUiState(
            activeModal = activeModal,
            catalogEntryContextMembership =
                payload.contextMembership?.takeIf { it.entryId == contextId },
            editingCatalogEntry = payload.editingEntry?.takeIf { it.id == editId },
            enrichingCatalogEntryIds = signals.enrichingCatalogEntryIds,
            manualRefreshingCatalogEntryIds = signals.manualRefreshingCatalogEntryIds,
            hasBearerToken = rawSettings.bearerToken.isNotBlank(),
            activeTab = payload.activeTab,
            tags = payload.tags,
            feeds = payload.feeds,
            feedBatchDismissSummary = payload.feedBatchDismissSummary,
            viewingFeedId = payload.viewingFeedId,
            refreshingFeedIds = payload.refreshingFeedIds,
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
    when (modal) {
        is ActiveModalSheet.LinkEntry -> modal.copy(hasUpdates = false)
        is ActiveModalSheet.AddUrlOrFeed -> modal.copy(isSubmitting = false, errorMessage = null)
        is ActiveModalSheet.FeedContext -> modal.copy(feedback = null, draftSettlement = null)
        is ActiveModalSheet.FeedLinks -> modal.copy(feedback = null)
        is ActiveModalSheet.AntennaPodImport -> modal.copy(errorMessage = null, errorSequence = 0L)
        else -> modal
    }

private data class FeedContextTransientSlice(
    val backfillingFeedId: String?,
    val cursors: Map<String, YoutubeBackfillCursor>,
    val isRefreshing: Boolean,
)

private data class CatalogModalBundle(
    val editing: CatalogEntryItem?,
    val membership: CatalogEntryContextMembership?,
)
