package com.grayvines.roche.ui.home

import com.grayvines.roche.data.HomeDomainData
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.HomeUiState
import com.grayvines.roche.ui.shell.applyOptimisticFavorites
import com.grayvines.roche.ui.shell.stateInDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Destination-scoped state holder for Home. Observes strictly [DomainStreams.home] (<50 rows),
 * never blocking on Boards, Diary, full Catalog Overview, or cold EP solving.
 */
internal class HomeDestinationController(
    private val env: DestinationUiEnv,
    private val drawLauncherFeature: CollectionDrawLauncherFeatureModel,
) {
    val state: StateFlow<HomeUiState> =
        combine(
                env.domainStreams.home
                    .map<HomeDomainData, HomeDomainData?> { it }
                    .onStart { emit(env.domainStreams.latestHome) }
                    .distinctUntilChanged(),
                env.optimisticFavoritesFlow,
                env.redactedSettingsForUi,
                drawLauncherFeature.resolvingMusicEntryId,
                env.inboxFeedsFeature.isManualRefreshing,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                assembleState(
                    data = env.domainStreams.latestHome,
                    optimisticFavorites = env.transientState.value.optimisticFavorites,
                    settings = env.currentRedactedSettings(),
                    resolvingMusicEntryId = drawLauncherFeature.resolvingMusicEntryId.value,
                    isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        data: HomeDomainData?,
        optimisticFavorites: Map<String, Boolean>,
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
        val effectiveEntries = applyOptimisticFavorites(data.entries, optimisticFavorites)
        val entryById = effectiveEntries.associateBy { it.id }
        val inProgress = computeInProgressItems(effectiveEntries, data.catalog.activeStartedEntries)
        return HomeUiState(
            isInitialLoading = false,
            allEntries = effectiveEntries,
            entryById = entryById,
            readableEntryIds = entryById.keys,
            subscribedFeedIds = data.subscribedFeedIds,
            catalog = data.catalog,
            inProgressItems = inProgress,
            offlineEntryCount = data.offlineEntryCount,
            inboxUnreadCount = data.inboxUnreadCount,
            resolvingMusicEntryId = resolvingMusicEntryId,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }
}
