package com.grayvines.roche.ui.catalog

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.data.catalog.CatalogEntryDetailResult
import com.grayvines.roche.data.catalog.CatalogSearchEntryMatch
import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.DiaryEntryItem
import com.grayvines.roche.data.catalog.EntryDiaryLogsResult
import com.grayvines.roche.ui.diary.DiaryFeatureModel
import com.grayvines.roche.ui.search.SearchFeatureModel
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.catalogDetailStack
import com.grayvines.roche.ui.shell.stateInDestination
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

data class CatalogDetailUiState(
    val entryStack: List<String> = emptyList(),
    val catalogDetail: CatalogEntryDetailResult? = null,
    val catalogDetailRequestedEntryId: String? = null,
    val missingEntryId: String? = null,
    val catalogDetailParsedMetadata: CatalogDetailParsedMetadata? = null,
    val catalogDetailLogs: EntryDiaryLogsResult? = null,
    val enrichingCatalogEntryIds: Set<String> = emptySet(),
    val manualRefreshingCatalogEntryIds: Set<String> = emptySet(),
    val resolvingMusicEntryId: String? = null,
    val hasBearerToken: Boolean = false,
    val targetFlagsEntryId: String? = null,
    val isReadable: Boolean = false,
    val isSubscribedFeed: Boolean = false,
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val diaryEntries: List<DiaryEntryItem> = emptyList(),
    val searchCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
    val browseCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
) {
    val topEntryId: String?
        get() = entryStack.lastOrNull()
}

internal data class CatalogFallbackSnapshot(
    val activeCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val starredCollection: CatalogCollectionUiState = CatalogCollectionUiState(),
    val activeWantQueue: CatalogCollectionUiState = CatalogCollectionUiState(),
    val diaryEntries: List<DiaryEntryItem> = emptyList(),
    val searchCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
    val browseCatalogMatches: List<CatalogSearchEntryMatch> = emptyList(),
)

internal fun combineCatalogFallbackSnapshotFlow(
    catalogCollectionFeature: CatalogCollectionFeatureModel,
    diaryFeature: DiaryFeatureModel,
    searchFeature: SearchFeatureModel,
): Flow<CatalogFallbackSnapshot> {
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
            catalogCollectionFeature.catalogBrowseState.map { it.matches }.distinctUntilChanged(),
            ::Triple,
        )
    return combine(collectionsFlow, entriesFlow) { collections, entries ->
        CatalogFallbackSnapshot(
            activeCollection = collections.first,
            starredCollection = collections.second,
            activeWantQueue = collections.third,
            diaryEntries = entries.first,
            searchCatalogMatches = entries.second,
            browseCatalogMatches = entries.third,
        )
    }
}

private data class CatalogDetailTargetFlags(
    val entryId: String? = null,
    val isReadable: Boolean = false,
    val isSubscribedFeed: Boolean = false,
)

private data class CatalogDetailPayload(
    val loadedDetail: CatalogDetailLoadedState? = null,
    val detailLogs: EntryDiaryLogsResult? = null,
    val catalog: CatalogSnapshot = CatalogSnapshot(),
    val targetFlags: CatalogDetailTargetFlags = CatalogDetailTargetFlags(),
    val fallback: CatalogFallbackSnapshot = CatalogFallbackSnapshot(),
)

private data class CatalogDetailSignals(
    val enrichingEntryIds: Set<String> = emptySet(),
    val manualRefreshingEntryIds: Set<String> = emptySet(),
    val resolvingMusicEntryId: String? = null,
)

/**
 * Destination-scoped state holder for the full-screen Catalog Detail surface. Gates all SQLite
 * observations, settings, and transient signals via `flatMapLatest` on
 * `navBackStack.catalogDetailStack`: executes **ZERO** database queries and emits **ZERO** idle
 * state updates while no Catalog Detail destination is on the back stack.
 */
