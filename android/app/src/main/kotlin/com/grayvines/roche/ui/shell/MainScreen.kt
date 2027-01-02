package com.grayvines.roche.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.boards.BoardReaderDestination
import com.grayvines.roche.ui.boards.BoardsTabContent
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.boards.boardScrollKey
import com.grayvines.roche.ui.catalog.CatalogDetailDestination
import com.grayvines.roche.ui.catalog.MediaCompanionScreen
import com.grayvines.roche.ui.catalog.resolveMusicLaunchAction
import com.grayvines.roche.ui.components.CastHeaderController
import com.grayvines.roche.ui.components.LocalCastHeaderController
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.LocalSmartTubeConnected
import com.grayvines.roche.ui.diary.DiaryScreen
import com.grayvines.roche.ui.diary.diaryViewScopeKey
import com.grayvines.roche.ui.feeds.FeedsAndTagsTabContent
import com.grayvines.roche.ui.feeds.OfflineTabContent
import com.grayvines.roche.ui.home.HomeTabContent
import com.grayvines.roche.ui.inbox.InboxTabContent
import com.grayvines.roche.ui.inbox.LocalIsAudioActuallyPlaying
import com.grayvines.roche.ui.player.PlayerDestination
import com.grayvines.roche.ui.queue.QueueTabContent
import com.grayvines.roche.ui.queue.StarredTabContent
import com.grayvines.roche.ui.ranking.RankSessionAction
import com.grayvines.roche.ui.ranking.RankSessionOverlayHost
import com.grayvines.roche.ui.reader.LocalOnShareLink
import com.grayvines.roche.ui.reader.ReaderDestination
import com.grayvines.roche.ui.search.SearchDestination
import com.grayvines.roche.ui.settings.SettingsSubpageContent
import com.grayvines.roche.ui.settings.SettingsTabContent
import com.grayvines.roche.ui.settings.SettingsUiState
import com.grayvines.roche.ui.theme.LocalRocheColors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val IdlePlayerStateFlow: StateFlow<PodcastPlayerState> =
    MutableStateFlow(PodcastPlayerState())

private val IdleCastStateFlow: StateFlow<ChromecastUiState> = MutableStateFlow(ChromecastUiState())

private val IdleSmartTubeStateFlow: StateFlow<SmartTubeUiState> =
    MutableStateFlow(SmartTubeUiState())

@Stable
internal data class MainScreenStateEnv(
    val slicesProvider: () -> MainScreenSlices,
    val playerStateFlowProvider: () -> StateFlow<PodcastPlayerState>,
    val activeAudioEntryIdProvider: () -> String?,
    val activeAudioRemoteUrlProvider: () -> String?,
    val isAudioPlayingProvider: () -> Boolean,
    val castStateProvider: () -> ChromecastUiState,
    val smartTubeStateProvider: () -> SmartTubeUiState,
)

@Stable
internal data class MainScreenCallbacksEnv(
    val onAction: (MainAction) -> Unit,
    val onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    val onShareEntry: (InboxEntry) -> Unit,
    val onShareLink: (title: String, url: String) -> Unit,
    val onOpenExternalUrl: (String) -> Unit,
    val onImportDocument: () -> Unit,
    val onImportOpml: () -> Unit,
    val onExportOpml: () -> Unit,
    val onImportAntennaPod: () -> Unit,
    val onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    val onPlayMusicDraw: (CollectionDrawSnapshot) -> Unit,
    val onRevealSavedBearerToken: suspend () -> String,
)

