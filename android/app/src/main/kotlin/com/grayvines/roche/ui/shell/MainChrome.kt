package com.grayvines.roche.ui.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.catalog.inferQuickLogKindForCollection
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.playback.PodcastPlayerState
import com.grayvines.roche.playback.cast.CastHandoffLogic
import com.grayvines.roche.playback.cast.ChromecastUiState
import com.grayvines.roche.playback.smarttube.SmartTubeUiState
import com.grayvines.roche.ui.boards.BoardsUiState
import com.grayvines.roche.ui.catalog.isEditableManualUserList
import com.grayvines.roche.ui.components.LocalContentPaneWidthDp
import com.grayvines.roche.ui.components.LocalHasLiveSyncProgressBanner
import com.grayvines.roche.ui.components.PlusIcon
import com.grayvines.roche.ui.components.RocheBottomBar
import com.grayvines.roche.ui.components.RocheVerticalRevealVisibility
import com.grayvines.roche.ui.components.SearchIcon
import com.grayvines.roche.ui.components.SyncProgressBanner
import com.grayvines.roche.ui.components.UndoOrStatusSnackbar
import com.grayvines.roche.ui.components.rememberLastNonNull
import com.grayvines.roche.ui.components.syncProgressAccentColor
import com.grayvines.roche.ui.player.DockedChromecastMiniBar
import com.grayvines.roche.ui.player.DockedMiniPlayerSlot
import com.grayvines.roche.ui.player.DockedSmartTubeMiniBar
import com.grayvines.roche.ui.queue.resolveActiveWantQueue
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.theme.LocalRocheColors
import com.grayvines.roche.ui.theme.RocheShapes
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private const val SAVE_FAB_DEFAULT_LABEL = "Save URL or Feed"
internal const val STATUS_SNACKBAR_AUTO_DISMISS_MS = 4_000L
internal const val UNDO_SNACKBAR_AUTO_DISMISS_MS = 7_000L
internal const val BATCH_UNDO_SNACKBAR_AUTO_DISMISS_MS = 15_000L
private const val GLOBAL_SYNC_PROGRESS_ANIM_MS = 220

internal fun resolveSnackbarAutoDismissMs(undo: UndoActionEvent?): Long =
    when (undo?.kind) {
        is UndoActionKind.RestoreBatchArchive -> BATCH_UNDO_SNACKBAR_AUTO_DISMISS_MS
        null -> STATUS_SNACKBAR_AUTO_DISMISS_MS
        else -> UNDO_SNACKBAR_AUTO_DISMISS_MS
    }

internal data class MainChromeFlags(
    val showChrome: Boolean,
    val showSearchFab: Boolean,
    val showAddFab: Boolean,
    val showSyncProgressBanner: Boolean = showChrome,
) {
    val hasFab: Boolean
        get() = showSearchFab || showAddFab
}

internal fun computeChromeFlags(topKey: RocheNavKey): MainChromeFlags {
    val showChrome =
        topKey !is RocheNavKey.Reader &&
            topKey !is RocheNavKey.BoardReader &&
            topKey !is RocheNavKey.CatalogDetail &&
            topKey !is RocheNavKey.FullscreenPlayer
    val topTab = (topKey as? RocheNavKey.Tab)?.tab
    val isInboxTop = topKey is RocheNavKey.ScopedInbox || topTab == AppTab.INBOX
    val isSettingsTop = topKey is RocheNavKey.SettingsPage || topTab == AppTab.SETTINGS
    val isOnSettingsServerPage = topKey == RocheNavKey.SettingsPage(SettingsNavKey.Server)
    val showSearchFab = showChrome && topKey !is RocheNavKey.Search && !isSettingsTop
    val showAddFab = showSearchFab && !isInboxTop && topTab != AppTab.BOARDS
    return MainChromeFlags(
        showChrome = showChrome,
        showSearchFab = showSearchFab,
        showAddFab = showAddFab,
        showSyncProgressBanner = showChrome && !isOnSettingsServerPage,
    )
}

internal fun resolveBarTab(topKey: RocheNavKey, shellState: ShellUiState): AppTab =
    when (topKey) {
        is RocheNavKey.Tab -> topKey.tab
        is RocheNavKey.ScopedInbox -> AppTab.INBOX
        is RocheNavKey.SettingsPage -> AppTab.SETTINGS
        else -> shellState.activeTab
    }