internal class CatalogDetailDestinationController(
    private val env: DestinationUiEnv,
    private val diaryFeature: DiaryFeatureModel,
    private val catalogCollectionFeature: CatalogCollectionFeatureModel,
    private val catalogDetailFeature: CatalogDetailFeatureModel,
    private val searchFeature: SearchFeatureModel,
    private val drawLauncherFeature: CollectionDrawLauncherFeatureModel,
) {
    private val stackFlow: Flow<List<String>> =
        env.navBackStack.map { it.catalogDetailStack }.distinctUntilChanged()

    private val hasBearerTokenFlow: Flow<Boolean> =
        env.settingsForUi.map { it.bearerToken.isNotBlank() }.distinctUntilChanged()

    private val signalsFlow: Flow<CatalogDetailSignals> =
        combine(
                env.transientState.map { it.enrichingCatalogEntryIds }.distinctUntilChanged(),
                env.transientState
                    .map { it.manualRefreshingCatalogEntryIds }
                    .distinctUntilChanged(),
                drawLauncherFeature.resolvingMusicEntryId,
                ::CatalogDetailSignals,
            )
            .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<CatalogDetailUiState> =
        stackFlow
            .flatMapLatest { stack ->
                if (stack.isEmpty()) {
                    catalogDetailFeature.clearDetailState()
                    diaryFeature.clearDetailLogsState()
                    flowOf(CatalogDetailUiState())
                } else {
                    combine(
                        buildPayloadFlow(stack),
                        hasBearerTokenFlow,
                        signalsFlow,
                    ) { payload, hasBearerToken, signals ->
                        assembleState(
                            stack = stack,
                            payload = payload,
                            hasBearerToken = hasBearerToken,
                            signals = signals,
                        )
                    }
                }
            }
            .distinctUntilChanged()
            .stateInDestination(env) {
                val initialStack = env.navBackStack.value.catalogDetailStack
                if (initialStack.isEmpty()) {
                    CatalogDetailUiState()
                } else {
                    assembleState(
                        stack = initialStack,
                        payload =
                            CatalogDetailPayload(
                                catalog =
                                    env.domainStreams.latestCatalogOverview ?: CatalogSnapshot(),
                                targetFlags =
                                    CatalogDetailTargetFlags(entryId = initialStack.last()),
                            ),
                        hasBearerToken = env.currentRawSettings().bearerToken.isNotBlank(),
                        signals =
                            CatalogDetailSignals(
                                enrichingEntryIds =
                                    env.transientState.value.enrichingCatalogEntryIds,
                                manualRefreshingEntryIds =
                                    env.transientState.value.manualRefreshingCatalogEntryIds,
                                resolvingMusicEntryId =
                                    drawLauncherFeature.resolvingMusicEntryId.value,
                            ),
                    )
                }
            }

    private fun buildPayloadFlow(stack: List<String>): Flow<CatalogDetailPayload> {
        val topId = stack.last()
        val revFlow = env.domainStreams.catalogRevisionStamp
        val epFlow = env.repository.catalog.epWarmupRevision
        val detailFlow =
            catalogDetailFeature.observeDetailSheet(revFlow, epFlow, flowOf(stack)).onStart {
                val cached = catalogDetailFeature.loadedState.value
                val matchesTop =
                    cached.requestedEntryId == topId || cached.detail?.entry?.id == topId
                emit(if (matchesTop) cached else CatalogDetailLoadedState())
            }
        val logsFlow =
            diaryFeature
                .observeDetailLogs(
                    revisionStampFlow = env.domainStreams.diaryRevisionStamp,
                    epWarmupRevisionFlow = epFlow,
                    detailEntryIdFlow = flowOf(topId),
                )
                .onStart {
                    emit(diaryFeature.detailLogsState.value?.takeIf { it.entryId == topId })
                }
        val catalogOverviewFlow =
            env.domainStreams.catalogOverview.onStart {
                emit(env.domainStreams.latestCatalogOverview ?: CatalogSnapshot())
            }
        val targetFlagsFlow =
            env.domainStreams.modalTargetEntryStamp
                .conflate()
                .map {
                    CatalogDetailTargetFlags(
                        entryId = topId,
                        isReadable = env.repository.inbox.isLiveReaderEntry(topId),
                        isSubscribedFeed = env.domainStreams.dao.feedExists(topId),
                    )
                }
                .onStart { emit(CatalogDetailTargetFlags(entryId = topId)) }
        val fallbackFlow =
            combineCatalogFallbackSnapshotFlow(
                catalogCollectionFeature = catalogCollectionFeature,
                diaryFeature = diaryFeature,
                searchFeature = searchFeature,
            )
        return combine(
            detailFlow,
            logsFlow,
            catalogOverviewFlow,
            targetFlagsFlow,
            fallbackFlow,
            ::CatalogDetailPayload,
        )
    }

    private fun assembleState(
        stack: List<String>,
        payload: CatalogDetailPayload,
        hasBearerToken: Boolean,
        signals: CatalogDetailSignals,
    ): CatalogDetailUiState {
        val topId = stack.lastOrNull()
        val loaded = payload.loadedDetail
        val detailMatchesTop =
            topId != null &&
                loaded != null &&
                (loaded.requestedEntryId == topId || loaded.detail?.entry?.id == topId)
        val matchedDetail = loaded?.detail?.takeIf { detailMatchesTop }
        val canonicalId = matchedDetail?.entry?.id
        val matchedMeta =
            loaded?.parsedMetadata?.takeIf { meta ->
                detailMatchesTop && (meta.entryId == topId || meta.entryId == canonicalId)
            }
        val missingId = topId.takeIf { detailMatchesTop && loaded.isResolvedMissing }
        val matchedLogs =
            payload.detailLogs?.takeIf { logs ->
                topId != null && (logs.entryId == topId || logs.entryId == canonicalId)
            }
        val flagsMatch = topId != null && payload.targetFlags.entryId == topId
        return CatalogDetailUiState(
            entryStack = stack,
            catalogDetail = matchedDetail,
            catalogDetailRequestedEntryId = matchedDetail?.let { loaded.requestedEntryId },
            missingEntryId = missingId,
            catalogDetailParsedMetadata = matchedMeta,
            catalogDetailLogs = matchedLogs,
            enrichingCatalogEntryIds = signals.enrichingEntryIds,
            manualRefreshingCatalogEntryIds = signals.manualRefreshingEntryIds,
            resolvingMusicEntryId = signals.resolvingMusicEntryId,
            hasBearerToken = hasBearerToken,
            targetFlagsEntryId = topId,
            isReadable = flagsMatch && payload.targetFlags.isReadable,
            isSubscribedFeed = flagsMatch && payload.targetFlags.isSubscribedFeed,
            catalog = payload.catalog,
            activeCollection = payload.fallback.activeCollection,
            starredCollection = payload.fallback.starredCollection,
            activeWantQueue = payload.fallback.activeWantQueue,
            diaryEntries = payload.fallback.diaryEntries,
            searchCatalogMatches = payload.fallback.searchCatalogMatches,
            browseCatalogMatches = payload.fallback.browseCatalogMatches,
        )
    }
}

@Composable
internal fun CatalogDetailDestination(
    entryId: String,
    catalogDetailStateFlow: StateFlow<CatalogDetailUiState>,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by catalogDetailStateFlow.collectAsStateWithLifecycle()
    CatalogDetailScreen(
        entryId = entryId,
        state = state,
        onAction = onAction,
        onShareLink = onShareLink,
        onOpenCollectionDraw = onOpenCollectionDraw,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}