@Composable
fun MainScreen(
    slices: MainScreenSlices,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    onRankAction: (RankSessionAction) -> Unit = {},
    playerStateFlow: StateFlow<PodcastPlayerState> = IdlePlayerStateFlow,
    castStateFlow: StateFlow<ChromecastUiState> = IdleCastStateFlow,
    smartTubeStateFlow: StateFlow<SmartTubeUiState> = IdleSmartTubeStateFlow,
    onShareLink: (title: String, url: String) -> Unit = { _, _ -> },
    onImportDocument: () -> Unit = {},
    onImportOpml: () -> Unit = {},
    onExportOpml: () -> Unit = {},
    onImportAntennaPod: () -> Unit = {},
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit = { draw ->
        onAction(MainAction.LaunchCollectionDraw(draw))
    },
    onRevealSavedBearerToken: suspend () -> String = { "" },
) {
    val playbackFlags = rememberAudioPlaybackFlags(playerStateFlow)
    val castState by castStateFlow.collectAsStateWithLifecycle()
    val smartTubeState by smartTubeStateFlow.collectAsStateWithLifecycle()
    val stateEnv =
        rememberMainScreenStateEnv(
            slices = slices,
            playerStateFlow = playerStateFlow,
            activeAudioEntryId = playbackFlags.activeAudioEntryId,
            activeAudioRemoteUrl = playbackFlags.activeAudioRemoteUrl,
            isAudioPlaying = playbackFlags.isAudioPlaying,
            castState = castState,
            smartTubeState = smartTubeState,
        )
    val callbacks =
        rememberMainScreenCallbacksEnv(
            smartTubeState = smartTubeState,
            onAction = onAction,
            onShareEntry = onShareEntry,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
            onImportDocument = onImportDocument,
            onImportOpml = onImportOpml,
            onExportOpml = onExportOpml,
            onImportAntennaPod = onImportAntennaPod,
            onOpenCollectionDraw = onOpenCollectionDraw,
            onRevealSavedBearerToken = onRevealSavedBearerToken,
        )
    val castHeader = rememberCastHeaderController(castState, smartTubeState, callbacks.onAction)
    CompositionLocalProvider(
        LocalIsAudioActuallyPlaying provides playbackFlags.isAudioPlaying,
        LocalCastHeaderController provides castHeader,
        LocalSmartTubeConnected provides smartTubeState.isConnected,
        LocalOnOpenVideo provides callbacks.onOpenVideo,
        LocalOnShareLink provides callbacks.onShareLink,
    ) {
        MainScreenBody(
            slices = slices,
            stateEnv = stateEnv,
            callbacks = callbacks,
            onRankAction = onRankAction,
            modifier = modifier,
        )
        MainOverlaySheetsHost(
            modalStateFlow = slices.modalState,
            castStateProvider = stateEnv.castStateProvider,
            smartTubeStateProvider = stateEnv.smartTubeStateProvider,
            callbacks = callbacks,
        )
    }
}

