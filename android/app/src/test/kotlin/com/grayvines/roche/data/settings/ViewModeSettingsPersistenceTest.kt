package com.grayvines.roche.data.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.DisplayViewMode
import com.grayvines.roche.model.INBOX_VIDEO_VIEW_MODE_SCOPE_KEY
import com.grayvines.roche.model.MAX_VIEW_MODE_OVERRIDES
import com.grayvines.roche.model.ViewModeChange
import com.grayvines.roche.model.ViewModeConfig
import com.grayvines.roche.model.ViewModeOverride
import com.grayvines.roche.model.decodeViewModeOverrides
import com.grayvines.roche.model.encodeViewModeOverrides
import com.grayvines.roche.model.withViewModeOverride
import com.grayvines.roche.model.withoutViewModeOverride
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScrollStateHolder
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.ShellUiState
import com.grayvines.roche.ui.shell.feedsGridScrollKey
import com.grayvines.roche.ui.shell.listsDetailScrollKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModeSettingsPersistenceTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val viewModels = mutableListOf<MainViewModel>()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        viewModels.forEach { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModels.clear()
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `override codec supports legacy gallery tokens, structured columns and labels, LRU, and removals`() {
        val decoded =
            decodeViewModeOverrides(
                listOf(
                        "list:col-albums=list",
                        "broken-line-no-sep",
                        "feeds:podcast=grid",
                        "bad:mode=unknown",
                        "=list",
                        "list:col-albums=gallery",
                        "inbox:feed:f1=LIST",
                        "list:col-books=l:0,c:6",
                        "list:col-badcols=c:99",
                    )
                    .joinToString("\n")
            )
        assertEquals(
            listOf("feeds:podcast", "list:col-albums", "inbox:feed:f1", "list:col-books"),
            decoded.keys.toList(),
        )
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.GRID, showLabels = true),
            decoded["feeds:podcast"],
        )
        assertEquals(
            ViewModeOverride(mode = DisplayViewMode.GRID, showLabels = false),
            decoded["list:col-albums"],
        )
        assertEquals(ViewModeOverride(mode = DisplayViewMode.LIST), decoded["inbox:feed:f1"])
        assertEquals(ViewModeOverride(showLabels = false, columns = 6), decoded["list:col-books"])

        // Invalid key still respects maxEntries cap.
        val oversized =
            (0..5).associate { idx ->
                "list:c$idx" to ViewModeOverride(mode = DisplayViewMode.GRID)
            }
        val rejected =
            oversized.withViewModeOverride(
                "bad=key",
                ViewModeOverride(mode = DisplayViewMode.LIST),
                maxEntries = 3,
            )
        assertEquals(3, rejected.size)
        assertEquals(listOf("list:c3", "list:c4", "list:c5"), rejected.keys.toList())

        // LRU promotion: updating oldest key keeps it alive on cap eviction.
        var overrides = emptyMap<String, ViewModeOverride>()
        for (i in 0 until MAX_VIEW_MODE_OVERRIDES) {
            overrides =
                overrides.withViewModeOverride(
                    "list:col-$i",
                    ViewModeOverride(mode = DisplayViewMode.GRID),
                )
        }
        overrides =
            overrides.withViewModeOverride(
                "list:col-0",
                ViewModeOverride(showLabels = false, columns = 5),
            )
        overrides =
            overrides.withViewModeOverride(
                "list:col-new",
                ViewModeOverride(mode = DisplayViewMode.LIST),
            )
        assertEquals(MAX_VIEW_MODE_OVERRIDES, overrides.size)
        assertTrue("list:col-0" in overrides)
        assertFalse("list:col-1" in overrides)
        assertTrue("list:col-new" in overrides)

        val removed = overrides.withoutViewModeOverride("list:col-0")
        assertFalse("list:col-0" in removed)
        assertEquals(MAX_VIEW_MODE_OVERRIDES - 1, removed.size)

        val roundTripped = decodeViewModeOverrides(encodeViewModeOverrides(removed))
        assertEquals(removed, roundTripped)
    }

    @Test
    fun `SettingsRepository persists and restores structured viewModeOverrides across reloads`() =
        runTest {
            val prefsFile = File(tempDir, "view_modes_roundtrip.preferences_pb")
            val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store1 =
                    PreferenceDataStoreFactory.create(scope = scope1, produceFile = { prefsFile })
                val repo1 = SettingsRepository(dataStore = store1)
                assertTrue(repo1.settings.first().viewModeOverrides.isEmpty())

                repo1.update { current ->
                    current.copy(
                        viewModeOverrides =
                            current.viewModeOverrides
                                .withViewModeOverride(
                                    "list:albums",
                                    ViewModeOverride(showLabels = false, columns = 5),
                                )
                                .withViewModeOverride(
                                    "feeds:all",
                                    ViewModeOverride(mode = DisplayViewMode.GRID, columns = 4),
                                )
                                .withViewModeOverride(
                                    INBOX_VIDEO_VIEW_MODE_SCOPE_KEY,
                                    ViewModeOverride(mode = DisplayViewMode.LIST),
                                )
                    )
                }
            } finally {
                scope1.coroutineContext[Job]?.cancelAndJoin()
            }

            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store2 =
                    PreferenceDataStoreFactory.create(scope = scope2, produceFile = { prefsFile })
                val restored =
                    SettingsRepository(dataStore = store2).settings.first().viewModeOverrides
                assertEquals(
                    ViewModeOverride(showLabels = false, columns = 5),
                    restored["list:albums"],
                )
                assertEquals(
                    ViewModeOverride(mode = DisplayViewMode.GRID, columns = 4),
                    restored["feeds:all"],
                )
                assertEquals(
                    ViewModeOverride(mode = DisplayViewMode.LIST),
                    restored[INBOX_VIDEO_VIEW_MODE_SCOPE_KEY],
                )
            } finally {
                scope2.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `MainViewModel UpdateViewMode persists atomic rapid changes and clears back to default`() =
        runTest {
            val env =
                TestRocheEnv(tempDir, "view_mode_vm_dispatch.preferences_pb").also {
                    envOrNull = it
                }
            val vm =
                MainViewModel(
                        repository = env.repository,
                        settingsRepository = env.settings,
                        savedStateHandle = SavedStateHandle(),
                    )
                    .also { viewModels.add(it) }
            val listsJob = collectInBackground(vm.listsState)
            val feedsJob = collectInBackground(vm.feedsState)
            val inboxJob = collectInBackground(vm.inboxState)

            val defaultAlbum = ViewModeConfig(DisplayViewMode.GRID, showLabels = true)
            val defaultPodcast = ViewModeConfig(DisplayViewMode.GRID, showLabels = false)
            val defaultVideo = ViewModeConfig(DisplayViewMode.GRID, showLabels = true)

            // Rapid sequential taps without awaiting intermediate emissions must not drop writes.
            vm.dispatch(
                MainAction.UpdateViewMode(
                    "list:col-1",
                    ViewModeChange.SetShowLabels(showLabels = false, defaultConfig = defaultAlbum),
                )
            )
            repeat(3) {
                vm.dispatch(
                    MainAction.UpdateViewMode(
                        "list:col-1",
                        ViewModeChange.StepColumns(
                            delta = 1,
                            defaultConfig = defaultAlbum,
                            defaultColumns = 3,
                        ),
                    )
                )
            }
            vm.dispatch(
                MainAction.UpdateViewMode(
                    "feeds:podcast",
                    ViewModeChange.SetMode(
                        mode = DisplayViewMode.LIST,
                        defaultConfig = defaultPodcast,
                    ),
                )
            )
            vm.dispatch(
                MainAction.UpdateViewMode(
                    INBOX_VIDEO_VIEW_MODE_SCOPE_KEY,
                    ViewModeChange.SetShowLabels(showLabels = false, defaultConfig = defaultVideo),
                )
            )
            vm.dispatch(
                MainAction.UpdateViewMode(
                    INBOX_VIDEO_VIEW_MODE_SCOPE_KEY,
                    ViewModeChange.StepColumns(
                        delta = 1,
                        defaultConfig = defaultVideo,
                        defaultColumns = 2,
                    ),
                )
            )

            val expectedAlbum = ViewModeOverride(showLabels = false, columns = 6)
            val expectedPodcast = ViewModeOverride(mode = DisplayViewMode.LIST)
            val expectedVideo = ViewModeOverride(showLabels = false, columns = 3)

            val updatedLists =
                vm.listsState.first {
                    it.settings.viewModeOverrides["list:col-1"] == expectedAlbum
                }
            val updatedFeeds =
                vm.feedsState.first {
                    it.settings.viewModeOverrides["feeds:podcast"] == expectedPodcast
                }
            val updatedInbox =
                vm.inboxState.first {
                    it.settings.viewModeOverrides[INBOX_VIDEO_VIEW_MODE_SCOPE_KEY] == expectedVideo
                }
            assertEquals(expectedAlbum, updatedLists.settings.viewModeOverrides["list:col-1"])
            assertEquals(expectedPodcast, updatedFeeds.settings.viewModeOverrides["feeds:podcast"])
            assertEquals(
                expectedVideo,
                updatedInbox.settings.viewModeOverrides[INBOX_VIDEO_VIEW_MODE_SCOPE_KEY],
            )

            // Returning labels + columns to defaults clears the saved override completely.
            vm.dispatch(
                MainAction.UpdateViewMode(
                    "list:col-1",
                    ViewModeChange.SetShowLabels(showLabels = true, defaultConfig = defaultAlbum),
                )
            )
            repeat(3) {
                vm.dispatch(
                    MainAction.UpdateViewMode(
                        "list:col-1",
                        ViewModeChange.StepColumns(
                            delta = -1,
                            defaultConfig = defaultAlbum,
                            defaultColumns = 3,
                        ),
                    )
                )
            }
            val clearedLists =
                vm.listsState.first { "list:col-1" !in it.settings.viewModeOverrides }
            assertFalse("list:col-1" in clearedLists.settings.viewModeOverrides)
            assertEquals(expectedPodcast, clearedLists.settings.viewModeOverrides["feeds:podcast"])

            listsJob.cancel()
            feedsJob.cancel()
            inboxJob.cancel()
        }

    @Test
    fun `MainScrollStateHolder saves and restores gridPositions and scrolls detached states without hanging`() =
        runTest {
            val listKey = listsDetailScrollKey("col-albums")
            val feedsPodcastKey = feedsGridScrollKey(FeedTypeFilter.PODCAST)
            val feedsYoutubeKey = feedsGridScrollKey(FeedTypeFilter.YOUTUBE)

            val holder =
                MainScrollStateHolder(
                    initialLazyPositions = mapOf(listKey to (12 to 40)),
                    initialGridPositions =
                        mapOf(
                            listKey to (8 to 24),
                            feedsPodcastKey to (15 to 10),
                            feedsYoutubeKey to (4 to 0),
                        ),
                    initialScrollOffsets = mapOf("feeds" to 320),
                )

            val snapshot = holder.toSavedSnapshot()
            val restored = MainScrollStateHolder.fromSavedSnapshot(snapshot)
            assertEquals(8, restored.lazyGridState(listKey).firstVisibleItemIndex)
            assertEquals(24, restored.lazyGridState(listKey).firstVisibleItemScrollOffset)
            assertEquals(15, restored.lazyGridState(feedsPodcastKey).firstVisibleItemIndex)
            assertEquals(4, restored.lazyGridState(feedsYoutubeKey).firstVisibleItemIndex)

            // Detached list + grid states must complete immediately without suspending forever.
            restored.scrollToTop(
                tab = AppTab.LISTS,
                shellState = ShellUiState(selectedCatalogCollectionId = "col-albums"),
            )
            assertEquals(0, restored.lazyListState(listKey).firstVisibleItemIndex)
            assertEquals(0, restored.lazyGridState(listKey).firstVisibleItemIndex)

            restored.scrollToTop(tab = AppTab.FEEDS, shellState = ShellUiState())
            assertEquals(0, restored.lazyGridState(feedsPodcastKey).firstVisibleItemIndex)
            assertEquals(0, restored.lazyGridState(feedsYoutubeKey).firstVisibleItemIndex)
        }
}
