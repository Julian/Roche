package com.grayvines.roche.ui.shell

import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.feeds.YoutubeBackfillCursor
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.sync.SyncProgressState
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.HeadlineFont
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.TagItem
import com.grayvines.roche.model.ThemeMode
import com.grayvines.roche.ui.catalog.CatalogCollectionUiState
import com.grayvines.roche.ui.diary.DiaryUiState
import com.grayvines.roche.ui.inbox.EntryProjections
import com.grayvines.roche.ui.inbox.FeedProjections
import com.grayvines.roche.ui.inbox.OfflineCacheSizes
import com.grayvines.roche.ui.inbox.resolveVisible
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private data class ShellSettingsKey(
    val themeMode: ThemeMode,
    val headlineFont: HeadlineFont,
    val readerFontScale: Float,
    val bottomNavTabs: List<AppTab>,
)

private data class ShellTransientKey(
    val activeFilter: InboxFilter,
    val activeFormatFilter: InboxFormatFilter,
    val selectedCatalogCollectionId: String?,
    val selectedWantCollectionId: String?,
    val isSyncing: Boolean,
    val activeModal: ActiveModalSheet?,
    val undoEvent: UndoActionEvent?,
    val statusBanner: String?,
    val messageSequence: Long,
)

private data class ShellNavKey(
    val activeTab: AppTab,
    val selectedTag: String?,
    val selectedFeedId: String?,
    val scopeOriginTab: AppTab?,
    val activeSettingsSubpage: SettingsNavKey?,
    val isPlayerFullscreenOpen: Boolean,
)

private data class ShellRuntimeFlags(
    val isSyncActive: Boolean,
    val syncProgress: SyncProgressState,
    val hasActiveRankSession: Boolean,
)

private data class HomeCoreKey(
    val entryProjections: EntryProjections,
    val inProgressItems: List<InProgressItem>,
    val catalog: CatalogSnapshot,
)

private data class InboxNavScopeKey(
    val selectedTag: String?,
    val selectedFeedId: String?,
    val scopeOriginTab: AppTab?,
)

private data class InboxTransientKey(
    val refreshingFeedIds: Set<String>,
    val isSyncing: Boolean,
    val backfillingFeedId: String?,
    val feedBackfillCursors: Map<String, YoutubeBackfillCursor>,
)

private data class QueueCoreKey(
    val entryById: Map<String, InboxEntry>,
    val audioQueueEntryIds: List<String>,
    val queueEntries: List<InboxEntry>,
    val inProgressItems: List<InProgressItem>,
    val catalog: CatalogSnapshot,
    val readableEntryIds: Set<String>,
)

private data class StarredCoreKey(
    val starredEntries: List<InboxEntry>,
    val entryById: Map<String, InboxEntry>,
    val audioQueueEntryIds: List<String>,
    val readableEntryIds: Set<String>,
    val catalog: CatalogSnapshot,
)

private data class FeedsCoreKey(
    val feeds: List<FeedItem>,
    val feedProjections: FeedProjections,
    val tags: List<TagItem>,
)

private fun Settings.toShellSettingsKey(): ShellSettingsKey =
    ShellSettingsKey(
        themeMode = themeMode,
        headlineFont = headlineFont,
        readerFontScale = readerFontScale,
        bottomNavTabs = bottomNavTabs,
    )

private fun TransientUiState.toShellKey(): ShellTransientKey =
    ShellTransientKey(
        activeFilter = activeFilter,
        activeFormatFilter = activeFormatFilter,
        selectedCatalogCollectionId = selectedCatalogCollectionId,
        selectedWantCollectionId = selectedWantCollectionId,
        isSyncing = isSyncing,
        activeModal = activeModal,
        undoEvent = undoEvent,
        statusBanner = statusBanner,
        messageSequence = messageSequence,
    )

private fun List<RocheNavKey>.toShellNavKey(): ShellNavKey =
    ShellNavKey(
        activeTab = activeTab,
        selectedTag = selectedTag,
        selectedFeedId = selectedFeedId,
        scopeOriginTab = scopeOriginTab,
        activeSettingsSubpage = activeSettingsSubpage,
        isPlayerFullscreenOpen = isPlayerFullscreenOpen,
    )

