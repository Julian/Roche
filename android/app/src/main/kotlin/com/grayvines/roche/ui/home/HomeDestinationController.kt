package com.grayvines.roche.ui.home

import com.grayvines.roche.data.ArchiveRevisionStamp
import com.grayvines.roche.data.HomeDomainData
import com.grayvines.roche.data.SLICE_KEY_HOME
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.HomeUiState
import com.grayvines.roche.ui.shell.OptimisticEntryTriagePatch
import com.grayvines.roche.ui.shell.applyOptimisticEntryOverlays
import com.grayvines.roche.ui.shell.stateInTrackedDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Destination-scoped state holder for Home. Observes strictly [DomainStreams.homeStamped] (<50
 * rows), never blocking on Boards, Diary, full Catalog Overview, or cold EP solving.
 */
internal class HomeDestinationController(
    private val env: DestinationUiEnv,
    private val drawLauncherFeature: CollectionDrawLauncherFeatureModel,
) {
    private val optimisticOverlaysFlow =
        combine(env.optimisticFavoritesFlow, env.optimisticArchivesFlow, ::Pair)
            .distinctUntilChanged()

    private val runtimeFlagsFlow =
        combine(
                drawLauncherFeature.resolvingMusicEntryId,
                env.inboxFeedsFeature.isManualRefreshing,
                ::Pair,
            )
            .distinctUntilChanged()

    val state: StateFlow<HomeUiState> =
        combine(
                env.domainStreams.homeStamped
                    .map<
                        Pair<HomeDomainData, ArchiveRevisionStamp>,
                        Pair<HomeDomainData?, ArchiveRevisionStamp>,
                    > {
                        it.first to it.second
                    }
                    .onStart { emit(env.domainStreams.latestHome to ArchiveRevisionStamp.ZERO) }
                    .distinctUntilChanged(),
                optimisticOverlaysFlow,
                env.effectiveShellUnreadCountFlow,
                env.redactedSettingsForUi,
                runtimeFlagsFlow,
            ) { (data, archiveStamp), optimisticOverlays, sharedUnreadCount, settings, flags ->
                assembleState(
                    data = data,
                    homeStamp = archiveStamp,
                    optimisticOverlays = optimisticOverlays,
                    sharedUnreadCount = sharedUnreadCount,
                    settings = settings,
                    resolvingMusicEntryId = flags.first,
                    isManualRefreshing = flags.second,
                ) to archiveStamp
            }
            .distinctUntilChanged()
            .stateInTrackedDestination(
                env = env,
                sliceKey = SLICE_KEY_HOME,
                snapshotNow = {
                    assembleState(
                        data = env.domainStreams.latestHome,
                        homeStamp = ArchiveRevisionStamp.ZERO,
                        optimisticOverlays =
                            env.transientState.value.optimisticFavorites to
                                env.transientState.value.optimisticArchives,
                        sharedUnreadCount = env.effectiveShellUnreadCountFlow.value,
                        settings = env.currentRedactedSettings(),
                        resolvingMusicEntryId = drawLauncherFeature.resolvingMusicEntryId.value,
                        isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                    )
                },
                onCommitted = { stamp ->
                    env.domainStreams.recordArchiveSliceCommitted(SLICE_KEY_HOME, stamp)
                },
            )

    private fun assembleState(
        data: HomeDomainData?,
        homeStamp: ArchiveRevisionStamp,
        optimisticOverlays: Pair<Map<String, Boolean>, Map<String, OptimisticEntryTriagePatch>>,
        sharedUnreadCount: Int?,
        settings: Settings,
        resolvingMusicEntryId: String?,
        isManualRefreshing: Boolean,
    ): HomeUiState {
        if (data == null) {
            return HomeUiState(
                isInitialLoading = true,
                resolvingMusicEntryId = resolvingMusicEntryId,
                isManualRefreshing = isManualRefreshing,
                settings = settings,
            )
        }
        val (optimisticFavorites, optimisticArchives) = optimisticOverlays
        val effectiveEntries =
            applyOptimisticEntryOverlays(data.entries, optimisticFavorites, optimisticArchives)
        val entryById = effectiveEntries.associateBy { it.id }
        val effectiveStarted =
            filterOptimisticStartedEntries(data.catalog.activeStartedEntries, optimisticArchives)
        val inProgress = computeInProgressItems(effectiveEntries, effectiveStarted)
        val effectiveUnreadCount =
            if (optimisticArchives.isNotEmpty() || homeStamp.isZero) {
                sharedUnreadCount ?: data.inboxUnreadCount
            } else {
                data.inboxUnreadCount
            }
        return HomeUiState(
            isInitialLoading = false,
            allEntries = effectiveEntries,
            entryById = entryById,
            readableEntryIds = entryById.keys,
            subscribedFeedIds = data.subscribedFeedIds,
            catalog = data.catalog,
            inProgressItems = inProgress,
            offlineEntryCount = data.offlineEntryCount,
            inboxUnreadCount = effectiveUnreadCount,
            resolvingMusicEntryId = resolvingMusicEntryId,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }
}
