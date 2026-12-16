@file:Suppress("LongMethod", "CognitiveComplexMethod")

package com.grayvines.roche.ui.shell

import android.os.Bundle
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.serialization.decodeFromSavedState
import androidx.savedstate.serialization.encodeToSavedState
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.generatorFor
import com.grayvines.roche.data.catalog.inferForCollection
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.playback.smarttube.SmartTubeVideoRequest
import com.grayvines.roche.playback.smarttube.shouldCastVideoToSmartTube
import com.grayvines.roche.ui.boards.AddBoardBottomSheet
import com.grayvines.roche.ui.boards.BoardReaderScreen
import com.grayvines.roche.ui.boards.BoardReaderUiState
import com.grayvines.roche.ui.boards.BoardStoryContextBottomSheet
import com.grayvines.roche.ui.boards.BoardsTabContent
import com.grayvines.roche.ui.boards.EditBoardBottomSheet
import com.grayvines.roche.ui.boards.resolveLiveBoardReaderItem
import com.grayvines.roche.ui.catalog.CatalogDetailBottomSheet
import com.grayvines.roche.ui.catalog.CatalogEntryContextBottomSheet
import com.grayvines.roche.ui.catalog.CollectionDrawNoteModalSheet
import com.grayvines.roche.ui.catalog.EditEntryBottomSheet
import com.grayvines.roche.ui.catalog.MediaCompanionScreen
import com.grayvines.roche.ui.catalog.QuickLogBottomSheet
import com.grayvines.roche.ui.catalog.isEditableManualUserList
import com.grayvines.roche.ui.components.CastHeaderController
import com.grayvines.roche.ui.components.LocalCastHeaderController
import com.grayvines.roche.ui.components.LocalOnOpenVideo
import com.grayvines.roche.ui.components.PlusIcon
import com.grayvines.roche.ui.components.RocheBottomBar
import com.grayvines.roche.ui.components.SearchIcon
import com.grayvines.roche.ui.components.UndoOrStatusSnackbar
import com.grayvines.roche.ui.diary.DiaryScreen
import com.grayvines.roche.ui.feeds.FeedsAndTagsTabContent
import com.grayvines.roche.ui.feeds.OfflineTabContent
import com.grayvines.roche.ui.home.HomeTabContent
import com.grayvines.roche.ui.inbox.AddUrlOrFeedBottomSheet
import com.grayvines.roche.ui.inbox.EntryContextBottomSheet
import com.grayvines.roche.ui.inbox.FeedContextBottomSheet
import com.grayvines.roche.ui.inbox.InboxTabContent
import com.grayvines.roche.ui.inbox.LocalIsAudioActuallyPlaying
import com.grayvines.roche.ui.player.CastPickerBottomSheet
import com.grayvines.roche.ui.player.DockedMiniPlayer
import com.grayvines.roche.ui.player.DockedSmartTubeMiniBar
import com.grayvines.roche.ui.player.FullscreenPodcastPlayer
import com.grayvines.roche.ui.player.SmartTubeRemoteBottomSheet
import com.grayvines.roche.ui.queue.QueueTabContent
import com.grayvines.roche.ui.queue.StarredTabContent
import com.grayvines.roche.ui.queue.resolveActiveWantQueue
import com.grayvines.roche.ui.ranking.FocusedRankBottomSheet
import com.grayvines.roche.ui.reader.ReaderView
import com.grayvines.roche.ui.search.SearchOverlay
import com.grayvines.roche.ui.settings.AntennaPodImportSheet
import com.grayvines.roche.ui.settings.SettingsSubpageContent
import com.grayvines.roche.ui.settings.SettingsTabContent
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

private val IdlePlayerStateFlow: StateFlow<PodcastPlayerState> =
    MutableStateFlow(PodcastPlayerState())

private val IdleCastStateFlow: StateFlow<ChromecastUiState> = MutableStateFlow(ChromecastUiState())

private val IdleSmartTubeStateFlow: StateFlow<SmartTubeUiState> =
    MutableStateFlow(SmartTubeUiState())

private fun observeActiveAudioEntryId(
    playerStateFlow: StateFlow<PodcastPlayerState>
): Flow<String?> = playerStateFlow.map { it.currentEntryId }.distinctUntilChanged()

