package com.grayvines.roche.ui.catalog

import com.grayvines.roche.data.catalog.CatalogSnapshot
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.ListsUiState
import com.grayvines.roche.ui.shell.stateInDestination
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Destination-scoped state holder for Lists. Observes [DomainStreams.catalogOverview] and the
 * selected collection page ONLY while Lists is actively subscribed.
 */
internal class ListsDestinationController(
    private val env: DestinationUiEnv,
    private val catalogCollectionFeature: CatalogCollectionFeatureModel,
    private val drawLauncherFeature: CollectionDrawLauncherFeatureModel,
) {
    private val activeCollectionWithReadableFlow =
        catalogCollectionFeature
            .observeActiveCollection(
                revisionFlow = env.domainStreams.catalogRevisionStamp,
                selectedCollectionIdFlow =
                    env.transientState
                        .map { it.selectedCatalogCollectionId }
                        .distinctUntilChanged(),
            )
            .onStart { emit(catalogCollectionFeature.activeCollectionState.value) }
            .distinctUntilChanged()
            .conflate()
            .map { collection ->
                val ids = collection.entries.map { it.entry.id }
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
                Triple(collection, readable, entryById)
            }
            .distinctUntilChanged()

    private val flagsFlow =
        combine(
                drawLauncherFeature.resolvingMusicEntryId,
                env.inboxFeedsFeature.isManualRefreshing,
                ::Pair,
            )
            .distinctUntilChanged()

    private val catalogAndFeedsFlow =
        combine(
                env.domainStreams.catalogOverview
                    .map<CatalogSnapshot, CatalogSnapshot?> { it }
                    .onStart { emit(env.domainStreams.latestCatalogOverview) }
                    .distinctUntilChanged(),
                env.domainStreams.subscribedFeedIds
                    .onStart { emit(env.domainStreams.latestSubscribedFeedIds) }
                    .distinctUntilChanged(),
                ::Pair,
            )
            .distinctUntilChanged()

    val state: StateFlow<ListsUiState> =
        combine(
                catalogAndFeedsFlow,
                env.redactedSettingsForUi,
                env.transientState.map { it.selectedCatalogCollectionId }.distinctUntilChanged(),
                activeCollectionWithReadableFlow,
                flagsFlow,
                ::assembleState,
            )
            .distinctUntilChanged()
            .stateInDestination(env) {
                assembleState(
                    catalogAndFeeds =
                        env.domainStreams.latestCatalogOverview to
                            env.domainStreams.latestSubscribedFeedIds,
                    settings = env.currentRedactedSettings(),
                    selectedCollectionId = env.transientState.value.selectedCatalogCollectionId,
                    collectionAndReadable =
                        Triple(
                            catalogCollectionFeature.activeCollectionState.value,
                            emptySet(),
                            emptyMap(),
                        ),
                    flags =
                        drawLauncherFeature.resolvingMusicEntryId.value to
                            env.inboxFeedsFeature.isManualRefreshing.value,
                )
            }

    private fun assembleState(
        catalogAndFeeds: Pair<CatalogSnapshot?, Set<String>>,
        settings: Settings,
        selectedCollectionId: String?,
        collectionAndReadable:
            Triple<CatalogCollectionUiState, Set<String>, Map<String, InboxEntry>>,
        flags: Pair<String?, Boolean>,
    ): ListsUiState {
        val (catalog, subscribedFeedIds) = catalogAndFeeds
        return ListsUiState(
            isInitialLoading = catalog == null,
            catalog = catalog ?: CatalogSnapshot(),
            selectedCatalogCollectionId = selectedCollectionId,
            activeCollection = collectionAndReadable.first,
            readableEntryIds = collectionAndReadable.second,
            entryById = collectionAndReadable.third,
            subscribedFeedIds = subscribedFeedIds,
            resolvingMusicEntryId = flags.first,
            isManualRefreshing = flags.second,
            settings = settings,
        )
    }
}