internal fun handleBottomBarTabSelect(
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

@Composable
internal fun MainDestinationScaffold(
    shellState: ShellUiState,
    slices: MainScreenSlices,
    activeAudioEntryIdProvider: () -> String?,
    playerStateFlowProvider: () -> StateFlow<PodcastPlayerState>,
    castStateProvider: () -> ChromecastUiState,
    smartTubeStateProvider: () -> SmartTubeUiState,
    chromeFlags: MainChromeFlags,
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
            if (chromeFlags.hasFab) {
                MainFloatingActionButtons(
                    activeTab = activeTabForBar,
                    slices = slices,
                    showSearchFab = chromeFlags.showSearchFab,
                    showAddFab = chromeFlags.showAddFab,
                    onAction = onAction,
                )
            }
        },
        bottomBar = {
            if (chromeFlags.showChrome) {
                val castState = castStateProvider()
                MainBottomBarChrome(
                    shellState = shellState,
                    activeTab = activeTabForBar,
                    activeAudioEntryId = activeAudioEntryIdProvider(),
                    readerStateFlow = slices.readerState,
                    playerStateFlow = playerStateFlowProvider(),
                    castState = castState,
                    smartTubeState = smartTubeStateProvider(),
                    onSelectTab = onSelectTab,
                    onAction = onAction,
                    modifier = Modifier.onSizeChanged { onChromeBottomHeightChange(it.height) },
                )
            }
        },
    ) { innerPadding ->
        MainScaffoldContentBody(
            innerPadding = innerPadding,
            isSyncing = shellState.isSyncing,
            syncProgress = shellState.syncProgress,
            showSyncProgressBanner =
                shellState.syncProgress.isActive && chromeFlags.showSyncProgressBanner,
            onCancelSync = { onAction(MainAction.CancelSync) },
            content = content,
        )
    }
}