@Composable
private fun MainScreenBody(
    slices: MainScreenSlices,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
    onRankAction: (RankSessionAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val navBackStack by slices.navBackStack.collectAsStateWithLifecycle()
    val shellState by slices.shellState.collectAsStateWithLifecycle()
    val scrollStates = rememberMainScrollStates()
    val activeBackStack =
        navBackStack.takeIf { it.isNotEmpty() } ?: listOf(RocheNavKey.Tab(AppTab.HOME))
    val topKey = activeBackStack.last()
    val chromeFlags = computeChromeFlags(topKey)
    val activeTabForBar = resolveBarTab(topKey, shellState)
    val chromeBottomPxState = remember { mutableIntStateOf(0) }
    val onSelectTab =
        rememberBottomBarTabSelectHandler(
            activeTab = activeTabForBar,
            topKey = topKey,
            shellState = shellState,
            scrollStates = scrollStates,
            slices = slices,
            onAction = callbacks.onAction,
        )
    Box(
        modifier =
            modifier.fillMaxSize().background(colors.background).semantics {
                testTagsAsResourceId = true
            }
    ) {
        MainDestinationLayer(
            behindRankOverlay = shellState.hasActiveRankSession,
            shellState = shellState,
            slices = slices,
            stateEnv = stateEnv,
            callbacks = callbacks,
            activeBackStack = activeBackStack,
            scrollStates = scrollStates,
            chromeFlags = chromeFlags,
            activeTabForBar = activeTabForBar,
            chromeBottomPxState = chromeBottomPxState,
            onSelectTab = onSelectTab,
        )
        RankSessionOverlayHost(
            sessionFlow = slices.rankSessionState,
            onAction = onRankAction,
            onPlayMusicDraw = callbacks.onPlayMusicDraw,
        )
    }
}

@Composable
private fun MainDestinationLayer(
    behindRankOverlay: Boolean,
    shellState: ShellUiState,
    slices: MainScreenSlices,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
    activeBackStack: List<RocheNavKey>,
    scrollStates: MainScrollStateHolder,
    chromeFlags: MainChromeFlags,
    activeTabForBar: AppTab,
    chromeBottomPxState: androidx.compose.runtime.MutableIntState,
    onSelectTab: (AppTab) -> Unit,
) {
    Box(
        modifier =
            Modifier.fillMaxSize()
                .semantics {
                    if (behindRankOverlay) {
                        hideFromAccessibility()
                    }
                }
                .focusProperties { canFocus = !behindRankOverlay }
    ) {
        MainDestinationScaffold(
            shellState = shellState,
            slices = slices,
            activeAudioEntryIdProvider = stateEnv.activeAudioEntryIdProvider,
            activeAudioRemoteUrlProvider = stateEnv.activeAudioRemoteUrlProvider,
            playerStateFlowProvider = stateEnv.playerStateFlowProvider,
            castStateProvider = stateEnv.castStateProvider,
            smartTubeStateProvider = stateEnv.smartTubeStateProvider,
            chromeFlags = chromeFlags,
            activeTabForBar = activeTabForBar,
            onChromeBottomHeightChange = { chromeBottomPxState.intValue = it },
            onSelectTab = onSelectTab,
            onAction = callbacks.onAction,
        ) {
            MainNavDisplay(activeBackStack, scrollStates, stateEnv, callbacks)
        }
        MainPositionedSnackbar(
            shellState = shellState,
            chromeFlags = chromeFlags,
            chromeBottomPxProvider = { chromeBottomPxState.intValue },
            onAction = callbacks.onAction,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun MainPositionedSnackbar(
    shellState: ShellUiState,
    chromeFlags: MainChromeFlags,
    chromeBottomPxProvider: () -> Int,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbarMod =
        modifier
            .then(if (!chromeFlags.showChrome) Modifier.navigationBarsPadding() else Modifier)
            .offset {
                IntOffset(0, if (chromeFlags.showChrome) -chromeBottomPxProvider() else 0)
            }
            .imePadding()
    MainSnackbarOverlay(shellState, chromeFlags, onAction, modifier = snackbarMod)
}

@Composable
private fun rememberBottomBarTabSelectHandler(
    activeTab: AppTab,
    topKey: RocheNavKey,
    shellState: ShellUiState,
    scrollStates: MainScrollStateHolder,
    slices: MainScreenSlices,
    onAction: (MainAction) -> Unit,
): (AppTab) -> Unit {
    val coroutineScope = rememberCoroutineScope()
    val currentActiveTab by rememberUpdatedState(activeTab)
    val currentTopKey by rememberUpdatedState(topKey)
    val currentShellState by rememberUpdatedState(shellState)
    val currentSlices by rememberUpdatedState(slices)
    val currentOnAction by rememberUpdatedState(onAction)
    return remember(scrollStates, coroutineScope) {
        { tappedTab ->
            handleBottomBarTabSelect(
                tappedTab = tappedTab,
                activeTab = currentActiveTab,
                topKey = currentTopKey,
                shellState = currentShellState,
                boardsStateProvider = { currentSlices.boardsState.value },
                scrollStates = scrollStates,
                onAction = currentOnAction,
                launchScroll = { block -> coroutineScope.launch { block() } },
            )
        }
    }
}

@Composable
private fun MainNavDisplay(
    activeBackStack: List<RocheNavKey>,
    scrollStates: MainScrollStateHolder,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
) {
    val navEntryProvider =
        remember(scrollStates, stateEnv, callbacks) {
            entryProvider {
                entry<RocheNavKey.Tab> { key ->
                    MainTabDestinationContent(
                        tab = key.tab,
                        slices = stateEnv.slicesProvider(),
                        activeAudioEntryId = stateEnv.activeAudioEntryIdProvider(),
                        isAudioPlaying = stateEnv.isAudioPlayingProvider(),
                        scrollStates = scrollStates,
                        onAction = callbacks.onAction,
                        onOpenExternalUrl = callbacks.onOpenExternalUrl,
                        onImportDocument = callbacks.onImportDocument,
                        onOpenCollectionDraw = callbacks.onOpenCollectionDraw,
                    )
                }
                entry<RocheNavKey.SettingsPage> { key ->
                    SettingsPageEntry(key, stateEnv, callbacks)
                }
                entry<RocheNavKey.ScopedInbox> { key ->
                    ScopedInboxEntry(key, scrollStates, stateEnv, callbacks)
                }
                entry<RocheNavKey.Search> { SearchEntry(scrollStates, stateEnv, callbacks) }
                entry<RocheNavKey.Reader> { key -> ReaderEntry(key, stateEnv, callbacks) }
                entry<RocheNavKey.BoardReader> { key -> BoardReaderEntry(key, stateEnv, callbacks) }
                entry<RocheNavKey.CatalogDetail> { key ->
                    CatalogDetailEntry(key, stateEnv, callbacks)
                }
                entry<RocheNavKey.FullscreenPlayer> { key -> PlayerEntry(key, stateEnv, callbacks) }
            }
        }
    NavDisplay(
        backStack = activeBackStack,
        modifier = Modifier.fillMaxSize(),
        onBack = {
            activeBackStack.lastOrNull()?.let(::popActionForTopKey)?.let(callbacks.onAction)
        },
        entryProvider = navEntryProvider,
    )
}

@Composable
private fun SettingsPageEntry(
    key: RocheNavKey.SettingsPage,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
) {
    val settingsState by stateEnv.slicesProvider().settingsState.collectAsStateWithLifecycle()
    SettingsSubpageContent(
        page = key.page,
        state = settingsState,
        onAction = callbacks.onAction,
        onBack = { callbacks.onAction(MainAction.CloseSettingsSubpage) },
        onImportDocument = callbacks.onImportDocument,
        onImportOpml = callbacks.onImportOpml,
        onExportOpml = callbacks.onExportOpml,
        onImportAntennaPod = callbacks.onImportAntennaPod,
        onRevealSavedBearerToken = callbacks.onRevealSavedBearerToken,
        castState = stateEnv.castStateProvider(),
        smartTubeState = stateEnv.smartTubeStateProvider(),
    )
}

@Composable
private fun ScopedInboxEntry(
    key: RocheNavKey.ScopedInbox,
    scrollStates: MainScrollStateHolder,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
) {
    val inboxState by stateEnv.slicesProvider().inboxState.collectAsStateWithLifecycle()
    val scrollKey = scopedInboxScrollKey(key)
    InboxTabContent(
        state = inboxState,
        onAction = callbacks.onAction,
        listState = scrollStates.lazyListState(scrollKey),
        gridState = scrollStates.lazyGridState(scrollKey),
        activeAudioEntryId = stateEnv.activeAudioEntryIdProvider(),
        entries = inboxState.entriesForScope(key.feedId, key.tag),
        selectedFeedId = key.feedId,
        selectedTag = key.tag,
        onOpenExternalUrl = callbacks.onOpenExternalUrl,
    )
}

@Composable
private fun SearchEntry(
    scrollStates: MainScrollStateHolder,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
) {
    SearchDestination(
        searchStateFlow = stateEnv.slicesProvider().searchState,
        activeAudioEntryId = stateEnv.activeAudioEntryIdProvider(),
        searchListState = scrollStates.lazyListState(SEARCH_SCROLL_STATE_KEY),
        onAction = callbacks.onAction,
        onOpenExternalUrl = callbacks.onOpenExternalUrl,
    )
}

@Composable
private fun ReaderEntry(
    key: RocheNavKey.Reader,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
) {
    ReaderDestination(
        entryId = key.entryId,
        readerStateFlow = stateEnv.slicesProvider().readerState,
        playerStateFlow = stateEnv.playerStateFlowProvider(),
        isSmartTubeConnected = stateEnv.smartTubeStateProvider().isConnected,
        onOpenVideo = callbacks.onOpenVideo,
        onAction = callbacks.onAction,
        onShareEntry = callbacks.onShareEntry,
        onOpenExternalUrl = callbacks.onOpenExternalUrl,
    )
}

@Composable
private fun BoardReaderEntry(
    key: RocheNavKey.BoardReader,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
) {
    BoardReaderDestination(
        boardId = key.boardId,
        externalId = key.externalId,
        boardsStateFlow = stateEnv.slicesProvider().boardsState,
        isSmartTubeConnected = stateEnv.smartTubeStateProvider().isConnected,
        onOpenVideo = callbacks.onOpenVideo,
        onAction = callbacks.onAction,
        onShareLink = callbacks.onShareLink,
        onOpenExternalUrl = callbacks.onOpenExternalUrl,
    )
}

@Composable
private fun CatalogDetailEntry(
    key: RocheNavKey.CatalogDetail,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
) {
    CatalogDetailDestination(
        entryId = key.entryId,
        catalogDetailStateFlow = stateEnv.slicesProvider().catalogDetailState,
        onAction = callbacks.onAction,
        onShareLink = callbacks.onShareLink,
        onOpenCollectionDraw = callbacks.onOpenCollectionDraw,
        onOpenExternalUrl = callbacks.onOpenExternalUrl,
    )
}

@Composable
private fun PlayerEntry(
    key: RocheNavKey.FullscreenPlayer,
    stateEnv: MainScreenStateEnv,
    callbacks: MainScreenCallbacksEnv,
) {
    val slices = stateEnv.slicesProvider()
    val modalFlow = slices.modalState
    val playerModalFlow =
        remember(modalFlow) {
            modalFlow
                .map { it.activeModal.isPlayerSpeedOpen to it.activeModal.playerDrawerTab }
                .distinctUntilChanged()
        }
    val initialPlayerModal =
        remember(modalFlow) {
            val modal = modalFlow.value.activeModal
            modal.isPlayerSpeedOpen to modal.playerDrawerTab
        }
    val cast = stateEnv.castStateProvider()
    val activeAudioRemoteUrl =
        stateEnv.activeAudioRemoteUrlProvider()?.takeIf {
            stateEnv.activeAudioEntryIdProvider() == key.entryId
        }
    val isCastingThisEpisode =
        cast.isConnected && !shouldShowExternalCastBar(cast, key.entryId, activeAudioRemoteUrl)
    PlayerDestination(
        entryId = key.entryId,
        readerStateFlow = slices.readerState,
        playerModalFlow = playerModalFlow,
        initialPlayerModal = initialPlayerModal,
        playerStateFlow = stateEnv.playerStateFlowProvider(),
        castDeviceName = cast.connectedDeviceName.takeIf { isCastingThisEpisode },
        onAction = callbacks.onAction,
        onShareEntry = callbacks.onShareEntry,
        onOpenExternalUrl = callbacks.onOpenExternalUrl,
    )
}

private data class AudioPlaybackChromeFlags(
    val activeAudioEntryId: String?,
    val isAudioPlaying: Boolean,
    val activeAudioRemoteUrl: String?,
)

@Composable
private fun rememberAudioPlaybackFlags(
    playerStateFlow: StateFlow<PodcastPlayerState>
): AudioPlaybackChromeFlags {
    val flagsFlow =
        remember(playerStateFlow) {
            playerStateFlow
                .map {
                    AudioPlaybackChromeFlags(
                        activeAudioEntryId = it.currentEntryId,
                        isAudioPlaying = it.isPlaying,
                        activeAudioRemoteUrl = it.currentRemoteAudioUrl,
                    )
                }
                .distinctUntilChanged()
        }
    val initial =
        remember(playerStateFlow) {
            val state = playerStateFlow.value
            AudioPlaybackChromeFlags(
                activeAudioEntryId = state.currentEntryId,
                isAudioPlaying = state.isPlaying,
                activeAudioRemoteUrl = state.currentRemoteAudioUrl,
            )
        }
    return flagsFlow.collectAsStateWithLifecycle(initialValue = initial).value
}

@Composable
private fun rememberCastHeaderController(
    castState: ChromecastUiState,
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
): CastHeaderController =
    remember(
        castState.isConnected,
        castState.hasActiveRemoteMedia,
        castState.connectedDeviceName,
        smartTubeState.isConnected,
        smartTubeState.isCastingVideo,
        smartTubeState.connectedDevice?.name,
        onAction,
    ) {
        val connectedNames =
            listOfNotNull(
                castState.connectedDeviceName.takeIf { castState.isConnected },
                smartTubeState.connectedDevice?.name.takeIf { smartTubeState.isConnected },
            )
        CastHeaderController(
            isConnected = connectedNames.isNotEmpty(),
            connectedSummary = connectedNames.joinToString(" & ").ifBlank { null },
            onOpenCastPicker = { onAction(MainAction.OpenCastPicker) },
            isActivelyCasting = castState.hasActiveRemoteMedia || smartTubeState.isCastingVideo,
        )
    }

@Composable
private fun rememberMainScreenStateEnv(
    slices: MainScreenSlices,
    playerStateFlow: StateFlow<PodcastPlayerState>,
    activeAudioEntryId: String?,
    activeAudioRemoteUrl: String?,
    isAudioPlaying: Boolean,
    castState: ChromecastUiState,
    smartTubeState: SmartTubeUiState,
): MainScreenStateEnv {
    val currentSlices by rememberUpdatedState(slices)
    val currentPlayerFlow by rememberUpdatedState(playerStateFlow)
    val currentAudioId by rememberUpdatedState(activeAudioEntryId)
    val currentRemoteAudioUrl by rememberUpdatedState(activeAudioRemoteUrl)
    val currentIsPlaying by rememberUpdatedState(isAudioPlaying)
    val currentCast by rememberUpdatedState(castState)
    val currentSmartTube by rememberUpdatedState(smartTubeState)
    return remember {
        MainScreenStateEnv(
            slicesProvider = { currentSlices },
            playerStateFlowProvider = { currentPlayerFlow },
            activeAudioEntryIdProvider = { currentAudioId },
            activeAudioRemoteUrlProvider = { currentRemoteAudioUrl },
            isAudioPlayingProvider = { currentIsPlaying },
            castStateProvider = { currentCast },
            smartTubeStateProvider = { currentSmartTube },
        )
    }
}

@Composable
private fun rememberMainScreenCallbacksEnv(
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onImportDocument: () -> Unit,
    onImportOpml: () -> Unit,
    onExportOpml: () -> Unit,
    onImportAntennaPod: () -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onRevealSavedBearerToken: suspend () -> String,
): MainScreenCallbacksEnv {
    val currentSmartTube by rememberUpdatedState(smartTubeState)
    val currentOnAction by rememberUpdatedState(onAction)
    val currentShareEntry by rememberUpdatedState(onShareEntry)
    val currentShareLink by rememberUpdatedState(onShareLink)
    val currentOpenUrl by rememberUpdatedState(onOpenExternalUrl)
    val currentImportDocument by rememberUpdatedState(onImportDocument)
    val currentImportOpml by rememberUpdatedState(onImportOpml)
    val currentExportOpml by rememberUpdatedState(onExportOpml)
    val currentImportAntennaPod by rememberUpdatedState(onImportAntennaPod)
    val currentOpenDraw by rememberUpdatedState(onOpenCollectionDraw)
    val currentRevealToken by rememberUpdatedState(onRevealSavedBearerToken)
    return remember {
        MainScreenCallbacksEnv(
            onAction = { action -> currentOnAction(action) },
            onOpenVideo = { req ->
                dispatchVideoOpen(
                    isSmartTubeConnected = currentSmartTube.isConnected,
                    req = req,
                    onAction = currentOnAction,
                    onOpenExternalUrl = currentOpenUrl,
                )
            },
            onShareEntry = { entry -> currentShareEntry(entry) },
            onShareLink = { title, url -> currentShareLink(title, url) },
            onOpenExternalUrl = { url -> currentOpenUrl(url) },
            onImportDocument = { currentImportDocument() },
            onImportOpml = { currentImportOpml() },
            onExportOpml = { currentExportOpml() },
            onImportAntennaPod = { currentImportAntennaPod() },
            onOpenCollectionDraw = { draw -> currentOpenDraw(draw) },
            onPlayMusicDraw = { draw -> resolveMusicLaunchAction(draw)?.let(currentOnAction) },
            onRevealSavedBearerToken = { currentRevealToken() },
        )
    }
}

private fun dispatchVideoOpen(
    isSmartTubeConnected: Boolean,
    req: SmartTubeVideoRequest,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (shouldCastVideoToSmartTube(isSmartTubeConnected, req.url)) {
        onAction(
            MainAction.OpenVideo(
                entryId = req.entryId,
                url = req.url,
                title = req.title,
                channel = req.channel,
                readProgress = req.readProgress,
                durationSeconds = req.durationSeconds,
            )
        )
    } else {
        onOpenExternalUrl(req.url)
    }
}

@Composable
internal fun MainTabDestinationContent(
    tab: AppTab,
    slices: MainScreenSlices,
    activeAudioEntryId: String?,
    isAudioPlaying: Boolean = false,
    scrollStates: MainScrollStateHolder,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onImportDocument: () -> Unit = {},
) {
    when (tab) {
        AppTab.HOME ->
            HomeTabSlot(
                slices.homeState,
                scrollStates,
                activeAudioEntryId,
                onAction,
                onOpenExternalUrl,
                onOpenCollectionDraw,
            )
        AppTab.INBOX ->
            InboxTabSlot(
                slices.inboxState,
                scrollStates,
                activeAudioEntryId,
                onAction,
                onOpenExternalUrl,
            )
        AppTab.QUEUE ->
            QueueTabSlot(
                slices.queueState,
                scrollStates,
                activeAudioEntryId,
                isAudioPlaying,
                onAction,
                onOpenExternalUrl,
                onImportDocument,
            )
        AppTab.STARRED ->
            StarredTabSlot(
                slices.starredState,
                scrollStates,
                activeAudioEntryId,
                onAction,
                onOpenExternalUrl,
            )
        AppTab.FEEDS -> FeedsTabSlot(slices.feedsState, scrollStates, onAction)
        AppTab.BOARDS ->
            BoardsTabSlot(slices.boardsState, scrollStates, onAction, onOpenExternalUrl)
        AppTab.OFFLINE ->
            OfflineTabSlot(slices.offlineState, scrollStates, activeAudioEntryId, onAction)
        AppTab.LISTS ->
            ListsTabSlot(
                slices.listsState,
                scrollStates,
                onAction,
                onOpenCollectionDraw,
                onOpenExternalUrl,
            )
        AppTab.DIARY -> DiaryTabSlot(slices.diaryState, scrollStates, onAction, onOpenExternalUrl)
        AppTab.SETTINGS -> SettingsTabSlot(slices.settingsState, onAction)
    }
}

@Composable
private fun HomeTabSlot(
    stateFlow: StateFlow<HomeUiState>,
    scrollStates: MainScrollStateHolder,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    HomeTabContent(
        state = state,
        onAction = onAction,
        scrollState = scrollStates.scrollState("home"),
        activeAudioEntryId = activeAudioEntryId,
        onOpenExternalUrl = onOpenExternalUrl,
        onOpenCollectionDraw = onOpenCollectionDraw,
    )
}

@Composable
private fun InboxTabSlot(
    stateFlow: StateFlow<InboxUiState>,
    scrollStates: MainScrollStateHolder,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    val key = "inbox:filter:${state.activeFilter.name}:${state.activeFormatFilter.name}"
    InboxTabContent(
        state = state,
        onAction = onAction,
        listState = scrollStates.lazyListState(key),
        gridState = scrollStates.lazyGridState(key),
        activeAudioEntryId = activeAudioEntryId,
        entries = state.unscopedInboxEntries,
        selectedFeedId = null,
        selectedTag = null,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun QueueTabSlot(
    stateFlow: StateFlow<QueueUiState>,
    scrollStates: MainScrollStateHolder,
    activeAudioEntryId: String?,
    isAudioPlaying: Boolean,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onImportDocument: () -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    QueueTabContent(
        state = state,
        onAction = onAction,
        listState = scrollStates.lazyListState("queue"),
        gridState = scrollStates.lazyGridState(wantQueueGridScrollKey(null)),
        gridStateProvider = { kindKey ->
            scrollStates.lazyGridState(wantQueueGridScrollKey(kindKey))
        },
        activeAudioEntryId = activeAudioEntryId,
        isAudioPlaying = isAudioPlaying,
        onOpenExternalUrl = onOpenExternalUrl,
        onImportDocument = onImportDocument,
    )
}

@Composable
private fun StarredTabSlot(
    stateFlow: StateFlow<StarredUiState>,
    scrollStates: MainScrollStateHolder,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    val activeFilterKey =
        state.starredCollection.requestedFilterKey ?: state.starredCollection.selectedFilterKey
    StarredTabContent(
        state = state,
        onAction = onAction,
        listState = scrollStates.lazyListState("starred"),
        gridState = scrollStates.lazyGridState(starredGridScrollKey(activeFilterKey)),
        activeAudioEntryId = activeAudioEntryId,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun FeedsTabSlot(
    stateFlow: StateFlow<FeedsUiState>,
    scrollStates: MainScrollStateHolder,
    onAction: (MainAction) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    FeedsAndTagsTabContent(
        state = state,
        onAction = onAction,
        scrollState = scrollStates.scrollState("feeds"),
        gridStateProvider = { filter -> scrollStates.lazyGridState(feedsGridScrollKey(filter)) },
    )
}

@Composable
private fun BoardsTabSlot(
    stateFlow: StateFlow<BoardsUiState>,
    scrollStates: MainScrollStateHolder,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    BoardsTabContent(
        state = state,
        onAction = onAction,
        onOpenExternalUrl = onOpenExternalUrl,
        listState = scrollStates.lazyListState(boardScrollKey(state)),
    )
}

@Composable
private fun OfflineTabSlot(
    stateFlow: StateFlow<OfflineUiState>,
    scrollStates: MainScrollStateHolder,
    activeAudioEntryId: String?,
    onAction: (MainAction) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    OfflineTabContent(
        state = state,
        onAction = onAction,
        listState = scrollStates.lazyListState("offline"),
        activeAudioEntryId = activeAudioEntryId,
    )
}

@Composable
private fun ListsTabSlot(
    stateFlow: StateFlow<ListsUiState>,
    scrollStates: MainScrollStateHolder,
    onAction: (MainAction) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    val listScrollKey = listsDetailScrollKey(state.selectedCatalogCollectionId)
    val gridScrollKey = listsDetailScrollKey(state)
    MediaCompanionScreen(
        state = state,
        onAction = onAction,
        listState = scrollStates.lazyListState(listScrollKey),
        gridState = scrollStates.lazyGridState(gridScrollKey),
        overviewScrollState = scrollStates.scrollState("lists:overview"),
        onOpenCollectionDraw = onOpenCollectionDraw,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun DiaryTabSlot(
    stateFlow: StateFlow<DiaryScreenUiState>,
    scrollStates: MainScrollStateHolder,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    val diaryGridKey = diaryGridScrollKey(diaryViewScopeKey(state.diary.kindFilter))
    DiaryScreen(
        state = state,
        onAction = onAction,
        listState = scrollStates.lazyListState("diary"),
        gridState = scrollStates.lazyGridState(diaryGridKey),
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun SettingsTabSlot(
    stateFlow: StateFlow<SettingsUiState>,
    onAction: (MainAction) -> Unit,
) {
    val state by stateFlow.collectAsStateWithLifecycle()
    SettingsTabContent(state = state, onAction = onAction)
}
