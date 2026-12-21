package com.grayvines.roche.ui.diary

import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.DiaryScreenUiState
import com.grayvines.roche.ui.shell.stateInDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Destination-scoped state holder for Diary. Drives [DiaryFeatureModel.observeDiaryPage] ONLY while
 * Diary is actively subscribed, resolving readable entry IDs strictly for the displayed page.
 */
internal class DiaryDestinationController(
    private val env: DestinationUiEnv,
    private val diaryFeature: DiaryFeatureModel,
) {
    private val diaryWithReadableFlow =
        diaryFeature
            .observeDiaryPage(
                revisionStampFlow = env.domainStreams.diaryRevisionStamp,
                epWarmupRevisionFlow = env.repository.catalog.epWarmupRevision,
            )
            .onStart { emit(diaryFeature.diaryState.value) }
            .distinctUntilChanged()
            .conflate()
            .map { diary ->
                val ids = diary.entries.map { it.entryId }
                val readable =
                    if (ids.isEmpty()) emptySet() else env.repository.inbox.loadLiveEntryIdsIn(ids)
                diary to readable
            }
            .distinctUntilChanged()

    val state: StateFlow<DiaryScreenUiState> =
        combine(
                diaryWithReadableFlow,
                env.domainStreams.subscribedFeedIds
                    .onStart { emit(env.domainStreams.latestSubscribedFeedIds) }
                    .distinctUntilChanged(),
                env.redactedSettingsForUi,
                env.inboxFeedsFeature.isManualRefreshing,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                assembleState(
                    diaryAndReadable = diaryFeature.diaryState.value to emptySet(),
                    subscribedFeedIds = env.domainStreams.latestSubscribedFeedIds,
                    settings = env.currentRedactedSettings(),
                    isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        diaryAndReadable: Pair<DiaryUiState, Set<String>>,
        subscribedFeedIds: Set<String>,
        settings: Settings,
        isManualRefreshing: Boolean,
    ): DiaryScreenUiState {
        val (diary, readableIds) = diaryAndReadable
        return DiaryScreenUiState(
            isInitialLoading = !diary.isLoaded,
            diary = diary,
            catalog = CatalogSnapshot(),
            readableEntryIds = readableIds,
            subscribedFeedIds = subscribedFeedIds,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }
}
