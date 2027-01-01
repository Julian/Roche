package com.grayvines.roche

import androidx.savedstate.serialization.decodeFromSavedState
import androidx.savedstate.serialization.encodeToSavedState
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.ui.boards.BoardStreamFilter
import com.grayvines.roche.ui.feeds.FeedStatusFilter
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import com.grayvines.roche.ui.feeds.FeedsFilterState
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SavedNavigationUiState
import com.grayvines.roche.ui.shell.SettingsNavKey
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.resolveInitialBackStack
import com.grayvines.roche.ui.shell.toSavedNavigationUiState
import org.junit.Assert.assertEquals
import org.junit.Test

class SavedNavigationBundleTest {
    @Test
    fun savedNavigationUiStateRoundTripsAllPolymorphicNavKeysThroughAndroidBundle() {
        val navKeys =
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.FEEDS),
                RocheNavKey.ScopedInbox(feedId = "feed-1", tag = "rust"),
                RocheNavKey.Tab(AppTab.SETTINGS),
                RocheNavKey.SettingsPage(SettingsNavKey.Server),
                RocheNavKey.SettingsPage(SettingsNavKey.Appearance),
                RocheNavKey.SettingsPage(SettingsNavKey.Navigation),
                RocheNavKey.SettingsPage(SettingsNavKey.Data),
                RocheNavKey.Search,
                RocheNavKey.Reader("entry-42"),
                RocheNavKey.BoardReader("board-hn", "story-99"),
            )
        val original =
            SavedNavigationUiState(
                backStack = navKeys,
                activeFilter = InboxFilter.ALL,
                feedsFilter =
                    FeedsFilterState(
                        statusFilter = FeedStatusFilter.ERRORS,
                        typeFilter = FeedTypeFilter.PODCAST,
                        showArchived = true,
                        showFinished = true,
                        searchQuery = "oxide",
                    ),
                searchQuery = "navigation3",
                selectedCatalogCollectionId = "col-1",
                selectedBoardId = "board-hn",
                boardStreamFilter = BoardStreamFilter.DISMISSED,
            )

        val bundle = encodeToSavedState(SavedNavigationUiState.serializer(), original)
        val decoded = decodeFromSavedState(SavedNavigationUiState.serializer(), bundle)

        assertEquals(original, decoded)
        assertEquals(navKeys, decoded.resolveInitialBackStack())
    }

    @Test
    fun toSavedNavigationUiStateStripsTransientFullscreenPlayerBeforeBundleEncoding() {
        val stackWithPlayer =
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.QUEUE),
                RocheNavKey.FullscreenPlayer("ep-7"),
            )
        val saved =
            toSavedNavigationUiState(
                navBackStack = stackWithPlayer,
                local = TransientUiState(),
            )

        val bundle = encodeToSavedState(SavedNavigationUiState.serializer(), saved)
        val decoded = decodeFromSavedState(SavedNavigationUiState.serializer(), bundle)

        assertEquals(
            listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(AppTab.QUEUE)),
            decoded.resolveInitialBackStack(),
        )
    }

    @Test
    fun savedNavigationUiStateDefaultsMissingFeedsFilterFromLegacyBundle() {
        val original =
            SavedNavigationUiState(
                backStack = listOf(RocheNavKey.Tab(AppTab.FEEDS)),
                feedsFilter =
                    FeedsFilterState(
                        statusFilter = FeedStatusFilter.UNREAD,
                        typeFilter = FeedTypeFilter.PODCAST,
                        showArchived = true,
                        searchQuery = "rust",
                    ),
            )
        val legacyBundle = encodeToSavedState(SavedNavigationUiState.serializer(), original)
        legacyBundle.remove("feedsFilter")

        val decoded = decodeFromSavedState(SavedNavigationUiState.serializer(), legacyBundle)
        assertEquals(FeedsFilterState(), decoded.feedsFilter)
        assertEquals(
            listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(AppTab.FEEDS)),
            decoded.resolveInitialBackStack(),
        )
    }

    @Test
    fun savedNavigationUiStateDefaultsMissingShowFinishedFromLegacyBundle() {
        val original =
            SavedNavigationUiState(
                backStack = listOf(RocheNavKey.Tab(AppTab.FEEDS)),
                feedsFilter =
                    FeedsFilterState(
                        statusFilter = FeedStatusFilter.ALL,
                        typeFilter = FeedTypeFilter.PODCAST,
                        showArchived = true,
                        showFinished = true,
                        searchQuery = "history",
                    ),
            )
        val legacyBundle = encodeToSavedState(SavedNavigationUiState.serializer(), original)
        legacyBundle.getBundle("feedsFilter")?.remove("showFinished")

        val decoded = decodeFromSavedState(SavedNavigationUiState.serializer(), legacyBundle)
        assertEquals(
            FeedsFilterState(
                statusFilter = FeedStatusFilter.ALL,
                typeFilter = FeedTypeFilter.PODCAST,
                showArchived = true,
                showFinished = false,
                searchQuery = "history",
            ),
            decoded.feedsFilter,
        )
    }
}