@Composable
private fun MainScaffoldContentBody(
    innerPadding: PaddingValues,
    isSyncing: Boolean,
    syncProgress: SyncProgressState,
    showSyncProgressBanner: Boolean,
    onCancelSync: () -> Unit,
    content: @Composable () -> Unit,
) {
    val displayedProgress = rememberLastNonNull(syncProgress.takeIf { it.isActive }) ?: syncProgress
    CompositionLocalProvider(LocalHasLiveSyncProgressBanner provides showSyncProgressBanner) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .imePadding()
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                RocheVerticalRevealVisibility(visible = showSyncProgressBanner) {
                    SyncProgressBanner(
                        progress = displayedProgress,
                        onCancel = onCancelSync,
                        announcePhaseChanges = showSyncProgressBanner,
                        modifier = Modifier.padding(top = if (isSyncing) 2.dp else 0.dp),
                    )
                }
                BoxWithConstraints(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    CompositionLocalProvider(
                        LocalContentPaneWidthDp provides maxWidth.value.toInt()
                    ) {
                        content()
                    }
                }
            }
            if (isSyncing) {
                GlobalSyncActivityBanner(
                    syncProgress = syncProgress,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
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
    val addAction = rememberCurrentAddFabAction(activeTab, slices, showAddFab)
    val addLabel =
        when (addAction) {
            MainAction.OpenCreateListSheet -> "Create New List"
            is MainAction.OpenQuickLogSheet -> "Log or Add Entry"
            else -> SAVE_FAB_DEFAULT_LABEL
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
private fun rememberCurrentAddFabAction(
    activeTab: AppTab,
    slices: MainScreenSlices,
    showAddFab: Boolean,
): MainAction =
    when {
        !showAddFab -> MainAction.OpenAddSheet()
        activeTab == AppTab.LISTS -> rememberListsAddFabAction(slices.listsState)
        activeTab == AppTab.QUEUE -> rememberQueueAddFabAction(slices.queueState)
        else -> resolveAddFabAction(activeTab = activeTab)
    }

@Composable
private fun rememberListsAddFabAction(listsStateFlow: StateFlow<ListsUiState>): MainAction {
    val actionFlow =
        remember(listsStateFlow) {
            listsStateFlow
                .map { resolveAddFabAction(activeTab = AppTab.LISTS, listsState = it) }
                .distinctUntilChanged()
        }
    val initial =
        remember(listsStateFlow) {
            resolveAddFabAction(activeTab = AppTab.LISTS, listsState = listsStateFlow.value)
        }
    return actionFlow.collectAsStateWithLifecycle(initialValue = initial).value
}

@Composable
private fun rememberQueueAddFabAction(queueStateFlow: StateFlow<QueueUiState>): MainAction {
    val actionFlow =
        remember(queueStateFlow) {
            queueStateFlow
                .map { resolveAddFabAction(activeTab = AppTab.QUEUE, queueState = it) }
                .distinctUntilChanged()
        }
    val initial =
        remember(queueStateFlow) {
            resolveAddFabAction(activeTab = AppTab.QUEUE, queueState = queueStateFlow.value)
        }
    return actionFlow.collectAsStateWithLifecycle(initialValue = initial).value
}

@Composable
private fun GlobalSyncActivityBanner(
    syncProgress: SyncProgressState,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRocheColors.current
    val barColor = syncProgressAccentColor(syncProgress.phase, colors)
    val indicatorModifier = modifier.fillMaxWidth().height(2.dp).testTag("global_sync_indicator")
    val targetFraction =
        syncProgress.overallFraction
            ?.takeIf { syncProgress.isActive && it.isFinite() }
            ?.coerceIn(0f, 1f)
    if (targetFraction != null) {
        val animatedFraction by
            animateFloatAsState(
                targetValue = targetFraction,
                animationSpec = tween(durationMillis = GLOBAL_SYNC_PROGRESS_ANIM_MS),
                label = "global_sync_progress",
            )
        LinearProgressIndicator(
            progress = { animatedFraction },
            color = barColor,
            trackColor = Color.Transparent,
            drawStopIndicator = {},
            gapSize = 0.dp,
            modifier = indicatorModifier,
        )
    } else {
        LinearProgressIndicator(
            color = barColor,
            trackColor = Color.Transparent,
            modifier = indicatorModifier,
        )
    }
}

internal fun shouldShowExternalCastBar(
    castState: ChromecastUiState,
    activeAudioEntryId: String?,
    activeAudioRemoteUrl: String? = null,
): Boolean {
    if (!castState.hasActiveRemoteMedia) return false
    if (activeAudioEntryId == null) return true
    val remote = castState.remoteMedia ?: return false
    return CastHandoffLogic.hasConflictingRemoteMedia(
        localMediaId = activeAudioEntryId,
        localRemoteAudioUrl = activeAudioRemoteUrl,
        remoteMediaId = remote.mediaId,
        remoteContentId = remote.contentId,
        remoteHasActiveMedia = remote.isActive,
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
    castState: ChromecastUiState = ChromecastUiState(),
    smartTubeState: SmartTubeUiState = SmartTubeUiState(),
) {
    val castDeviceName = castState.connectedDeviceName.takeIf { castState.isConnected }
    val showExternalCastBar = shouldShowExternalCastBar(castState, activeAudioEntryId)
    val displayedAudioId = rememberLastNonNull(activeAudioEntryId)
    val displayedSmartTube = rememberLastNonNull(smartTubeState.takeIf { it.isCastingVideo })
    val displayedCastRemote = rememberLastNonNull(castState.takeIf { showExternalCastBar })
    Column(modifier = modifier) {
        RocheVerticalRevealVisibility(
            visible = smartTubeState.isCastingVideo,
            edge = Alignment.Bottom,
        ) {
            if (displayedSmartTube != null) {
                DockedSmartTubeMiniBar(
                    smartTubeState = displayedSmartTube,
                    onAction = onAction,
                    isInteractive = smartTubeState.isCastingVideo,
                )
            }
        }
        RocheVerticalRevealVisibility(
            visible = showExternalCastBar,
            edge = Alignment.Bottom,
        ) {
            if (displayedCastRemote != null) {
                DockedChromecastMiniBar(
                    castState = displayedCastRemote,
                    onAction = onAction,
                    isInteractive = showExternalCastBar,
                )
            }
        }
        RocheVerticalRevealVisibility(
            visible = activeAudioEntryId != null,
            edge = Alignment.Bottom,
        ) {
            if (displayedAudioId != null) {
                DockedMiniPlayerSlot(
                    activeAudioEntryId = displayedAudioId,
                    readerStateFlow = readerStateFlow,
                    playerStateFlow = playerStateFlow,
                    castDeviceName = if (showExternalCastBar) null else castDeviceName,
                    isInteractive = activeAudioEntryId != null,
                    onAction = onAction,
                )
            }
        }
        RocheBottomBar(
            activeTab = activeTab,
            sideTabs = shellState.bottomNavTabs,
            inboxUnreadCount = shellState.inboxUnreadCount,
            onSelectTab = onSelectTab,
        )
    }
}

private data class RetainedSnackbarPayload(
    val message: String,
    val showUndo: Boolean,
)

@Composable
private fun rememberRetainedSnackbarPayload(
    undo: UndoActionEvent?,
    banner: String?,
): RetainedSnackbarPayload? {
    val currentPayload =
        when {
            undo != null -> RetainedSnackbarPayload(message = undo.message, showUndo = true)
            banner != null -> RetainedSnackbarPayload(message = banner, showUndo = false)
            else -> null
        }
    return rememberLastNonNull(currentPayload)
}

private fun resolveSnackbarBottomPadding(chromeFlags: MainChromeFlags) =
    when {
        chromeFlags.showSearchFab && chromeFlags.showAddFab -> 140.dp
        chromeFlags.hasFab -> 80.dp
        else -> 14.dp
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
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
    val hasMessage = undo != null || banner != null
    val displayed = rememberRetainedSnackbarPayload(undo = undo, banner = banner)
    LaunchedEffect(undo, banner, shellState.messageSequence, hasModalOpen, accessibilityManager) {
        if (hasMessage && !hasModalOpen) {
            val baseTimeoutMs = resolveSnackbarAutoDismissMs(undo)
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

    val motion = MaterialTheme.motionScheme
    val bottomPadding = resolveSnackbarBottomPadding(chromeFlags)
    AnimatedVisibility(
        visible = hasMessage && displayed != null,
        enter =
            slideInVertically(
                animationSpec = motion.fastSpatialSpec(),
                initialOffsetY = { it / 2 },
            ) + fadeIn(animationSpec = motion.fastEffectsSpec()),
        exit = fadeOut(animationSpec = motion.fastEffectsSpec()),
        modifier = modifier.padding(start = 14.dp, end = 14.dp, bottom = bottomPadding),
    ) {
        if (displayed != null) {
            UndoOrStatusSnackbar(
                message = displayed.message,
                showUndo = displayed.showUndo,
                onUndo = { onAction(MainAction.UndoLastArchive) },
                onDismiss = { onAction(MainAction.DismissMessages) },
                resetKey = shellState.messageSequence,
                isInteractive = hasMessage,
            )
        }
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
    val haptic = LocalHapticFeedback.current
    val shape = RocheShapes.Control
    FloatingActionButton(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
            onClick()
        },
        shape = shape,
        containerColor = colors.surfaceElevated,
        contentColor = colors.textPrimary,
        elevation =
            FloatingActionButtonDefaults.elevation(
                defaultElevation = 3.dp,
                pressedElevation = 6.dp,
            ),
        modifier =
            Modifier.size(48.dp)
                .border(width = 1.dp, color = colors.controlOutline, shape = shape)
                .semantics { contentDescription = "Search" }
                .testTag("search_fab"),
    ) {
        SearchIcon(tint = colors.textPrimary, size = 19.dp)
    }
}

@Composable
internal fun SaveFloatingActionButton(
    onClick: () -> Unit,
    contentDescription: String = SAVE_FAB_DEFAULT_LABEL,
) {
    val colors = LocalRocheColors.current
    val haptic = LocalHapticFeedback.current
    FloatingActionButton(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
            onClick()
        },
        shape = RocheShapes.Card,
        containerColor = colors.accentBlueFilled,
        contentColor = Color.White,
        elevation =
            FloatingActionButtonDefaults.elevation(
                defaultElevation = 4.dp,
                pressedElevation = 7.dp,
            ),
        modifier =
            Modifier.size(56.dp)
                .semantics { this.contentDescription = contentDescription }
                .testTag("save_fab"),
    ) {
        PlusIcon(tint = Color.White, size = 22.dp)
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
    val selectedId = state.selectedCatalogCollectionId ?: return MainAction.OpenCreateListSheet
    val activeList =
        state.catalog.lists.firstOrNull { it.collectionId == selectedId }
            ?: return MainAction.OpenQuickLogSheet(defaultToWant = false)
    val editable = isEditableManualUserList(activeList)
    return MainAction.OpenQuickLogSheet(
        defaultToWant = false,
        targetCollectionId = activeList.collectionId.takeIf { editable },
        targetCollectionTitle = activeList.title.takeIf { editable },
        prefillKind = EntryKind.inferQuickLogKindForCollection(activeList),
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
            prefillKind = EntryKind.inferQuickLogKindForCollection(activeQueue),
        )
    } else {
        MainAction.OpenAddSheet()
    }
}
