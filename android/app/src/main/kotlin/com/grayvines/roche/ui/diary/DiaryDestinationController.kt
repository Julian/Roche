package com.grayvines.roche.ui.diary

import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.InboxEntry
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
                val entryById =
                    if (readable.isEmpty()) {
                        emptyMap()
                    } else {
                        env.repository.inbox.loadInboxEntriesByIds(readable.toList()).associateBy {
                            it.id
                        }
                    }
                Triple(diary, readable, entryById)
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
                    diaryAndReadable =
                        Triple(diaryFeature.diaryState.value, emptySet(), emptyMap()),
                    subscribedFeedIds = env.domainStreams.latestSubscribedFeedIds,
                    settings = env.currentRedactedSettings(),
                    isManualRefreshing = env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        diaryAndReadable: Triple<DiaryUiState, Set<String>, Map<String, InboxEntry>>,
        subscribedFeedIds: Set<String>,
        settings: Settings,
        isManualRefreshing: Boolean,
    ): DiaryScreenUiState {
        val (diary, readableIds, entryById) = diaryAndReadable
        return DiaryScreenUiState(
            isInitialLoading = !diary.isLoaded,
            diary = diary,
            readableEntryIds = readableIds,
            entryById = entryById,
            subscribedFeedIds = subscribedFeedIds,
            isManualRefreshing = isManualRefreshing,
            settings = settings,
        )
    }
}