private fun List<RocheNavKey>.toInboxNavScopeKey(): InboxNavScopeKey =
    InboxNavScopeKey(
        selectedTag = selectedTag,
        selectedFeedId = selectedFeedId,
        scopeOriginTab = scopeOriginTab,
    )

private fun TransientUiState.toInboxTransientKey(): InboxTransientKey =
    InboxTransientKey(
        refreshingFeedIds = refreshingFeedIds,
        isSyncing = isSyncing,
        backfillingFeedId = backfillingFeedId,
        feedBackfillCursors = feedBackfillCursors,
    )

private fun assembleShellUiState(
    header: Pair<Boolean, Int>,
    settingsKey: ShellSettingsKey,
    nav: ShellNavKey,
    local: ShellTransientKey,
    flags: ShellRuntimeFlags,
): ShellUiState =
    ShellUiState(
        activeTab = nav.activeTab,
        activeFilter = local.activeFilter,
        activeFormatFilter = local.activeFormatFilter,
        selectedTag = nav.selectedTag,
        selectedFeedId = nav.selectedFeedId,
        scopeOriginTab = nav.scopeOriginTab,
        selectedCatalogCollectionId = local.selectedCatalogCollectionId,
        selectedWantCollectionId = local.selectedWantCollectionId,
        activeSettingsSubpage = nav.activeSettingsSubpage,
        isInitialLoading = header.first,
        isSyncing = local.isSyncing || flags.isSyncActive || flags.syncProgress.isActive,
        syncProgress = flags.syncProgress,
        isPlayerFullscreenOpen = nav.isPlayerFullscreenOpen,
        activeModal = local.activeModal,
        hasActiveRankSession = flags.hasActiveRankSession,
        undoEvent = local.undoEvent,
        statusBanner = local.statusBanner,
        messageSequence = local.messageSequence,
        themeMode = settingsKey.themeMode,
        headlineFont = settingsKey.headlineFont,
        readerFontScale = settingsKey.readerFontScale,
        bottomNavTabs = settingsKey.bottomNavTabs,
        inboxUnreadCount = header.second,
    )

internal fun buildShellStateFlow(deps: MainUiSliceDeps): StateFlow<ShellUiState> {
    val snapshotHeaderFlow =
        deps.liveSnapshotForUi
            .map { snap -> (snap == null) to (snap?.visibleInboxUnreadCount ?: 0) }
            .distinctUntilChanged()
    val flagsFlow =
        combine(
                deps.inboxFeedsFeature.isSyncActive,
                deps.inboxFeedsFeature.syncProgress,
                deps.rankSessionFeature.session.map { it != null }.distinctUntilChanged(),
                ::ShellRuntimeFlags,
            )
            .distinctUntilChanged()
    return combine(
            snapshotHeaderFlow,
            deps.redactedSettingsForUi.map { it.toShellSettingsKey() }.distinctUntilChanged(),
            deps.navBackStack.map { it.toShellNavKey() }.distinctUntilChanged(),
            deps.transientState.map { it.toShellKey() }.distinctUntilChanged(),
            flagsFlow,
            ::assembleShellUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            val snap = deps.currentLiveSnapshot()
            assembleShellUiState(
                header = (snap == null) to (snap?.visibleInboxUnreadCount ?: 0),
                settingsKey = deps.currentRedactedSettings().toShellSettingsKey(),
                nav = deps.navBackStack.value.toShellNavKey(),
                local = deps.transientState.value.toShellKey(),
                flags =
                    ShellRuntimeFlags(
                        isSyncActive = deps.inboxFeedsFeature.isSyncActive.value,
                        syncProgress = deps.inboxFeedsFeature.syncProgress.value,
                        hasActiveRankSession = deps.rankSessionFeature.session.value != null,
                    ),
            )
        }
}

private fun CoreEntriesDerived?.toHomeCoreKey(): HomeCoreKey? =
    this?.let { core ->
        HomeCoreKey(
            entryProjections = core.entryProjections,
            inProgressItems = core.inProgressItems,
            catalog = core.catalogProjections.catalog,
        )
    }