@Composable
fun MainScreen(
    slices: MainScreenSlices,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
    playerStateFlow: StateFlow<PodcastPlayerState> = IdlePlayerStateFlow,
    castStateFlow: StateFlow<ChromecastUiState> = IdleCastStateFlow,
    smartTubeStateFlow: StateFlow<SmartTubeUiState> = IdleSmartTubeStateFlow,
    onShareLink: (title: String, url: String) -> Unit = { _, _ -> },
    onImportOpml: () -> Unit = {},
    onExportOpml: () -> Unit = {},
    onImportAntennaPod: () -> Unit = {},
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit = { draw ->
        onAction(MainAction.LaunchCollectionDraw(draw))
    },
    onRevealSavedBearerToken: suspend () -> String = { "" },
) {
    val colors = LocalRocheColors.current
    val scrollStates = rememberMainScrollStates()
    val coroutineScope = rememberCoroutineScope()
    val navBackStack by slices.navBackStack.collectAsStateWithLifecycle()
    val shellState by slices.shellState.collectAsStateWithLifecycle()
    val activeAudioIdFlow = remember(playerStateFlow) { observeActiveAudioEntryId(playerStateFlow) }
    val activeAudioEntryId by activeAudioIdFlow.collectAsStateWithLifecycle(initialValue = null)
    val isAudioPlayingFlow =
        remember(playerStateFlow) { playerStateFlow.map { it.isPlaying }.distinctUntilChanged() }
    val isAudioActuallyPlaying by
        isAudioPlayingFlow.collectAsStateWithLifecycle(initialValue = false)
    val castState by castStateFlow.collectAsStateWithLifecycle()
    val smartTubeState by smartTubeStateFlow.collectAsStateWithLifecycle()
    val currentSlices by rememberUpdatedState(slices)
    val currentShellState by rememberUpdatedState(shellState)
    val currentActiveAudioEntryId by rememberUpdatedState(activeAudioEntryId)
    val currentIsAudioPlaying by rememberUpdatedState(isAudioActuallyPlaying)
    val currentPlayerStateFlow by rememberUpdatedState(playerStateFlow)
    val currentOnAction by rememberUpdatedState(onAction)
    val currentOnShareEntry by rememberUpdatedState(onShareEntry)
    val currentOnShareLink by rememberUpdatedState(onShareLink)
    val currentOnOpenExternalUrl by rememberUpdatedState(onOpenExternalUrl)
    val currentCastState by rememberUpdatedState(castState)
    val currentSmartTubeState by rememberUpdatedState(smartTubeState)
    val onOpenVideo: (SmartTubeVideoRequest) -> Unit = remember {
        { req ->
            if (shouldCastVideoToSmartTube(currentSmartTubeState.isConnected, req.url)) {
                currentOnAction(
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
                currentOnOpenExternalUrl(req.url)
            }
        }
    }
    val castHeaderController =
        remember(
            castState.isConnected,
            castState.connectedDeviceName,
            smartTubeState.isConnected,
            smartTubeState.connectedDevice?.name,
        ) {
            val connectedNames =
                listOfNotNull(
                    castState.connectedDeviceName.takeIf { castState.isConnected },
                    smartTubeState.connectedDevice?.name.takeIf { smartTubeState.isConnected },
                )
            CastHeaderController(
                isConnected = connectedNames.isNotEmpty(),
                connectedSummary = connectedNames.joinToString(" & ").ifBlank { null },
                onOpenCastPicker = { currentOnAction(MainAction.OpenCastPicker) },
            )
        }
    val currentOnImportOpml by rememberUpdatedState(onImportOpml)
    val currentOnExportOpml by rememberUpdatedState(onExportOpml)
    val currentOnImportAntennaPod by rememberUpdatedState(onImportAntennaPod)
    val currentOnOpenCollectionDraw by rememberUpdatedState(onOpenCollectionDraw)
    val currentOnRevealSavedBearerToken by rememberUpdatedState(onRevealSavedBearerToken)
    val activeBackStack =
        navBackStack.takeIf { it.isNotEmpty() } ?: listOf(RocheNavKey.Tab(AppTab.HOME))
    val topKey = activeBackStack.last()
    val chromeFlags = computeChromeFlags(topKey)
    val activeTabForBar = resolveBarTab(topKey, shellState)
    var chromeBottomPx by remember { mutableIntStateOf(0) }
    val snackbarBottomOffset =
        if (chromeFlags.showChrome) {
            with(LocalDensity.current) { chromeBottomPx.toDp() }
        } else {
            0.dp
        }

    CompositionLocalProvider(
        LocalIsAudioActuallyPlaying provides isAudioActuallyPlaying,
        LocalCastHeaderController provides castHeaderController,
        LocalOnOpenVideo provides onOpenVideo,
    ) {
        Box(
            modifier =
                modifier.fillMaxSize().background(colors.background).semantics {
                    testTagsAsResourceId = true
                }
        ) {
            MainDestinationScaffold(
                shellState = shellState,
                slices = slices,
                activeAudioEntryId = activeAudioEntryId,
                playerStateFlow = playerStateFlow,
                castState = castState,
                smartTubeState = smartTubeState,
                showBottomBar = chromeFlags.showChrome,
                showSearchFab = chromeFlags.showSearchFab,
                showAddFab = chromeFlags.showAddFab,
                activeTabForBar = activeTabForBar,
                onChromeBottomHeightChange = { chromeBottomPx = it },
                onSelectTab = { tappedTab ->
                    handleBottomBarTabSelect(
                        tappedTab = tappedTab,
                        activeTab = activeTabForBar,
                        topKey = topKey,
                        shellState = currentShellState,
                        boardsStateProvider = { currentSlices.boardsState.value },
                        scrollStates = scrollStates,
                        onAction = currentOnAction,
                        launchScroll = { block -> coroutineScope.launch { block() } },
                    )
                },
                onAction = onAction,
            ) {
                NavDisplay(
                    backStack = activeBackStack,
                    modifier = Modifier.fillMaxSize(),
                    onBack = {
                        activeBackStack
                            .lastOrNull()
                            ?.let(::popActionForTopKey)
                            ?.let(currentOnAction)
                    },
                    entryProvider =
                        entryProvider {
                            entry<RocheNavKey.Tab> { tabKey ->
                                MainTabDestinationContent(
                                    tab = tabKey.tab,
                                    slices = currentSlices,
                                    activeAudioEntryId = currentActiveAudioEntryId,
                                    isAudioPlaying = currentIsAudioPlaying,
                                    scrollStates = scrollStates,
                                    onAction = currentOnAction,
                                    onOpenExternalUrl = currentOnOpenExternalUrl,
                                    onOpenCollectionDraw = currentOnOpenCollectionDraw,
                                )
                            }

                            entry<RocheNavKey.SettingsPage> { settingsKey ->
                                MainSettingsSubpageDestination(
                                    page = settingsKey.page,
                                    settingsStateFlow = currentSlices.settingsState,
                                    onAction = currentOnAction,
                                    onBack = { currentOnAction(MainAction.CloseSettingsSubpage) },
                                    onImportOpml = currentOnImportOpml,
                                    onExportOpml = currentOnExportOpml,
                                    onImportAntennaPod = currentOnImportAntennaPod,
                                    onRevealSavedBearerToken = currentOnRevealSavedBearerToken,
                                    castState = currentCastState,
                                    smartTubeState = currentSmartTubeState,
                                )
                            }

                            entry<RocheNavKey.ScopedInbox> { scopedKey ->
                                MainScopedInboxDestination(
                                    scopedKey = scopedKey,
                                    inboxStateFlow = currentSlices.inboxState,
                                    activeAudioEntryId = currentActiveAudioEntryId,
                                    scrollStates = scrollStates,
                                    onAction = currentOnAction,
                                    onOpenExternalUrl = currentOnOpenExternalUrl,
                                )
                            }

                            entry<RocheNavKey.Search> {
                                MainSearchDestination(
                                    searchStateFlow = currentSlices.searchState,
                                    activeAudioEntryId = currentActiveAudioEntryId,
                                    scrollStates = scrollStates,
                                    onAction = currentOnAction,
                                    onOpenExternalUrl = currentOnOpenExternalUrl,
                                )
                            }

                            entry<RocheNavKey.Reader> { readerKey ->
                                MainReaderDestination(
                                    readerKey = readerKey,
                                    readerStateFlow = currentSlices.readerState,
                                    playerStateFlow = currentPlayerStateFlow,
                                    isSmartTubeConnected = currentSmartTubeState.isConnected,
                                    onOpenVideo = onOpenVideo,
                                    onAction = currentOnAction,
                                    onShareEntry = currentOnShareEntry,
                                    onOpenExternalUrl = currentOnOpenExternalUrl,
                                )
                            }

                            entry<RocheNavKey.BoardReader> { boardKey ->
                                MainBoardReaderDestination(
                                    boardKey = boardKey,
                                    boardsStateFlow = currentSlices.boardsState,
                                    onAction = currentOnAction,
                                    onShareLink = currentOnShareLink,
                                    onOpenExternalUrl = currentOnOpenExternalUrl,
                                )
                            }

                            entry<RocheNavKey.FullscreenPlayer> { playerKey ->
                                MainPlayerDestination(
                                    playerKey = playerKey,
                                    readerStateFlow = currentSlices.readerState,
                                    modalStateFlow = currentSlices.modalState,
                                    playerStateFlow = currentPlayerStateFlow,
                                    castDeviceName =
                                        currentCastState.connectedDeviceName.takeIf {
                                            currentCastState.isConnected
                                        },
                                    onAction = currentOnAction,
                                    onShareEntry = currentOnShareEntry,
                                    onOpenExternalUrl = currentOnOpenExternalUrl,
                                )
                            }
                        },
                )
            }

            MainSnackbarOverlay(
                shellState = shellState,
                chromeFlags = chromeFlags,
                onAction = onAction,
                modifier =
                    Modifier.align(Alignment.BottomCenter)
                        .then(
                            if (!chromeFlags.showChrome) {
                                Modifier.navigationBarsPadding()
                            } else {
                                Modifier
                            }
                        )
                        .padding(bottom = snackbarBottomOffset)
                        .imePadding(),
            )
        }

        MainOverlaySheetsHost(
            modalStateFlow = slices.modalState,
            castState = castState,
            smartTubeState = smartTubeState,
            onAction = onAction,
            onShareEntry = onShareEntry,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
            onOpenCollectionDraw = onOpenCollectionDraw,
            onImportAntennaPod = currentOnImportAntennaPod,
        )
    }
}

private fun handleBottomBarTabSelect(
    tappedTab: AppTab,
    activeTab: AppTab,
    topKey: RocheNavKey,
    shellState: ShellUiState,
    boardsStateProvider: () -> BoardsUiState,
    scrollStates: MainScrollStateHolder,
    onAction: (MainAction) -> Unit,
    launchScroll: (suspend () -> Unit) -> Unit,
) {
    if (tappedTab != activeTab || topKey is RocheNavKey.Search) {
        onAction(MainAction.SelectTab(tappedTab))
        return
    }
    when {
        tappedTab == AppTab.SETTINGS -> onAction(MainAction.ResetSettingsToHub)
        topKey is RocheNavKey.ScopedInbox ||
            tappedTab == AppTab.LISTS && shellState.selectedCatalogCollectionId != null ->
            onAction(MainAction.SelectTab(tappedTab))
        else ->
            launchScroll { scrollStates.scrollToTop(tappedTab, shellState, boardsStateProvider) }
    }
}

internal data class MainChromeFlags(
    val showChrome: Boolean,
    val showSearchFab: Boolean,
    val showAddFab: Boolean,
) {
    val hasFab: Boolean
        get() = showSearchFab || showAddFab
}

internal fun computeChromeFlags(topKey: RocheNavKey): MainChromeFlags {
    val showChrome =
        topKey !is RocheNavKey.Reader &&
            topKey !is RocheNavKey.BoardReader &&
            topKey !is RocheNavKey.FullscreenPlayer
    val topTab = (topKey as? RocheNavKey.Tab)?.tab
    val isInboxTop = topKey is RocheNavKey.ScopedInbox || topTab == AppTab.INBOX
    val isSettingsTop = topKey is RocheNavKey.SettingsPage || topTab == AppTab.SETTINGS
    val showSearchFab = showChrome && topKey !is RocheNavKey.Search && !isSettingsTop
    val showAddFab = showSearchFab && !isInboxTop && topTab != AppTab.BOARDS
    return MainChromeFlags(
        showChrome = showChrome,
        showSearchFab = showSearchFab,
        showAddFab = showAddFab,
    )
}

internal fun resolveBarTab(topKey: RocheNavKey, shellState: ShellUiState): AppTab =
    when (topKey) {
        is RocheNavKey.Tab -> topKey.tab
        is RocheNavKey.ScopedInbox -> AppTab.INBOX
        is RocheNavKey.SettingsPage -> AppTab.SETTINGS
        else -> shellState.activeTab
    }

@Composable
internal fun rememberMainScrollStates(): MainScrollStateHolder =
    rememberSaveable(saver = MainScrollStateHolder.Saver) { MainScrollStateHolder() }

@Composable
internal fun MainDestinationScaffold(
    shellState: ShellUiState,
    slices: MainScreenSlices,
    activeAudioEntryId: String?,
    playerStateFlow: StateFlow<PodcastPlayerState>,
    castState: ChromecastUiState,
    smartTubeState: SmartTubeUiState,
    showBottomBar: Boolean,
    showSearchFab: Boolean,
    showAddFab: Boolean,
    activeTabForBar: AppTab,
    onChromeBottomHeightChange: (Int) -> Unit,
    onSelectTab: (AppTab) -> Unit,
    onAction: (MainAction) -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = LocalRocheColors.current
    Scaffold(
        modifier = Modifier.fillMaxSize().background(colors.background),
        containerColor = colors.background,
        floatingActionButton = {
            if (showSearchFab || showAddFab) {
                MainFloatingActionButtons(
                    activeTab = activeTabForBar,
                    slices = slices,
                    showSearchFab = showSearchFab,
                    showAddFab = showAddFab,
                    onAction = onAction,
                )
            }
        },
        bottomBar = {
            if (showBottomBar) {
                MainBottomBarChrome(
                    shellState = shellState,
                    activeTab = activeTabForBar,
                    activeAudioEntryId = activeAudioEntryId,
                    readerStateFlow = slices.readerState,
                    playerStateFlow = playerStateFlow,
                    castDeviceName = castState.connectedDeviceName.takeIf { castState.isConnected },
                    smartTubeState = smartTubeState,
                    onSelectTab = onSelectTab,
                    onAction = onAction,
                    modifier = Modifier.onSizeChanged { onChromeBottomHeightChange(it.height) },
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .imePadding()
        ) {
            content()
            if (shellState.isSyncing) {
                GlobalSyncActivityBanner(modifier = Modifier.align(Alignment.TopCenter))
            }
        }
    }
}

@Composable
private fun MainFloatingActionButtons(
    activeTab: AppTab,
    slices: MainScreenSlices,
    showSearchFab: Boolean,
    showAddFab: Boolean,
    onAction: (MainAction) -> Unit,
) {
    val addAction =
        when {
            !showAddFab -> {
                MainAction.OpenAddSheet()
            }
            activeTab == AppTab.LISTS -> {
                val listsActionFlow =
                    remember(slices.listsState) {
                        slices.listsState
                            .map { resolveAddFabAction(activeTab = AppTab.LISTS, listsState = it) }
                            .distinctUntilChanged()
                    }
                val initialListsAction =
                    remember(slices.listsState) {
                        resolveAddFabAction(
                            activeTab = AppTab.LISTS,
                            listsState = slices.listsState.value,
                        )
                    }
                listsActionFlow.collectAsStateWithLifecycle(initialValue = initialListsAction).value
            }
            activeTab == AppTab.QUEUE -> {
                val queueActionFlow =
                    remember(slices.queueState) {
                        slices.queueState
                            .map { resolveAddFabAction(activeTab = AppTab.QUEUE, queueState = it) }
                            .distinctUntilChanged()
                    }
                val initialQueueAction =
                    remember(slices.queueState) {
                        resolveAddFabAction(
                            activeTab = AppTab.QUEUE,
                            queueState = slices.queueState.value,
                        )
                    }
                queueActionFlow.collectAsStateWithLifecycle(initialValue = initialQueueAction).value
            }
            else -> {
                resolveAddFabAction(activeTab = activeTab)
            }
        }
    val addLabel =
        if (addAction is MainAction.OpenQuickLogSheet) {
            "Log or Add Entry"
        } else {
            SAVE_FAB_DEFAULT_LABEL
        }
    FloatingOverlayButtonStack(
        showSearchFab = showSearchFab,
        showAddFab = showAddFab,
        addFabContentDescription = addLabel,
        onOpenSearch = { onAction(MainAction.OpenSearch) },
        onOpenAddSheet = { onAction(addAction) },
    )
}

@Composable
private fun GlobalSyncActivityBanner(modifier: Modifier = Modifier) {
    val colors = LocalRocheColors.current
    LinearProgressIndicator(
        color = colors.accentBlue,
        trackColor = Color.Transparent,
        modifier = modifier.fillMaxWidth().height(2.dp).testTag("global_sync_indicator"),
    )
}

@Composable
internal fun MainBottomBarChrome(
    shellState: ShellUiState,
    activeTab: AppTab,
    activeAudioEntryId: String?,
    readerStateFlow: StateFlow<ReaderUiState>,
    playerStateFlow: StateFlow<PodcastPlayerState>,
    onSelectTab: (AppTab) -> Unit,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
    castDeviceName: String? = null,
    smartTubeState: SmartTubeUiState = SmartTubeUiState(),
) {
    Column(modifier = modifier) {
        if (smartTubeState.isCastingVideo) {
            DockedSmartTubeMiniBar(
                smartTubeState = smartTubeState,
                onAction = onAction,
            )
        }
        if (activeAudioEntryId != null) {
            DockedMiniPlayerSlot(
                activeAudioEntryId = activeAudioEntryId,
                readerStateFlow = readerStateFlow,
                playerStateFlow = playerStateFlow,
                castDeviceName = castDeviceName,
                onAction = onAction,
            )
        }
        RocheBottomBar(
            activeTab = activeTab,
            sideTabs = shellState.bottomNavTabs,
            inboxUnreadCount = shellState.inboxUnreadCount,
            onSelectTab = onSelectTab,
        )
    }
}

@Composable
private fun DockedMiniPlayerSlot(
    activeAudioEntryId: String,
    readerStateFlow: StateFlow<ReaderUiState>,
    playerStateFlow: StateFlow<PodcastPlayerState>,
    castDeviceName: String?,
    onAction: (MainAction) -> Unit,
) {
    val activeEntryFlow =
        remember(readerStateFlow, activeAudioEntryId) {
            readerStateFlow
                .map { it.resolveActivePlayerEntry(activeAudioEntryId) }
                .distinctUntilChanged()
        }
    val initialEntry =
        remember(readerStateFlow, activeAudioEntryId) {
            readerStateFlow.value.resolveActivePlayerEntry(activeAudioEntryId)
        }
    val entry by activeEntryFlow.collectAsStateWithLifecycle(initialValue = initialEntry)
    val activeEntry = entry
    if (activeEntry != null) {
        val playerState by playerStateFlow.collectAsStateWithLifecycle()
        DockedMiniPlayer(
            entry = activeEntry,
            playerState = playerState,
            castDeviceName = castDeviceName,
            onAction = onAction,
        )
    }
}

@Composable
internal fun MainSnackbarOverlay(
    shellState: ShellUiState,
    chromeFlags: MainChromeFlags,
    onAction: (MainAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val undo = shellState.undoEvent
    val banner = shellState.statusBanner
    val hasModalOpen = shellState.hasOpenModalSheet
    val accessibilityManager = LocalAccessibilityManager.current
    LaunchedEffect(undo, banner, shellState.messageSequence, hasModalOpen, accessibilityManager) {
        if ((undo != null || banner != null) && !hasModalOpen) {
            val baseTimeoutMs =
                if (undo != null) UNDO_SNACKBAR_AUTO_DISMISS_MS else STATUS_SNACKBAR_AUTO_DISMISS_MS
            val timeoutMs =
                accessibilityManager?.calculateRecommendedTimeoutMillis(
                    originalTimeoutMillis = baseTimeoutMs,
                    containsIcons = false,
                    containsText = true,
                    containsControls = undo != null,
                ) ?: baseTimeoutMs
            delay(timeoutMs)
            onAction(MainAction.DismissMessages)
        }
    }

    if (undo != null || banner != null) {
        val bottomPadding =
            when {
                chromeFlags.showSearchFab && chromeFlags.showAddFab -> 138.dp
                chromeFlags.hasFab -> 76.dp
                else -> 14.dp
            }
        UndoOrStatusSnackbar(
            message = undo?.message ?: banner.orEmpty(),
            showUndo = undo != null,
            onUndo = { onAction(MainAction.UndoLastArchive) },
            onDismiss = { onAction(MainAction.DismissMessages) },
            modifier = modifier.padding(start = 14.dp, end = 14.dp, bottom = bottomPadding),
        )
    }
}

@Composable
internal fun FloatingOverlayButtonStack(
    onOpenSearch: () -> Unit,
    onOpenAddSheet: () -> Unit,
    showSearchFab: Boolean = true,
    showAddFab: Boolean = true,
    addFabContentDescription: String = SAVE_FAB_DEFAULT_LABEL,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showSearchFab) {
            SearchFloatingActionButton(onClick = onOpenSearch)
        }
        if (showAddFab) {
            SaveFloatingActionButton(
                onClick = onOpenAddSheet,
                contentDescription = addFabContentDescription,
            )
        }
    }
}

@Composable
internal fun SearchFloatingActionButton(onClick: () -> Unit) {
    val colors = LocalRocheColors.current
    val shape = RocheShapes.Artwork
    FloatingActionButton(
        onClick = onClick,
        shape = shape,
        containerColor = colors.surfaceElevated,
        contentColor = colors.textPrimary,
        elevation =
            FloatingActionButtonDefaults.elevation(
                defaultElevation = 2.dp,
                pressedElevation = 4.dp,
            ),
        modifier =
            Modifier.size(48.dp)
                .border(width = 1.dp, color = colors.controlOutline, shape = shape)
                .semantics { contentDescription = "Search" }
                .testTag("search_fab"),
    ) {
        SearchIcon(tint = colors.textPrimary, size = 18.dp)
    }
}

@Composable
internal fun SaveFloatingActionButton(
    onClick: () -> Unit,
    contentDescription: String = SAVE_FAB_DEFAULT_LABEL,
) {
    val colors = LocalRocheColors.current
    FloatingActionButton(
        onClick = onClick,
        shape = RocheShapes.Artwork,
        containerColor = colors.accentBlueFilled,
        contentColor = Color.White,
        modifier =
            Modifier.size(52.dp)
                .semantics { this.contentDescription = contentDescription }
                .testTag("save_fab"),
    ) {
        PlusIcon(tint = Color.White, size = 20.dp)
    }
}

@Composable
private fun MainOverlaySheetsHost(
    modalStateFlow: StateFlow<ModalUiState>,
    castState: ChromecastUiState,
    smartTubeState: SmartTubeUiState,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onImportAntennaPod: () -> Unit = {},
) {
    val modalState by modalStateFlow.collectAsStateWithLifecycle()
    MainOverlaySheets(
        state = modalState,
        castState = castState,
        smartTubeState = smartTubeState,
        onAction = onAction,
        onShareEntry = onShareEntry,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
        onOpenCollectionDraw = onOpenCollectionDraw,
        onImportAntennaPod = onImportAntennaPod,
    )
}

@Composable
internal fun MainOverlaySheets(
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onImportAntennaPod: () -> Unit = {},
    castState: ChromecastUiState = ChromecastUiState(),
    smartTubeState: SmartTubeUiState = SmartTubeUiState(),
    onShareLink: (title: String, url: String) -> Unit = { _, _ -> },
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit = {},
) {
    val contextEntry = state.contextSheetEntry
    if (contextEntry != null) {
        val hasFeedSettings =
            contextEntry.feedId != null && state.feeds.any { it.id == contextEntry.feedId }
        EntryContextBottomSheet(
            entry = contextEntry,
            availableTags = state.tags.map { it.name },
            isInQueue = state.isEntryInQueue(contextEntry.id),
            isInAudioUpNext = state.isEntryInAudioUpNext(contextEntry.id),
            isDownloadingOffline = contextEntry.id in state.inFlightOfflineEntryIds,
            isSmartTubeConnected = smartTubeState.isConnected,
            hasFeedSettings = hasFeedSettings,
            onAction = onAction,
            onShareEntry = onShareEntry,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }

    if (state.activeModal.isCastPickerOpen) {
        CastPickerBottomSheet(
            castState = castState,
            smartTubeState = smartTubeState,
            onAction = onAction,
            onDismiss = { onAction(MainAction.CloseCastPicker) },
        )
    }

    if (state.activeModal.isSmartTubeRemoteOpen) {
        SmartTubeRemoteBottomSheet(
            smartTubeState = smartTubeState,
            onAction = onAction,
            onDismiss = { onAction(MainAction.CloseSmartTubeRemote) },
        )
    }

    val antennaPodModal = state.activeModal.antennaPodImport
    if (antennaPodModal != null) {
        AntennaPodImportSheet(
            state = antennaPodModal,
            onConfirmImport = { onAction(MainAction.ConfirmAntennaPodImport) },
            onChooseAnotherFile = {
                onAction(MainAction.DismissAntennaPodImport)
                onImportAntennaPod()
            },
            onDismiss = { onAction(MainAction.DismissAntennaPodImport) },
        )
    }

    val contextFeed = state.contextSheetFeed
    if (contextFeed != null) {
        val hasMoreBackfill = state.feedBackfillCursors[contextFeed.id]?.hasMore != false
        FeedContextBottomSheet(
            feed = contextFeed,
            availableTags = state.tags.map { it.name },
            isBackfilling = state.backfillingFeedId == contextFeed.id,
            hasMoreBackfill = hasMoreBackfill,
            isBackfillEnabled = state.backfillingFeedId == null && hasMoreBackfill,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }

    val addModal = state.activeModal.addUrlOrFeed
    if (addModal != null) {
        val defaultMode =
            if (addModal.preferSubscribeFeed || state.activeTab == AppTab.FEEDS) {
                AddSheetMode.SUBSCRIBE_FEED
            } else {
                AddSheetMode.WANT_TO_READ
            }
        AddUrlOrFeedBottomSheet(
            initialUrl = addModal.prefilledUrl,
            initialTitle = addModal.prefilledTitle,
            defaultMode = defaultMode,
            onDismiss = { onAction(MainAction.CloseAddSheet) },
            onSave = { url, title, tags, mode, feedType, showInInbox ->
                onAction(
                    MainAction.SaveUrlOrFeed(
                        url = url,
                        titleOverride = title,
                        tagCsv = tags,
                        mode = mode,
                        feedType = feedType,
                        showInInbox = showInInbox,
                    )
                )
            },
        )
    }

    MainCatalogOverlaySheets(
        state = state,
        onAction = onAction,
        onShareLink = onShareLink,
        onOpenCollectionDraw = onOpenCollectionDraw,
        onOpenExternalUrl = onOpenExternalUrl,
    )

    MainBoardOverlaySheets(
        state = state,
        onAction = onAction,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun MainCatalogOverlaySheets(
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenCollectionDraw: (CollectionDrawSnapshot) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val drawDialog = state.activeModal.drawNoteDialog
    if (drawDialog != null) {
        CollectionDrawNoteModalSheet(
            dialog = drawDialog,
            generator = state.catalog.generatorFor(drawDialog.collectionId),
            onAction = onAction,
        )
    }

    val activeRankSession = state.rankSession
    if (activeRankSession != null) {
        FocusedRankBottomSheet(
            session = activeRankSession,
            onAction = onAction,
        )
    }

    val catalogEntryContext = state.activeModal.catalogEntryContextTarget
    if (catalogEntryContext != null) {
        CatalogEntryContextBottomSheet(
            target = catalogEntryContext,
            state = state,
            onAction = onAction,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }

    val catalogDetailId = state.catalogDetailEntryId
    if (catalogDetailId != null) {
        CatalogDetailBottomSheet(
            entryId = catalogDetailId,
            state = state,
            onAction = onAction,
            onOpenCollectionDraw = onOpenCollectionDraw,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }

    val editingEntryId = state.editingCatalogEntryId
    if (editingEntryId != null) {
        EditEntryBottomSheet(
            entryId = editingEntryId,
            state = state,
            onAction = onAction,
        )
    }

    val quickLog = state.activeModal.quickLog
    if (quickLog != null) {
        QuickLogBottomSheet(
            defaultToWant = quickLog.defaultWant,
            targetCollectionId = quickLog.targetCollectionId,
            targetCollectionTitle = quickLog.targetCollectionTitle,
            prefillKind = quickLog.prefillKind,
            prefillTitle = quickLog.prefillTitle,
            prefillCreators = quickLog.prefillCreators,
            prefillReleaseYear = quickLog.prefillReleaseYear,
            existingEntryId = quickLog.existingEntryId,
            onAction = onAction,
        )
    }
}

@Composable
private fun MainBoardOverlaySheets(
    state: ModalUiState,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    if (state.activeModal.isAddBoardOpen) {
        AddBoardBottomSheet(
            existingBoards = state.boards,
            onDismiss = { onAction(MainAction.CloseAddBoardSheet) },
            onCreateBoard = { adapterType, sectionOrUrl, title, pollInterval ->
                onAction(
                    MainAction.CreateBoard(
                        adapterType = adapterType,
                        sectionOrUrl = sectionOrUrl,
                        title = title,
                        pollInterval = pollInterval,
                    )
                )
            },
        )
    }

    val editBoard = state.editBoardSheetBoard
    if (editBoard != null) {
        EditBoardBottomSheet(
            board = editBoard,
            isRefreshing = editBoard.id in state.refreshingBoardIds,
            onAction = onAction,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }

    val boardContextTarget = state.activeModal.boardContextTarget
    if (boardContextTarget != null) {
        val liveContextItem =
            resolveLiveBoardReaderItem(
                state,
                boardContextTarget.boardId,
                boardContextTarget.externalId,
            ) ?: boardContextTarget.item
        val editableLists =
            remember(state.catalog.lists) {
                state.catalog.lists.filter(::isEditableManualUserList)
            }
        BoardStoryContextBottomSheet(
            item = liveContextItem,
            userLists = editableLists,
            onAction = onAction,
            onShareLink = onShareLink,
            onOpenExternalUrl = onOpenExternalUrl,
        )
    }
}

@Composable
private fun MainSettingsSubpageDestination(
    page: SettingsNavKey,
    settingsStateFlow: StateFlow<SettingsUiState>,
    onAction: (MainAction) -> Unit,
    onBack: () -> Unit,
    onImportOpml: () -> Unit,
    onExportOpml: () -> Unit,
    onImportAntennaPod: () -> Unit,
    onRevealSavedBearerToken: suspend () -> String,
    castState: ChromecastUiState,
    smartTubeState: SmartTubeUiState,
) {
    val settingsState by settingsStateFlow.collectAsStateWithLifecycle()
    SettingsSubpageContent(
        page = page,
        state = settingsState,
        onAction = onAction,
        onBack = onBack,
        onImportOpml = onImportOpml,
        onExportOpml = onExportOpml,
        onImportAntennaPod = onImportAntennaPod,
        onRevealSavedBearerToken = onRevealSavedBearerToken,
        castState = castState,
        smartTubeState = smartTubeState,
    )
}

@Composable
private fun MainScopedInboxDestination(
    scopedKey: RocheNavKey.ScopedInbox,
    inboxStateFlow: StateFlow<InboxUiState>,
    activeAudioEntryId: String?,
    scrollStates: MainScrollStateHolder,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val inboxState by inboxStateFlow.collectAsStateWithLifecycle()
    InboxTabContent(
        state = inboxState,
        onAction = onAction,
        listState = scrollStates.lazyListState(scopedInboxScrollKey(scopedKey)),
        activeAudioEntryId = activeAudioEntryId,
        entries = inboxState.entriesForScope(scopedKey.feedId, scopedKey.tag),
        selectedFeedId = scopedKey.feedId,
        selectedTag = scopedKey.tag,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun MainSearchDestination(
    searchStateFlow: StateFlow<SearchUiState>,
    activeAudioEntryId: String?,
    scrollStates: MainScrollStateHolder,
    onAction: (MainAction) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by searchStateFlow.collectAsStateWithLifecycle()
    val normalizedQuery = state.searchQuery.trim().lowercase()
    val searchListState = scrollStates.lazyListState(SEARCH_SCROLL_STATE_KEY)
    var lastScrolledQuery by remember { mutableStateOf(normalizedQuery) }
    LaunchedEffect(normalizedQuery) {
        if (normalizedQuery != lastScrolledQuery) {
            lastScrolledQuery = normalizedQuery
            searchListState.scrollToItem(0)
        }
    }
    SearchOverlay(
        state = state,
        onAction = onAction,
        listState = searchListState,
        isSearchActive = state.isSearchOpen,
        activeAudioEntryId = activeAudioEntryId,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun MainReaderDestination(
    readerKey: RocheNavKey.Reader,
    readerStateFlow: StateFlow<ReaderUiState>,
    playerStateFlow: StateFlow<PodcastPlayerState>,
    isSmartTubeConnected: Boolean,
    onOpenVideo: (SmartTubeVideoRequest) -> Unit,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by readerStateFlow.collectAsStateWithLifecycle()
    val targetEntry =
        state.activeReaderEntry?.takeIf { it.id == readerKey.entryId }
            ?: state.entryById[readerKey.entryId]
    if (targetEntry != null) {
        ReaderView(
            entry = targetEntry,
            settings = state.settings,
            isHydrating = state.isReaderHydrating,
            contentResetSeq = state.readerContentResetSeq,
            isDownloadingOffline = targetEntry.id in state.inFlightOfflineEntryIds,
            isInAudioUpNext = state.isEntryInAudioUpNext(targetEntry.id),
            catalogReleaseYear = targetEntry.releaseYear,
            playerStateFlow = playerStateFlow,
            isSmartTubeConnected = isSmartTubeConnected,
            onOpenVideo = onOpenVideo,
            onAction = onAction,
            onShareEntry = onShareEntry,
            onOpenExternalUrl = onOpenExternalUrl,
            backLabel = readerBackLabel(state),
        )
    }
}

@Composable
private fun MainBoardReaderDestination(
    boardKey: RocheNavKey.BoardReader,
    boardsStateFlow: StateFlow<BoardsUiState>,
    onAction: (MainAction) -> Unit,
    onShareLink: (title: String, url: String) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val state by boardsStateFlow.collectAsStateWithLifecycle()
    val retained = state.retainedBoardReader?.takeIf { it.key == boardKey }
    val effectiveBoard = state.boards.firstOrNull { it.id == boardKey.boardId } ?: retained?.board
    val effectiveItem =
        resolveLiveBoardReaderItem(state, boardKey.boardId, boardKey.externalId) ?: retained?.item
    val effectiveReaderState =
        state.readerState?.takeIf {
            it.boardId == boardKey.boardId && it.externalId == boardKey.externalId
        }
            ?: retained?.readerState
            ?: BoardReaderUiState(
                boardId = boardKey.boardId,
                externalId = boardKey.externalId,
                initialItem = effectiveItem,
                isLoading = false,
            )
    BoardReaderScreen(
        board = effectiveBoard,
        item = effectiveItem,
        readerState = effectiveReaderState,
        settings = state.settings,
        onAction = onAction,
        onShareLink = onShareLink,
        onOpenExternalUrl = onOpenExternalUrl,
    )
}

@Composable
private fun MainPlayerDestination(
    playerKey: RocheNavKey.FullscreenPlayer,
    readerStateFlow: StateFlow<ReaderUiState>,
    modalStateFlow: StateFlow<ModalUiState>,
    playerStateFlow: StateFlow<PodcastPlayerState>,
    castDeviceName: String?,
    onAction: (MainAction) -> Unit,
    onShareEntry: (InboxEntry) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val readerState by readerStateFlow.collectAsStateWithLifecycle()
    val playerModalFlow =
        remember(modalStateFlow) {
            modalStateFlow
                .map { it.activeModal.isPlayerSpeedOpen to it.activeModal.playerDrawerTab }
                .distinctUntilChanged()
        }
    val initialPlayerModal =
        remember(modalStateFlow) {
            modalStateFlow.value.let {
                it.activeModal.isPlayerSpeedOpen to it.activeModal.playerDrawerTab
            }
        }
    val playerModal by
        playerModalFlow.collectAsStateWithLifecycle(initialValue = initialPlayerModal)
    val playerState by playerStateFlow.collectAsStateWithLifecycle()
    val targetEntry =
        readerState.resolveActivePlayerEntry(playerKey.entryId)
            ?: readerState.entryById[playerKey.entryId]
    if (targetEntry != null) {
        val resolvedFeed =
            readerState.resolveActivePlayerFeed(playerState.currentEntryId)
                ?: targetEntry.feedId?.let { fid ->
                    readerState.feeds.firstOrNull { it.id == fid }
                }
        val upNextAudioEntries =
            remember(readerState.queueEntries, targetEntry.id) {
                readerState.queueEntries.filter { it.id != targetEntry.id }
            }
        FullscreenPodcastPlayer(
            entry = targetEntry,
            feed = resolvedFeed,
            playerState = playerState,
            upNextAudioEntries = upNextAudioEntries,
            isEntryDownloading = targetEntry.id in readerState.inFlightOfflineEntryIds,
            onAction = onAction,
            onShareEntry = onShareEntry,
            onOpenExternalUrl = onOpenExternalUrl,
            isSpeedSheetOpen = playerModal.first,
            activeDrawerTab = playerModal.second,
            castDeviceName = castDeviceName,
        )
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
) {
    when (tab) {
        AppTab.HOME -> {
            val state by slices.homeState.collectAsStateWithLifecycle()
            HomeTabContent(
                state = state,
                onAction = onAction,
                scrollState = scrollStates.scrollState("home"),
                activeAudioEntryId = activeAudioEntryId,
                onOpenExternalUrl = onOpenExternalUrl,
                onOpenCollectionDraw = onOpenCollectionDraw,
            )
        }
        AppTab.INBOX -> {
            val state by slices.inboxState.collectAsStateWithLifecycle()
            InboxTabContent(
                state = state,
                onAction = onAction,
                listState =
                    scrollStates.lazyListState(
                        "inbox:filter:${state.activeFilter.name}:${state.activeFormatFilter.name}"
                    ),
                activeAudioEntryId = activeAudioEntryId,
                entries = state.unscopedInboxEntries,
                selectedFeedId = null,
                selectedTag = null,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        AppTab.QUEUE -> {
            val state by slices.queueState.collectAsStateWithLifecycle()
            QueueTabContent(
                state = state,
                onAction = onAction,
                listState = scrollStates.lazyListState("queue"),
                activeAudioEntryId = activeAudioEntryId,
                isAudioPlaying = isAudioPlaying,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        AppTab.STARRED -> {
            val state by slices.starredState.collectAsStateWithLifecycle()
            StarredTabContent(
                state = state,
                onAction = onAction,
                listState = scrollStates.lazyListState("starred"),
                activeAudioEntryId = activeAudioEntryId,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        AppTab.FEEDS -> {
            val state by slices.feedsState.collectAsStateWithLifecycle()
            FeedsAndTagsTabContent(
                state = state,
                onAction = onAction,
                scrollState = scrollStates.scrollState("feeds"),
            )
        }
        AppTab.BOARDS -> {
            val state by slices.boardsState.collectAsStateWithLifecycle()
            BoardsTabContent(
                state = state,
                onAction = onAction,
                onOpenExternalUrl = onOpenExternalUrl,
                listState = scrollStates.lazyListState(boardScrollKey(state)),
            )
        }
        AppTab.OFFLINE -> {
            val state by slices.offlineState.collectAsStateWithLifecycle()
            OfflineTabContent(
                state = state,
                onAction = onAction,
                listState = scrollStates.lazyListState("offline"),
            )
        }
        AppTab.LISTS -> {
            val state by slices.listsState.collectAsStateWithLifecycle()
            MediaCompanionScreen(
                state = state,
                onAction = onAction,
                listState = scrollStates.lazyListState(listsDetailScrollKey(state)),
                overviewScrollState = scrollStates.scrollState("lists:overview"),
                onOpenCollectionDraw = onOpenCollectionDraw,
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        AppTab.DIARY -> {
            val state by slices.diaryState.collectAsStateWithLifecycle()
            DiaryScreen(
                state = state,
                onAction = onAction,
                listState = scrollStates.lazyListState("diary"),
                onOpenExternalUrl = onOpenExternalUrl,
            )
        }
        AppTab.SETTINGS -> {
            val state by slices.settingsState.collectAsStateWithLifecycle()
            SettingsTabContent(state = state, onAction = onAction)
        }
    }
}

internal fun resolveAddFabAction(
    activeTab: AppTab,
    listsState: ListsUiState = ListsUiState(),
    queueState: QueueUiState = QueueUiState(),
): MainAction =
    when (activeTab) {
        AppTab.BOARDS -> MainAction.OpenAddBoardSheet
        AppTab.LISTS -> resolveListsFabAction(listsState)
        AppTab.DIARY -> MainAction.OpenQuickLogSheet(defaultToWant = false)
        AppTab.STARRED ->
            MainAction.OpenQuickLogSheet(
                defaultToWant = false,
                targetCollectionId = STARRED_COLLECTION_ID,
                targetCollectionTitle = "Starred",
            )
        AppTab.QUEUE -> resolveQueueFabAction(queueState)
        else -> MainAction.OpenAddSheet()
    }

private fun resolveListsFabAction(state: ListsUiState): MainAction {
    val activeList =
        state.selectedCatalogCollectionId?.let { id ->
            state.catalog.lists.firstOrNull { it.collectionId == id }
        }
    val editable = isEditableManualUserList(activeList)
    return MainAction.OpenQuickLogSheet(
        defaultToWant = false,
        targetCollectionId = activeList?.collectionId?.takeIf { editable },
        targetCollectionTitle = activeList?.title?.takeIf { editable },
        prefillKind = EntryKind.inferForCollection(activeList),
    )
}

private fun resolveQueueFabAction(state: QueueUiState): MainAction {
    val activeQueue =
        resolveActiveWantQueue(
            queues = state.catalog.wantQueues,
            selectedId = state.selectedWantCollectionId,
        )
    return if (activeQueue != null && activeQueue.collectionId != WANT_TO_READ_COLLECTION_ID) {
        MainAction.OpenQuickLogSheet(
            defaultToWant = true,
            prefillKind = EntryKind.inferForCollection(activeQueue),
        )
    } else {
        MainAction.OpenAddSheet()
    }
}

internal fun scopedInboxScrollKey(key: RocheNavKey.ScopedInbox): String =
    when {
        key.feedId != null -> "inbox:feed:${key.feedId}"
        key.tag != null -> "inbox:tag:${key.tag}"
        else -> "inbox:scoped"
    }

internal fun listsDetailScrollKey(selectedCatalogCollectionId: String?): String =
    "lists:${selectedCatalogCollectionId ?: "default"}"

internal fun listsDetailScrollKey(state: ListsUiState): String =
    listsDetailScrollKey(state.selectedCatalogCollectionId)

internal fun boardScrollKey(state: BoardsUiState): String =
    "boards:${state.activeBoardId ?: "none"}:${state.streamFilter.name}"

internal fun readerBackLabel(state: ReaderUiState): String =
    when {
        state.isSearchOpen -> "← Search"
        state.activeTab == AppTab.HOME -> "← Home"
        state.activeTab == AppTab.BOARDS -> "← Boards"
        state.activeTab == AppTab.QUEUE -> "← Queue"
        state.activeTab == AppTab.STARRED -> "← Starred"
        state.activeTab == AppTab.OFFLINE -> "← Offline"
        state.activeTab == AppTab.LISTS -> "← Lists"
        state.activeTab == AppTab.DIARY -> "← Diary"
        state.selectedFeedId != null -> "← ${state.selectedFeedTitle ?: "Feed"}"
        state.selectedTag != null -> "← #${state.selectedTag}"
        else -> "← Inbox"
    }

@Serializable
internal data class SavedLazyListPosition(
    val firstVisibleItemIndex: Int = 0,
    val firstVisibleItemScrollOffset: Int = 0,
)

@Serializable
internal data class SavedScrollStateSnapshot(
    val lazyPositions: Map<String, SavedLazyListPosition> = emptyMap(),
    val scrollOffsets: Map<String, Int> = emptyMap(),
)

internal class MainScrollStateHolder(
    initialLazyPositions: Map<String, Pair<Int, Int>> = emptyMap(),
    initialScrollOffsets: Map<String, Int> = emptyMap(),
) {
    internal val lazyStates =
        mutableMapOf<String, LazyListState>().apply {
            initialLazyPositions.forEach { (key, pos) ->
                put(key, LazyListState(pos.first, pos.second))
            }
        }
    internal val scrollStates =
        mutableMapOf<String, ScrollState>().apply {
            initialScrollOffsets.forEach { (key, offset) -> put(key, ScrollState(offset)) }
        }

    fun lazyListState(key: String): LazyListState = lazyStates.getOrPut(key) { LazyListState() }

    fun scrollState(key: String): ScrollState = scrollStates.getOrPut(key) { ScrollState(0) }

    suspend fun scrollToTop(
        tab: AppTab,
        shellState: ShellUiState,
        boardsStateProvider: () -> BoardsUiState = { BoardsUiState() },
    ) {
        when (tab) {
            AppTab.HOME -> scrollState("home").animateScrollTo(0)
            AppTab.INBOX ->
                lazyListState(
                        "inbox:filter:${shellState.activeFilter.name}:${shellState.activeFormatFilter.name}"
                    )
                    .animateScrollToItem(0)
            AppTab.QUEUE -> lazyListState("queue").animateScrollToItem(0)
            AppTab.STARRED -> lazyListState("starred").animateScrollToItem(0)
            AppTab.FEEDS -> scrollState("feeds").animateScrollTo(0)
            AppTab.BOARDS ->
                lazyListState(boardScrollKey(boardsStateProvider())).animateScrollToItem(0)
            AppTab.OFFLINE -> lazyListState("offline").animateScrollToItem(0)
            AppTab.LISTS -> scrollListsToTop(shellState.selectedCatalogCollectionId)
            AppTab.DIARY -> lazyListState("diary").animateScrollToItem(0)
            AppTab.SETTINGS -> Unit
        }
    }

    private suspend fun scrollListsToTop(selectedCatalogCollectionId: String?) {
        if (selectedCatalogCollectionId == null) {
            scrollState("lists:overview").animateScrollTo(0)
        } else {
            lazyListState(listsDetailScrollKey(selectedCatalogCollectionId)).animateScrollToItem(0)
        }
    }

    internal fun toSavedSnapshot(): SavedScrollStateSnapshot =
        SavedScrollStateSnapshot(
            lazyPositions =
                lazyStates
                    .filterKeys { key ->
                        key != SEARCH_SCROLL_STATE_KEY &&
                            !key.startsWith("$SEARCH_SCROLL_STATE_KEY:")
                    }
                    .mapValues { (_, state) ->
                        SavedLazyListPosition(
                            firstVisibleItemIndex = state.firstVisibleItemIndex,
                            firstVisibleItemScrollOffset = state.firstVisibleItemScrollOffset,
                        )
                    },
            scrollOffsets = scrollStates.mapValues { (_, state) -> state.value },
        )

    companion object {
        val Saver: Saver<MainScrollStateHolder, Bundle> =
            Saver(
                save = { holder ->
                    encodeToSavedState(
                        SavedScrollStateSnapshot.serializer(),
                        holder.toSavedSnapshot(),
                    )
                },
                restore = { savedState ->
                    fromSavedSnapshot(
                        decodeFromSavedState(SavedScrollStateSnapshot.serializer(), savedState)
                    )
                },
            )

        internal fun fromSavedSnapshot(snapshot: SavedScrollStateSnapshot): MainScrollStateHolder =
            MainScrollStateHolder(
                initialLazyPositions =
                    snapshot.lazyPositions.mapValues { (_, pos) ->
                        pos.firstVisibleItemIndex to pos.firstVisibleItemScrollOffset
                    },
                initialScrollOffsets = snapshot.scrollOffsets,
            )
    }
}

private const val SAVE_FAB_DEFAULT_LABEL = "Save URL or Feed"
private const val STATUS_SNACKBAR_AUTO_DISMISS_MS = 4_000L
private const val UNDO_SNACKBAR_AUTO_DISMISS_MS = 7_000L
internal const val SEARCH_SCROLL_STATE_KEY = "search"
