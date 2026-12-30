package com.grayvines.roche.ui.feeds

import com.grayvines.roche.data.FeedsDomainData
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.inbox.buildFeedProjections
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.FeedsUiState
import com.grayvines.roche.ui.shell.selectedTag
import com.grayvines.roche.ui.shell.stateInDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

private data class FeedsTransientFlags(
    val filterState: FeedsFilterState,
    val refreshingFeedIds: Set<String>,
)

/**
 * Destination-scoped state holder for Feeds. Observes strictly `feed_sources` + indexed unread
 * counts (~100 rows), completely decoupled from entries, boards, catalog overview, and EP.
 */
internal class FeedsDestinationController(private val env: DestinationUiEnv) {
    val state: StateFlow<FeedsUiState> =
        combine(
                env.domainStreams.feeds
                    .map<FeedsDomainData, FeedsDomainData?> { it }
                    .onStart { emit(env.domainStreams.latestFeeds) }
                    .distinctUntilChanged(),
                env.redactedSettingsForUi,
                env.navBackStack.map { it.selectedTag }.distinctUntilChanged(),
                env.transientState
                    .map { FeedsTransientFlags(it.feedsFilter, it.refreshingFeedIds) }
                    .distinctUntilChanged(),
                env.inboxFeedsFeature.isManualRefreshing,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                val transient = env.transientState.value
                assembleState(
                    data = env.domainStreams.latestFeeds,
                    settings = env.currentRedactedSettings(),
                    selectedTag = env.navBackStack.value.selectedTag,
                    transientFlags =
                        FeedsTransientFlags(transient.feedsFilter, transient.refreshingFeedIds),
                    isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        data: FeedsDomainData?,
        settings: Settings,
        selectedTag: String?,
        transientFlags: FeedsTransientFlags,
        isManualRefreshing: Boolean,
    ): FeedsUiState {
        if (data == null) {
            return FeedsUiState(
                isInitialLoading = true,
                selectedTag = selectedTag,
                filterState = transientFlags.filterState,
                refreshingFeedIds = transientFlags.refreshingFeedIds,
                isManualRefreshing = isManualRefreshing,
                settings = settings,
            )
        }
        val proj = buildFeedProjections(data.feeds)
        return FeedsUiState(
            isInitialLoading = false,
            feeds = data.feeds,
            activeFeeds = proj.activeFeeds,
            archivedFeeds = proj.archivedFeeds,
            tags = data.tags,
            selectedTag = selectedTag,
            filterState = transientFlags.filterState,
            refreshingFeedIds = transientFlags.refreshingFeedIds,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }
}