private fun assembleHomeUiState(
    coreKey: HomeCoreKey?,
    settings: Settings,
    resolvingMusicEntryId: String?,
    isManualRefreshing: Boolean,
): HomeUiState =
    if (coreKey == null) {
        HomeUiState(
            isInitialLoading = true,
            resolvingMusicEntryId = resolvingMusicEntryId,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    } else {
        HomeUiState(
            isInitialLoading = false,
            allEntries = coreKey.entryProjections.entries,
            entryById = coreKey.entryProjections.entryById,
            readableEntryIds = coreKey.entryProjections.readableEntryIds,
            inProgressItems = coreKey.inProgressItems,
            catalog = coreKey.catalog,
            offlineEntryCount = coreKey.entryProjections.offlineEntries.size,
            resolvingMusicEntryId = resolvingMusicEntryId,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }

internal fun buildHomeStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<HomeUiState> =
    combine(
            coreEntries.flow.map { it.core.toHomeCoreKey() }.distinctUntilChanged(),
            deps.redactedSettingsForUi,
            deps.drawLauncherFeature.resolvingMusicEntryId,
            deps.inboxFeedsFeature.isManualRefreshing,
            ::assembleHomeUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleHomeUiState(
                coreKey = coreEntries.current().core.toHomeCoreKey(),
                settings = deps.currentRedactedSettings(),
                resolvingMusicEntryId = deps.drawLauncherFeature.resolvingMusicEntryId.value,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
            )
        }

private fun assembleInboxUiState(
    envelope: CoreEntriesEnvelope,
    settings: Settings,
    nav: InboxNavScopeKey,
    local: InboxTransientKey,
    featureFlags: Triple<Boolean, Boolean, Set<String>>,
): InboxUiState {
    val (isManualRefreshing, isSyncActive, inFlightOfflineEntryIds) = featureFlags
    val isSyncing = local.isSyncing || isSyncActive
    val core =
        envelope.core
            ?: return loadingInboxUiState(
                envelope = envelope,
                settings = settings,
                nav = nav,
                local = local,
                isManualRefreshing = isManualRefreshing,
                isSyncing = isSyncing,
                inFlightOfflineEntryIds = inFlightOfflineEntryIds,
            )
    return InboxUiState(
        isInitialLoading = false,
        activeFilter = envelope.activeFilter,
        activeFormatFilter = envelope.activeFormatFilter,
        selectedTag = nav.selectedTag,
        selectedFeedId = nav.selectedFeedId,
        scopeOriginTab = nav.scopeOriginTab,
        allEntries = core.entryProjections.entries,
        visibleEntries = core.scopeBuckets.resolveVisible(nav.selectedFeedId, nav.selectedTag),
        unscopedInboxEntries = core.scopeBuckets.unscopedEntries,
        entriesByFeedId = core.scopeBuckets.entriesByFeedId,
        entriesByTag = core.scopeBuckets.entriesByTag,
        hasPrecomputedBuckets = true,
        entryById = core.entryProjections.entryById,
        readableEntryIds = core.entryProjections.readableEntryIds,
        feeds = core.snapshot.feeds,
        tags = core.snapshot.tags,
        audioQueueEntryIds = core.queueItemIds,
        isManualRefreshing = isManualRefreshing,
        isSyncing = isSyncing,
        inFlightOfflineEntryIds = inFlightOfflineEntryIds,
        refreshingFeedIds = local.refreshingFeedIds,
        backfillingFeedId = local.backfillingFeedId,
        feedBackfillCursors = local.feedBackfillCursors,
        settings = settings,
    )
}

private fun loadingInboxUiState(
    envelope: CoreEntriesEnvelope,
    settings: Settings,
    nav: InboxNavScopeKey,
    local: InboxTransientKey,
    isManualRefreshing: Boolean,
    isSyncing: Boolean,
    inFlightOfflineEntryIds: Set<String>,
): InboxUiState =
    InboxUiState(
        isInitialLoading = true,
        activeFilter = envelope.activeFilter,
        activeFormatFilter = envelope.activeFormatFilter,
        selectedTag = nav.selectedTag,
        selectedFeedId = nav.selectedFeedId,
        scopeOriginTab = nav.scopeOriginTab,
        isManualRefreshing = isManualRefreshing,
        isSyncing = isSyncing,
        inFlightOfflineEntryIds = inFlightOfflineEntryIds,
        refreshingFeedIds = local.refreshingFeedIds,
        backfillingFeedId = local.backfillingFeedId,
        feedBackfillCursors = local.feedBackfillCursors,
        settings = settings,
    )

internal fun buildInboxStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<InboxUiState> {
    val syncActiveFlow =
        combine(
                deps.inboxFeedsFeature.isSyncActive,
                deps.inboxFeedsFeature.syncProgress.map { it.isActive }.distinctUntilChanged(),
            ) { active, progressActive ->
                active || progressActive
            }
            .distinctUntilChanged()
    val featureFlagsFlow =
        combine(
                deps.inboxFeedsFeature.isManualRefreshing,
                syncActiveFlow,
                deps.inboxFeedsFeature.inFlightOfflineEntryIds,
                ::Triple,
            )
            .distinctUntilChanged()
    return combine(
            coreEntries.flow,
            deps.redactedSettingsForUi,
            deps.navBackStack.map { it.toInboxNavScopeKey() }.distinctUntilChanged(),
            deps.transientState.map { it.toInboxTransientKey() }.distinctUntilChanged(),
            featureFlagsFlow,
            ::assembleInboxUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleInboxUiState(
                envelope = coreEntries.current(),
                settings = deps.currentRedactedSettings(),
                nav = deps.navBackStack.value.toInboxNavScopeKey(),
                local = deps.transientState.value.toInboxTransientKey(),
                featureFlags =
                    Triple(
                        deps.inboxFeedsFeature.isManualRefreshing.value,
                        deps.inboxFeedsFeature.isSyncActive.value ||
                            deps.inboxFeedsFeature.syncProgress.value.isActive,
                        deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                    ),
            )
        }
}

private fun CoreEntriesDerived?.toCatalogAndReadable():
    Triple<Boolean, CatalogSnapshot, Set<String>> =
    Triple(
        this == null,
        this?.catalogProjections?.catalog ?: CatalogSnapshot(),
        this?.entryProjections?.readableEntryIds.orEmpty(),
    )

private fun assembleListsUiState(
    catalogAndReadable: Triple<Boolean, CatalogSnapshot, Set<String>>,
    settings: Settings,
    selectedCatalogCollectionId: String?,
    activeCollection: CatalogCollectionUiState,
    flags: Pair<String?, Boolean>,
): ListsUiState =
    ListsUiState(
        isInitialLoading = catalogAndReadable.first,
        catalog = catalogAndReadable.second,
        selectedCatalogCollectionId = selectedCatalogCollectionId,
        activeCollection = activeCollection,
        readableEntryIds = catalogAndReadable.third,
        resolvingMusicEntryId = flags.first,
        isManualRefreshing = flags.second,
        settings = settings,
    )

internal fun buildListsStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<ListsUiState> {
    val flagsFlow =
        combine(
                deps.drawLauncherFeature.resolvingMusicEntryId,
                deps.inboxFeedsFeature.isManualRefreshing,
                ::Pair,
            )
            .distinctUntilChanged()
    return combine(
            coreEntries.flow.map { it.core.toCatalogAndReadable() }.distinctUntilChanged(),
            deps.redactedSettingsForUi,
            deps.transientState.map { it.selectedCatalogCollectionId }.distinctUntilChanged(),
            deps.catalogCollectionFeature.activeCollectionState,
            flagsFlow,
            ::assembleListsUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleListsUiState(
                catalogAndReadable = coreEntries.current().core.toCatalogAndReadable(),
                settings = deps.currentRedactedSettings(),
                selectedCatalogCollectionId = deps.transientState.value.selectedCatalogCollectionId,
                activeCollection = deps.catalogCollectionFeature.activeCollectionState.value,
                flags =
                    deps.drawLauncherFeature.resolvingMusicEntryId.value to
                        deps.inboxFeedsFeature.isManualRefreshing.value,
            )
        }
}

private fun assembleDiaryUiState(
    catalogAndReadable: Triple<Boolean, CatalogSnapshot, Set<String>>,
    settings: Settings,
    diary: DiaryUiState,
    isManualRefreshing: Boolean,
): DiaryScreenUiState =
    DiaryScreenUiState(
        isInitialLoading = catalogAndReadable.first,
        diary = diary,
        catalog = catalogAndReadable.second,
        readableEntryIds = catalogAndReadable.third,
        isManualRefreshing = isManualRefreshing,
        settings = settings,
    )

internal fun buildDiaryStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<DiaryScreenUiState> =
    combine(
            coreEntries.flow.map { it.core.toCatalogAndReadable() }.distinctUntilChanged(),
            deps.redactedSettingsForUi,
            deps.diaryFeature.diaryState,
            deps.inboxFeedsFeature.isManualRefreshing,
            ::assembleDiaryUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleDiaryUiState(
                catalogAndReadable = coreEntries.current().core.toCatalogAndReadable(),
                settings = deps.currentRedactedSettings(),
                diary = deps.diaryFeature.diaryState.value,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
            )
        }

private fun CoreEntriesDerived?.toQueueCoreKey(): QueueCoreKey? =
    this?.let { core ->
        QueueCoreKey(
            entryById = core.entryProjections.entryById,
            audioQueueEntryIds = core.queueItemIds,
            queueEntries = core.queueEntries,
            inProgressItems = core.inProgressItems,
            catalog = core.catalogProjections.catalog,
            readableEntryIds = core.entryProjections.readableEntryIds,
        )
    }

private fun assembleQueueUiState(
    coreKey: QueueCoreKey?,
    settings: Settings,
    selectedWantCollectionId: String?,
    activeWantQueue: CatalogCollectionUiState,
    isManualRefreshing: Boolean,
): QueueUiState =
    QueueUiState(
        isInitialLoading = coreKey == null,
        entryById = coreKey?.entryById.orEmpty(),
        audioQueueEntryIds = coreKey?.audioQueueEntryIds.orEmpty(),
        queueEntries = coreKey?.queueEntries.orEmpty(),
        inProgressItems = coreKey?.inProgressItems.orEmpty(),
        catalog = coreKey?.catalog ?: CatalogSnapshot(),
        selectedWantCollectionId = selectedWantCollectionId,
        activeWantQueue = activeWantQueue,
        readableEntryIds = coreKey?.readableEntryIds.orEmpty(),
        isManualRefreshing = isManualRefreshing,
        settings = settings,
    )

internal fun buildQueueStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<QueueUiState> =
    combine(
            coreEntries.flow.map { it.core.toQueueCoreKey() }.distinctUntilChanged(),
            deps.redactedSettingsForUi,
            deps.transientState.map { it.selectedWantCollectionId }.distinctUntilChanged(),
            deps.catalogCollectionFeature.activeWantQueueState,
            deps.inboxFeedsFeature.isManualRefreshing,
            ::assembleQueueUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleQueueUiState(
                coreKey = coreEntries.current().core.toQueueCoreKey(),
                settings = deps.currentRedactedSettings(),
                selectedWantCollectionId = deps.transientState.value.selectedWantCollectionId,
                activeWantQueue = deps.catalogCollectionFeature.activeWantQueueState.value,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
            )
        }

private fun CoreEntriesDerived?.toStarredCoreKey(): StarredCoreKey? =
    this?.let { core ->
        StarredCoreKey(
            starredEntries = core.entryProjections.starredEntries,
            entryById = core.entryProjections.entryById,
            audioQueueEntryIds = core.queueItemIds,
            readableEntryIds = core.entryProjections.readableEntryIds,
            catalog = core.catalogProjections.catalog,
        )
    }

private fun assembleStarredUiState(
    coreKey: StarredCoreKey?,
    settings: Settings,
    starredCollection: CatalogCollectionUiState,
    inFlightOfflineEntryIds: Set<String>,
    isManualRefreshing: Boolean,
): StarredUiState =
    StarredUiState(
        isInitialLoading = coreKey == null,
        starredEntries = coreKey?.starredEntries.orEmpty(),
        entryById = coreKey?.entryById.orEmpty(),
        audioQueueEntryIds = coreKey?.audioQueueEntryIds.orEmpty(),
        starredCollection = starredCollection,
        catalog = coreKey?.catalog ?: CatalogSnapshot(),
        readableEntryIds = coreKey?.readableEntryIds.orEmpty(),
        inFlightOfflineEntryIds = inFlightOfflineEntryIds,
        isManualRefreshing = isManualRefreshing,
        settings = settings,
    )

internal fun buildStarredStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<StarredUiState> =
    combine(
            coreEntries.flow.map { it.core.toStarredCoreKey() }.distinctUntilChanged(),
            deps.redactedSettingsForUi,
            deps.catalogCollectionFeature.starredCollectionState,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
            deps.inboxFeedsFeature.isManualRefreshing,
            ::assembleStarredUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleStarredUiState(
                coreKey = coreEntries.current().core.toStarredCoreKey(),
                settings = deps.currentRedactedSettings(),
                starredCollection = deps.catalogCollectionFeature.starredCollectionState.value,
                inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
            )
        }

private fun CoreEntriesDerived?.toFeedsCoreKey(): FeedsCoreKey? =
    this?.let { core ->
        FeedsCoreKey(
            feeds = core.snapshot.feeds,
            feedProjections = core.feedProjections,
            tags = core.snapshot.tags,
        )
    }

private fun assembleFeedsUiState(
    coreKey: FeedsCoreKey?,
    settings: Settings,
    selectedTag: String?,
    refreshingFeedIds: Set<String>,
    isManualRefreshing: Boolean,
): FeedsUiState =
    FeedsUiState(
        isInitialLoading = coreKey == null,
        feeds = coreKey?.feeds.orEmpty(),
        activeFeeds = coreKey?.feedProjections?.activeFeeds.orEmpty(),
        archivedFeeds = coreKey?.feedProjections?.archivedFeeds.orEmpty(),
        tags = coreKey?.tags.orEmpty(),
        selectedTag = selectedTag,
        refreshingFeedIds = refreshingFeedIds,
        isManualRefreshing = isManualRefreshing,
        settings = settings,
    )

internal fun buildFeedsStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<FeedsUiState> =
    combine(
            coreEntries.flow.map { it.core.toFeedsCoreKey() }.distinctUntilChanged(),
            deps.redactedSettingsForUi,
            deps.navBackStack.map { it.selectedTag }.distinctUntilChanged(),
            deps.transientState.map { it.refreshingFeedIds }.distinctUntilChanged(),
            deps.inboxFeedsFeature.isManualRefreshing,
            ::assembleFeedsUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleFeedsUiState(
                coreKey = coreEntries.current().core.toFeedsCoreKey(),
                settings = deps.currentRedactedSettings(),
                selectedTag = deps.navBackStack.value.selectedTag,
                refreshingFeedIds = deps.transientState.value.refreshingFeedIds,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
            )
        }

private fun CoreEntriesDerived?.toOfflineEntriesPair():
    Triple<Boolean, List<InboxEntry>, Map<String, InboxEntry>> =
    Triple(
        this == null,
        this?.entryProjections?.offlineEntries.orEmpty(),
        this?.entryProjections?.entryById.orEmpty(),
    )

private fun assembleOfflineUiState(
    entriesTriple: Triple<Boolean, List<InboxEntry>, Map<String, InboxEntry>>,
    settings: Settings,
    sizes: OfflineCacheSizes,
    inFlightOfflineEntryIds: Set<String>,
    isManualRefreshing: Boolean,
): OfflineUiState =
    OfflineUiState(
        isInitialLoading = entriesTriple.first,
        offlineEntries = entriesTriple.second,
        entryById = entriesTriple.third,
        offlineBytesByEntryId = sizes.bytesByEntryId,
        totalOfflineCacheBytes = sizes.totalBytes,
        inFlightOfflineEntryIds = inFlightOfflineEntryIds,
        isManualRefreshing = isManualRefreshing,
        settings = settings,
    )

internal fun buildOfflineStateFlow(
    deps: MainUiSliceDeps,
    coreEntries: CoreEntriesSource,
): StateFlow<OfflineUiState> =
    combine(
            coreEntries.flow.map { it.core.toOfflineEntriesPair() }.distinctUntilChanged(),
            deps.redactedSettingsForUi,
            deps.inboxFeedsFeature.offlineSizes,
            deps.inboxFeedsFeature.inFlightOfflineEntryIds,
            deps.inboxFeedsFeature.isManualRefreshing,
            ::assembleOfflineUiState,
        )
        .distinctUntilChanged()
        .stateInRefreshingSlice(deps.scope, deps.stopTimeoutMillis) {
            assembleOfflineUiState(
                entriesTriple = coreEntries.current().core.toOfflineEntriesPair(),
                settings = deps.currentRedactedSettings(),
                sizes = deps.inboxFeedsFeature.offlineSizes.value,
                inFlightOfflineEntryIds = deps.inboxFeedsFeature.inFlightOfflineEntryIds.value,
                isManualRefreshing = deps.inboxFeedsFeature.isManualRefreshing.value,
            )
        }
