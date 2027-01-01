package com.grayvines.roche.ui

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import coil3.disk.DiskCache
import com.grayvines.roche.core.extractCleanDomain
import com.grayvines.roche.core.resolveFaviconCandidates
import com.grayvines.roche.data.DEFAULT_MUTATION_DEBOUNCE_MS
import com.grayvines.roche.data.InboxWindowQuery
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.catalog.generatorFor
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.SeedData
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertItems
import com.grayvines.roche.data.local.upsertTags
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.observeTestWorkspaceSnapshot
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.tailnetServerApi
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.media.FAILED_RETRY_COOLDOWN_MS
import com.grayvines.roche.media.ImageFailureTracker
import com.grayvines.roche.media.MediaStorageLayout
import com.grayvines.roche.media.RocheImageModel
import com.grayvines.roche.media.RocheImageSourcePipeline
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedSortOrder
import com.grayvines.roche.model.isCrossPeerRescueError
import com.grayvines.roche.playback.AudioBackendListener
import com.grayvines.roche.playback.AudioLoadRequest
import com.grayvines.roche.playback.AudioPlaybackMetadata
import com.grayvines.roche.playback.AudioPlayerBackend
import com.grayvines.roche.playback.PodcastPlaybackOrchestrator
import com.grayvines.roche.playback.PodcastPlayerController
import com.grayvines.roche.playback.SleepTimerMode
import com.grayvines.roche.playback.createManagedPlayerController
import com.grayvines.roche.playback.findNextQueuedAudioEntry
import com.grayvines.roche.ranking.RankBoardState
import com.grayvines.roche.reader.ArticleBlock
import com.grayvines.roche.reader.parseHtmlArticleDocument
import com.grayvines.roche.reader.resolveSafeAnchorHref
import com.grayvines.roche.ui.feeds.FeedStatusFilter
import com.grayvines.roche.ui.feeds.FeedTypeFilter
import com.grayvines.roche.ui.feeds.filterAndSortFeeds
import com.grayvines.roche.ui.ranking.RankSessionAction
import com.grayvines.roche.ui.reader.ReaderUiState
import com.grayvines.roche.ui.reader.resolveActivePlayerEntry
import com.grayvines.roche.ui.reader.resolveActivePlayerFeed
import com.grayvines.roche.ui.settings.buildPeerMeshHealthSummary
import com.grayvines.roche.ui.shell.AddSheetMode
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.addUrlOrFeed
import com.grayvines.roche.ui.shell.entryContextId
import com.grayvines.roche.ui.shell.feedContextId
import com.grayvines.roche.ui.shell.selectedFeedId
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okio.Path.Companion.toOkioPath
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private var testEnvOrNull: com.grayvines.roche.data.TestRocheEnv? = null
    private var viewModelOrNull: MainViewModel? = null

    private val testEnv: com.grayvines.roche.data.TestRocheEnv
        get() =
            testEnvOrNull
                ?: com.grayvines.roche.data
                    .TestRocheEnv(
                        tempDir,
                        "vm_test_settings.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                    .also { testEnvOrNull = it }

    private val database: RocheDatabase
        get() = testEnv.database

    private val settings: SettingsRepository
        get() = testEnv.settings

    private val repository: RocheRepository
        get() = testEnv.repository

    private lateinit var playerBackend: FakeAudioPlayerBackend

    private val viewModel: MainViewModel
        get() =
            viewModelOrNull
                ?: MainViewModel(
                        repository = repository,
                        settingsRepository = settings,
                        playerBackend = playerBackend,
                    )
                    .also { viewModelOrNull = it }

    @BeforeEach
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        playerBackend = FakeAudioPlayerBackend()
    }

    @AfterEach
    fun tearDown() {
        viewModelOrNull?.let { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModelOrNull = null
        testEnvOrNull?.close()
        testEnvOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `OpenAddSheet populates prefilled url and title and CloseAddSheet resets both`() = runTest {
        val modalJob = collectInBackground(viewModel.modalState)

        viewModel.dispatch(MainAction.OpenContextSheet("item-1"))
        viewModel.dispatch(
            MainAction.OpenAddSheet(
                prefilledUrl = "https://example.com/shared",
                prefilledTitle = "Shared Headline",
            )
        )

        val opened = viewModel.modalState.first { it.activeModal.addUrlOrFeed != null }
        val addModal = requireNotNull(opened.activeModal.addUrlOrFeed)
        assertEquals("https://example.com/shared", addModal.prefilledUrl)
        assertEquals("Shared Headline", addModal.prefilledTitle)
        assertNull(opened.activeModal.entryContextId)

        viewModel.dispatch(MainAction.CloseAddSheet)
        val closed = viewModel.modalState.first { it.activeModal.addUrlOrFeed == null }
        assertNull(closed.activeModal.addUrlOrFeed)

        modalJob.cancel()
    }

    @Test
    fun `SaveUrlOrFeed saves entry with prefilled title and clears reader and add sheet state`() =
        runTest {
            val shellJob = collectInBackground(viewModel.shellState)
            val modalJob = collectInBackground(viewModel.modalState)
            val readerJob = collectInBackground(viewModel.readerState)

            viewModel.dispatch(MainAction.OpenReader("item-1"))
            viewModel.dispatch(
                MainAction.OpenAddSheet(
                    prefilledUrl = "https://example.com/shared-article",
                    prefilledTitle = "Shared Article Title",
                )
            )
            viewModel.dispatch(
                MainAction.SaveUrlOrFeed(
                    url = "https://example.com/shared-article",
                    titleOverride = "Shared Article Title",
                    tagCsv = "systems, reading",
                )
            )

            viewModel.shellState.first { it.statusBanner != null }
            val clearedModal = viewModel.modalState.first { it.activeModal.addUrlOrFeed == null }
            val clearedReader = viewModel.readerState.first { it.selectedReaderEntryId == null }
            assertNull(clearedModal.activeModal.addUrlOrFeed)
            assertNull(clearedReader.selectedReaderEntryId)

            val savedEntry =
                repository
                    .observeTestWorkspaceSnapshot()
                    .first { snap ->
                        snap.entries.any {
                            it.url == "https://example.com/shared-article" && it.tags.isNotEmpty()
                        }
                    }
                    .entries
                    .first { it.url == "https://example.com/shared-article" }
            assertEquals("Shared Article Title", savedEntry.title)
            assertEquals(listOf("reading", "systems"), savedEntry.tags)

            shellJob.cancel()
            modalJob.cancel()
            readerJob.cancel()
        }

    @Test
    fun `UpdateReadProgress persists clamped progress to repository`() = runTest {
        database.dao().upsertItems(SeedData.items)
        val inboxJob = collectInBackground(viewModel.inboxState)

        viewModel.dispatch(MainAction.UpdateReadProgress(entryId = "item-1", progress = 0.65))

        val updated =
            repository
                .observeTestWorkspaceSnapshot()
                .first { snap ->
                    snap.entries.any { it.id == "item-1" && abs(it.readProgress - 0.65) < 1e-6 }
                }
                .entries
                .first { it.id == "item-1" }
        assertEquals(0.65, updated.readProgress, 1e-6)

        viewModel.dispatch(MainAction.UpdateReadProgress(entryId = "item-1", progress = 1.4))

        val clamped =
            repository
                .observeTestWorkspaceSnapshot()
                .first { snap ->
                    snap.entries.any { it.id == "item-1" && abs(it.readProgress - 1.0) < 1e-6 }
                }
                .entries
                .first { it.id == "item-1" }
        assertEquals(1.0, clamped.readProgress, 1e-6)

        inboxJob.cancel()
    }

    @Test
    internal fun `DeleteEntry DeleteFeed RefreshFeed and SyncNow update UI state and isSyncing`() =
        runTest {
            database.dao().upsertFeeds(SeedData.feeds)
            database.dao().upsertItems(SeedData.items)
            val inboxJob = collectInBackground(viewModel.inboxState)
            val feedsJob = collectInBackground(viewModel.feedsState)
            val readerJob = collectInBackground(viewModel.readerState)
            val modalJob = collectInBackground(viewModel.modalState)
            val shellJob = collectInBackground(viewModel.shellState)

            // Select a feed and open reader + context sheet for item-1
            viewModel.dispatch(MainAction.FilterByFeed("feed-arxiv-cs-lg"))
            viewModel.dispatch(MainAction.OpenReader("item-1"))
            viewModel.dispatch(MainAction.OpenContextSheet("item-1"))
            val beforeDeleteInbox = viewModel.inboxState.first { it.allEntries.isNotEmpty() }
            val beforeDeleteReader =
                viewModel.readerState.first { it.selectedReaderEntryId == "item-1" }
            assertEquals("item-1", beforeDeleteReader.selectedReaderEntryId)

            // Archive sets undoEvent, and DeleteEntry clears undoEvent while setting statusBanner
            val item2 = requireNotNull(repository.inbox.loadInboxEntry("item-2"))
            viewModel.dispatch(MainAction.ToggleArchive(item2))
            val afterArchive = viewModel.shellState.first { it.undoEvent != null }
            assertEquals("item-2", afterArchive.undoEvent?.itemId)
            assertNull(afterArchive.statusBanner)

            // DeleteEntry closes reader & context sheet, clears undoEvent, and removes entry
            viewModel.dispatch(MainAction.DeleteEntry("item-1"))
            viewModel.inboxState.first { state -> state.allEntries.none { it.id == "item-1" } }
            val afterDeleteShell =
                viewModel.shellState.first { state ->
                    state.statusBanner?.startsWith("Deleted") == true
                }
            assertNull(
                viewModel.readerState
                    .first { it.selectedReaderEntryId == null }
                    .selectedReaderEntryId
            )
            assertNull(
                viewModel.modalState
                    .first { it.activeModal.entryContextId == null }
                    .activeModal
                    .entryContextId
            )
            assertNull(afterDeleteShell.undoEvent)
            assertTrue(afterDeleteShell.statusBanner?.startsWith("Deleted") == true)

            // DeleteFeed clears selectedFeedId when that feed was selected
            viewModel.dispatch(MainAction.DeleteFeed("feed-arxiv-cs-lg"))
            viewModel.feedsState.first { state ->
                state.feeds.none { it.id == "feed-arxiv-cs-lg" }
            }
            val afterDeleteFeed =
                viewModel.shellState.first { state ->
                    state.statusBanner?.startsWith("Unsubscribed") == true
                }
            assertNull(afterDeleteFeed.selectedFeedId)
            assertTrue(afterDeleteFeed.statusBanner?.startsWith("Unsubscribed") == true)

            // StartupSyncIfConfigured is silent when unconfigured or offline, and resets isSyncing
            viewModel.dispatch(MainAction.DismissMessages)
            val dismissed = viewModel.shellState.first { it.statusBanner == null }
            assertFalse(dismissed.isSyncing)
            viewModel.triggerStartupSyncIfConfigured()
            assertFalse(viewModel.shellState.value.isSyncing)
            assertNull(viewModel.shellState.value.statusBanner)

            // Standalone SyncNow (blank serverUrl) polls local feeds without error and resets
            // isSyncing
            viewModel.dispatch(MainAction.SyncNow)
            val afterStandaloneSync =
                viewModel.shellState.first { !it.isSyncing && it.statusBanner != null }
            assertFalse(afterStandaloneSync.isSyncing)
            assertEquals("Feeds are up to date", afterStandaloneSync.statusBanner)

            // SyncNow with configured serverUrl but missing pairing token reports Sync offline and
            // resets isSyncing to false in finally block
            viewModel.dispatch(MainAction.DismissMessages)
            viewModel.shellState.first { it.statusBanner == null }
            settings.update { it.copy(serverUrl = "https://100.64.0.12:8080", bearerToken = "") }
            viewModel.dispatch(MainAction.SyncNow)
            val afterSync =
                viewModel.shellState.first {
                    !it.isSyncing && it.statusBanner?.startsWith("Sync offline") == true
                }
            assertFalse(afterSync.isSyncing)
            assertTrue(afterSync.statusBanner?.startsWith("Sync offline") == true)

            // RefreshFeed sets statusBanner and resets isSyncing to false in finally block
            viewModel.dispatch(MainAction.DismissMessages)
            viewModel.shellState.first { it.statusBanner == null }
            viewModel.dispatch(MainAction.RefreshFeed("feed-2"))
            val afterRefresh =
                viewModel.shellState.first {
                    !it.isSyncing && it.statusBanner?.startsWith("Refresh failed") == true
                }
            assertFalse(afterRefresh.isSyncing)

            inboxJob.cancel()
            feedsJob.cancel()
            readerJob.cancel()
            modalJob.cancel()
            shellJob.cancel()
        }

    @Test
    internal fun `OpenReader marks entry read SelectTab Inbox clears feed scope and SetBottomNavSlot swaps slots`() =
        runTest {
            database.dao().upsertFeeds(SeedData.feeds)
            database.dao().upsertItems(SeedData.items)
            val shellJob = collectInBackground(viewModel.shellState)
            val inboxJob = collectInBackground(viewModel.inboxState)
            val settingsJob = collectInBackground(viewModel.settingsState)

            viewModel.dispatch(MainAction.SelectTab(AppTab.FEEDS))
            viewModel.dispatch(MainAction.FilterByFeed("feed-arxiv-cs-lg"))
            val scoped = viewModel.shellState.first { it.selectedFeedId == "feed-arxiv-cs-lg" }
            assertEquals("feed-arxiv-cs-lg", scoped.selectedFeedId)
            assertEquals(AppTab.FEEDS, scoped.scopeOriginTab)

            viewModel.dispatch(MainAction.NavigateBackFromScope)
            val returned =
                viewModel.shellState.first {
                    it.selectedFeedId == null && it.activeTab == AppTab.FEEDS
                }
            assertNull(returned.selectedFeedId)
            assertNull(returned.scopeOriginTab)

            viewModel.dispatch(MainAction.FilterByFeed("feed-arxiv-cs-lg"))
            viewModel.shellState.first { it.selectedFeedId == "feed-arxiv-cs-lg" }
            viewModel.dispatch(MainAction.SelectTab(AppTab.INBOX))
            val unscoped = viewModel.shellState.first { it.selectedFeedId == null }
            assertNull(unscoped.selectedFeedId)
            assertNull(unscoped.selectedTag)

            viewModel.dispatch(MainAction.OpenReader("item-1"))
            val afterRead =
                viewModel.inboxState.first { state ->
                    state.allEntries.any { it.id == "item-1" && it.isRead }
                }
            assertTrue(afterRead.visibleEntries.any { it.id == "item-1" })
            assertTrue(!afterRead.allEntries.first { it.id == "item-1" }.readAt.isNullOrBlank())

            assertEquals(
                listOf(
                    AppTab.HOME,
                    AppTab.INBOX,
                    AppTab.LISTS,
                    AppTab.FEEDS,
                    AppTab.BOARDS,
                ),
                viewModel.settingsState.value.settings.bottomNavTabs,
            )

            viewModel.dispatch(MainAction.SetBottomNavSlot(1, AppTab.OFFLINE))
            val afterNavUpdate =
                viewModel.settingsState.first { it.settings.bottomNavTabs[1] == AppTab.OFFLINE }
            assertEquals(
                listOf(
                    AppTab.HOME,
                    AppTab.OFFLINE,
                    AppTab.LISTS,
                    AppTab.FEEDS,
                    AppTab.BOARDS,
                ),
                afterNavUpdate.settings.bottomNavTabs,
            )

            viewModel.dispatch(MainAction.ResetBottomNavTabs)
            val afterNavReset =
                viewModel.settingsState.first {
                    it.settings.bottomNavTabs == AppTab.defaultBottomTabs
                }
            assertEquals(
                listOf(
                    AppTab.HOME,
                    AppTab.INBOX,
                    AppTab.LISTS,
                    AppTab.FEEDS,
                    AppTab.BOARDS,
                ),
                afterNavReset.settings.bottomNavTabs,
            )
            shellJob.cancel()
            inboxJob.cancel()
            settingsJob.cancel()
        }

    @Test
    internal fun `observeFeeds observeTags and filterAndSortFeeds sort case insensitively`() =
        runTest {
            val mixedFeeds =
                listOf(
                    testFeed("f-hn", "Hacker News"),
                    testFeed("f-arx", "arXiv cs.LG"),
                    testFeed("f-ars", "Ars Technica"),
                    testFeed("f-dan", "danluu.com"),
                )
            val mixedTags =
                listOf(
                    TagRow(id = "t-sql", name = "SQLite"),
                    TagRow(id = "t-arx", name = "arXiv"),
                    TagRow(id = "t-dist", name = "Distributed"),
                    TagRow(id = "t-comp", name = "compilers"),
                )
            database.dao().upsertFeeds(mixedFeeds)
            database.dao().upsertTags(mixedTags)
            val feedsJob = collectInBackground(viewModel.feedsState)
            val state =
                viewModel.feedsState.first {
                    it.feeds.size == mixedFeeds.size && it.tags.size == mixedTags.size
                }
            assertEquals(
                listOf("Ars Technica", "arXiv cs.LG", "danluu.com", "Hacker News"),
                state.feeds.map { it.title },
            )
            assertEquals(
                listOf("arXiv", "compilers", "Distributed", "SQLite"),
                state.tags.map { it.name },
            )
            val unreadSorted =
                filterAndSortFeeds(
                    activeFeeds =
                        state.feeds.mapIndexed { idx, feed -> feed.copy(unreadCount = idx) },
                    archivedFeeds = emptyList(),
                    statusFilter = FeedStatusFilter.UNREAD,
                    typeFilter = FeedTypeFilter.ALL,
                    sortOrder = FeedSortOrder.UNREAD_FIRST,
                )
            assertEquals(
                listOf("Hacker News", "danluu.com", "arXiv cs.LG"),
                unreadSorted.map { it.title },
            )
            feedsJob.cancel()
        }

    @Test
    internal fun `extractCleanDomain and favicon resolvers handle unescaped path characters`() {
        val urlWithSpaces = "https://www.ArsTechnica.com:8443/2026/04/my article [draft]|v2?q=a b#s"
        assertEquals("arstechnica.com", extractCleanDomain(urlWithSpaces))
        assertEquals(
            listOf(
                "https://www.arstechnica.com:8443/favicon.ico",
                "https://www.arstechnica.com:8443/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/arstechnica.com.ico",
            ),
            resolveFaviconCandidates(siteUrl = urlWithSpaces),
        )
        assertEquals("", extractCleanDomain("   "))
        assertTrue(resolveFaviconCandidates(siteUrl = "not a url").isEmpty())
        assertTrue(resolveFaviconCandidates(siteUrl = "http://localhost:8080/feed.xml").isEmpty())
    }

    @Test
    internal fun `cross peer rescue check and on device poll action update ui state`() = runTest {
        val localPeerId = "peer-local-1"
        val onDeviceFeed =
            FeedItem(
                id = "f-1",
                title = "Local Feed",
                url = "https://example.com/1.xml",
                siteUrl = null,
                feedType = com.grayvines.roche.model.FeedType.RSS,
                unreadCount = 0,
                lastPolledBy = localPeerId,
            )
        val rescueFeed =
            onDeviceFeed.copy(
                id = "f-3",
                lastPolledBy = "server",
                lastError = "HTTP 403",
                lastErrorBy = "server",
            )
        assertFalse(onDeviceFeed.isCrossPeerRescueError(localPeerId))
        assertTrue(rescueFeed.isCrossPeerRescueError(localPeerId))
        assertEquals(
            "1 of 3 feeds last polled on-device · 1 peer error rescue ready",
            buildPeerMeshHealthSummary(
                totalFeeds = 3,
                onDevicePolledCount = 1,
                rescueReadyCount = 1,
            ),
        )

        val shellJob = collectInBackground(viewModel.shellState)
        viewModel.dispatch(MainAction.PollFeedsOnDeviceNow)
        val updated =
            viewModel.shellState.first {
                it.statusBanner == "All cooperative feeds are up to date"
            }
        assertEquals("All cooperative feeds are up to date", updated.statusBanner)
        shellJob.cancel()
    }

    @Test
    internal fun `rename feed bulk tag archive unread and reader font scale update state`() =
        runTest {
            database.dao().upsertFeeds(listOf(testFeed("f-polish", "Old Title")))
            database
                .dao()
                .upsertItem(
                    testItem(
                        id = "i-polish",
                        title = "Speculative Paper",
                        feedId = "f-polish",
                        status = "unread",
                    )
                )
            val settingsJob = collectInBackground(viewModel.settingsState)
            val feedsJob = collectInBackground(viewModel.feedsState)
            val inboxJob = collectInBackground(viewModel.inboxState)
            val shellJob = collectInBackground(viewModel.shellState)

            viewModel.dispatch(MainAction.SetReaderFontScale(1.15f))
            val scaled = viewModel.settingsState.first { it.settings.readerFontScale == 1.15f }
            assertEquals(1.15f, scaled.settings.readerFontScale, 0.001f)

            viewModel.dispatch(MainAction.RenameFeed("f-polish", "Renamed Feed"))
            viewModel.feedsState.first { state ->
                state.feeds.any { it.id == "f-polish" && it.title == "Renamed Feed" }
            }
            val renamedInbox =
                viewModel.inboxState.first { state ->
                    state.visibleEntries.firstOrNull { it.id == "i-polish" }?.feedTitle ==
                        "Renamed Feed"
                }
            viewModel.shellState.first { it.statusBanner == "Renamed feed to \"Renamed Feed\"" }
            assertEquals(
                "Renamed Feed",
                renamedInbox.visibleEntries.first { it.id == "i-polish" }.feedTitle,
            )

            viewModel.dispatch(
                MainAction.UpdateFeedUrl("f-polish", "https://updated-polish.example.com/feed.xml")
            )
            viewModel.shellState.first { state ->
                val banner = state.statusBanner
                banner != null &&
                    banner.startsWith("Updated feed URL") &&
                    banner != "Updated feed URL — refreshing…"
            }
            val urlUpdated =
                viewModel.feedsState.first { state ->
                    state.feeds.any {
                        it.id == "f-polish" &&
                            it.url == "https://updated-polish.example.com/feed.xml"
                    } && state.refreshingFeedIds.isEmpty()
                }
            assertEquals(
                "https://updated-polish.example.com/feed.xml",
                urlUpdated.feeds.first { it.id == "f-polish" }.url,
            )

            viewModel.dispatch(MainAction.UpdateFeedUrl("f-polish", "ftp://bad.example.com/rss"))
            viewModel.shellState.first { state ->
                state.statusBanner?.startsWith("Feed URL update failed") == true
            }
            assertEquals(
                "https://updated-polish.example.com/feed.xml",
                viewModel.feedsState.value.feeds.first { it.id == "f-polish" }.url,
            )

            viewModel.dispatch(MainAction.ApplyTagToFeed("f-polish", "Systems"))
            val taggedInbox =
                viewModel.inboxState.first { state ->
                    state.visibleEntries
                        .firstOrNull { it.id == "i-polish" }
                        ?.tags
                        ?.contains("systems") == true && state.tags.any { it.name == "systems" }
                }
            viewModel.shellState.first { it.statusBanner == "Tagged 1 entry with #systems" }
            assertTrue(taggedInbox.tags.any { it.name == "systems" })

            viewModel.dispatch(MainAction.ArchiveFeedUnread("f-polish"))
            viewModel.inboxState.first { state ->
                state.visibleEntries.none { it.id == "i-polish" }
            }
            val archivedShell = viewModel.shellState.first { it.undoEvent != null }
            assertTrue(archivedShell.undoEvent?.message?.isNotBlank() == true)
            settingsJob.cancel()
            feedsJob.cancel()
            inboxJob.cancel()
            shellJob.cancel()
        }

    @Test
    internal fun `toggle feed archive moves feed to archivedFeeds and preserves reading history`() =
        runTest {
            database.dao().upsertFeeds(listOf(testFeed("f-archive", "Archivable Feed")))
            database
                .dao()
                .upsertItem(
                    testItem(
                        id = "i-archive",
                        title = "Preserved Entry",
                        feedId = "f-archive",
                        status = "unread",
                    )
                )
            val feedsJob = collectInBackground(viewModel.feedsState)
            val modalJob = collectInBackground(viewModel.modalState)
            val shellJob = collectInBackground(viewModel.shellState)
            val inboxJob = collectInBackground(viewModel.inboxState)

            viewModel.dispatch(MainAction.OpenFeedContextSheet("f-archive"))
            viewModel.modalState.first { it.activeModal.feedContextId == "f-archive" }
            viewModel.dispatch(MainAction.ToggleFeedArchive("f-archive"))
            viewModel.feedsState.first { state ->
                state.archivedFeeds.any { it.id == "f-archive" } &&
                    state.activeFeeds.none { it.id == "f-archive" }
            }
            viewModel.modalState.first { it.activeModal.feedContextId == null }
            val feedArchivedShell =
                viewModel.shellState.first { state ->
                    state.statusBanner?.startsWith("Paused feed") == true
                }
            assertTrue(feedArchivedShell.statusBanner?.startsWith("Paused feed") == true)
            assertTrue(
                viewModel.inboxState
                    .first { it.allEntries.any { e -> e.id == "i-archive" } }
                    .allEntries
                    .any { it.id == "i-archive" }
            )

            viewModel.dispatch(MainAction.ToggleFeedArchive("f-archive"))
            viewModel.feedsState.first { state ->
                state.activeFeeds.any { it.id == "f-archive" } &&
                    state.archivedFeeds.none { it.id == "f-archive" }
            }
            val feedUnarchivedShell =
                viewModel.shellState.first { state ->
                    state.statusBanner?.startsWith("Resumed feed") == true
                }
            assertTrue(feedUnarchivedShell.statusBanner?.startsWith("Resumed feed") == true)
            feedsJob.cancel()
            modalJob.cancel()
            shellJob.cancel()
            inboxJob.cancel()
        }

    @Test
    internal fun `search scope filters match snippets and html headings extract cleanly`() {
        val entry =
            testItem(id = "i-1", title = "Title").let {
                com.grayvines.roche.model.InboxEntry(
                    id = it.id,
                    feedId = it.feedId,
                    feedTitle = it.feedTitle,
                    title = "Distributed Speculative Decoding",
                    url = it.url,
                    author = "A. Author",
                    summary = "Wait-free verification schedules reduce token latency on edge.",
                    contentText = null,
                    contentHtml = "<h2>Introduction</h2><p>Body</p><h3>Benchmarks</h3>",
                    contentType = com.grayvines.roche.model.ContentType.PDF,
                    status = com.grayvines.roche.model.ItemStatus.UNREAD,
                    isFavorite = true,
                    isCachedOffline = false,
                    publishedAt = "1m",
                    createdAt = it.createdAt,
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = null,
                    tags = emptyList(),
                )
            }
        assertTrue(
            com.grayvines.roche.data.matchesSearchScopeFilter(
                entry,
                com.grayvines.roche.data.SearchScopeFilter.PAPERS,
            )
        )
        assertFalse(
            com.grayvines.roche.data.matchesSearchScopeFilter(
                entry,
                com.grayvines.roche.data.SearchScopeFilter.VIDEOS,
            )
        )
        val snippet = com.grayvines.roche.data.extractSearchMatchSnippet(entry, "latency")
        assertTrue(snippet?.contains("latency", ignoreCase = true) == true)
        assertNull(com.grayvines.roche.data.extractSearchMatchSnippet(entry, "Speculative"))
        assertEquals(
            listOf("Introduction", "Benchmarks"),
            parseHtmlArticleDocument(entry.contentHtml.orEmpty()).outlineHeadings,
        )
    }

    @Test
    internal fun `initial load emits persisted Room items before startup sync and reader loads full oversized html`() =
        runTest {
            val oversizedHtml = "<p>" + "A".repeat(100_000) + "</p><p>Tail Marker</p>"
            database
                .dao()
                .upsertFeed(
                    FeedRow(
                        id = "f-1",
                        title = "Test Feed",
                        url = "https://example.com/feed.xml",
                        siteUrl = null,
                        feedType = "rss",
                    )
                )
            database
                .dao()
                .upsertItem(
                    testItem(id = "item-large", title = "Persisted Oversized Entry")
                        .copy(contentHtml = oversizedHtml, contentText = "B".repeat(90_000))
                )

            // Construct a cold repository + ViewModel against the already-persisted Room DB so the
            // first snapshot load observes the persisted row instead of an empty @BeforeEach DB.
            val snapshotGate = CompletableDeferred<Unit>()
            val coldRepo =
                mockRepository(
                    database = database,
                    settings = settings,
                    transport = { HttpResponse(statusCode = 200, body = "{}") },
                    beforeDomainLoad = { snapshotGate.await() },
                    dispatchers = testDispatchers(testDispatcher),
                )
            val coldViewModel =
                MainViewModel(
                    repository = coldRepo,
                    settingsRepository = settings,
                    playerBackend = FakeAudioPlayerBackend(),
                )
            try {
                assertTrue(coldViewModel.shellState.value.isInitialLoading)
                assertTrue(coldViewModel.inboxState.value.isInitialLoading)
                assertTrue(coldViewModel.inboxState.value.visibleEntries.isEmpty())

                val inboxJob = collectInBackground(coldViewModel.inboxState)
                val readerJob = collectInBackground(coldViewModel.readerState)
                snapshotGate.complete(Unit)
                val loadedState = coldViewModel.inboxState.first { !it.isInitialLoading }
                assertFalse(loadedState.isInitialLoading)
                assertEquals(1, loadedState.visibleEntries.size)
                val listEntry = loadedState.visibleEntries.single()
                assertEquals("Persisted Oversized Entry", listEntry.title)
                assertNull(listEntry.contentHtml)
                assertNull(listEntry.contentText)
                assertEquals("1m", listEntry.readEstimateLabel)

                coldViewModel.dispatch(MainAction.OpenReader("item-large"))
                val readerState =
                    coldViewModel.readerState.first {
                        it.activeReaderEntry?.isRead == true &&
                            it.activeReaderEntry.contentHtml?.contains("Tail Marker") == true
                    }
                assertEquals(
                    oversizedHtml.length,
                    readerState.activeReaderEntry?.contentHtml?.length,
                )
                assertEquals(90_000, readerState.activeReaderEntry?.contentText?.length)

                coldViewModel.dispatch(MainAction.CloseReader)
                val closedState =
                    coldViewModel.readerState.first { it.selectedReaderEntryId == null }
                assertNull(closedState.readerContent)

                val mathPlainText = "if x < 5 " + "word ".repeat(540) + "then y > 10"
                assertEquals("2m", com.grayvines.roche.core.formatArticleMinutes(mathPlainText))

                inboxJob.cancel()
                readerJob.cancel()
            } finally {
                snapshotGate.complete(Unit)
                coldViewModel.playerController.releaseController()
                coldViewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    internal fun `interleaved queue and audio autoplay skip non-audio articles and apply podcast speed`() =
        runTest {
            val podcastFeed =
                FeedRow(
                    id = "f-podcast",
                    title = "Oxide and Friends",
                    url = "https://oxide.computer/podcasts/rss.xml",
                    siteUrl = "https://oxide.computer",
                    feedType = "podcast",
                    autoDownloadEpisodes = true,
                    customPlaybackSpeed = 2.65f,
                )
            val ep1 =
                testItem(id = "ep-1", title = "Ep 1: Async Rust", feedId = "f-podcast")
                    .copy(
                        feedTitle = "Oxide and Friends",
                        contentType = "audio",
                        audioUrl = "https://cdn.oxide.computer/ep1.mp3",
                        duration = "01:12:00",
                        summary = "<p>00:00 Intro<br/>12:30 Tokio Internals<br/>45:10 Q&amp;A</p>",
                    )
            val articleMid =
                testItem(id = "art-mid", title = "Interleaved Article", feedId = "f-1")
                    .copy(contentType = "article")
            val ep2 =
                testItem(id = "ep-2", title = "Ep 2: Hubris OS", feedId = "f-podcast")
                    .copy(
                        feedTitle = "Oxide and Friends",
                        contentType = "audio",
                        audioUrl = "https://cdn.oxide.computer/ep2.mp3",
                        duration = "54:20",
                    )
            val ep3 =
                testItem("ep-3", "Ep 3: Async I/O", "f-podcast")
                    .copy(
                        feedTitle = "Oxide and Friends",
                        contentType = "audio",
                        audioUrl = "https://cdn.oxide.computer/ep3.mp3",
                        duration = "41:00",
                    )
            database.dao().upsertFeeds(listOf(testFeed("f-1", "Systems Blog"), podcastFeed))
            database.dao().upsertItems(listOf(ep1, articleMid, ep2, ep3))

            val inboxJob = collectInBackground(viewModel.inboxState)
            val queueJob = collectInBackground(viewModel.queueState)
            val shellJob = collectInBackground(viewModel.shellState)
            val starredJob = collectInBackground(viewModel.starredState)
            val readerJob = collectInBackground(viewModel.readerState)
            viewModel.inboxState.first { it.allEntries.size == 4 }

            // Audio Up Next accepts playable audio only; non-audio articles go to synced want:read
            viewModel.dispatch(MainAction.AddToQueue("ep-1"))
            viewModel.queueState.first { it.queueEntries.map { e -> e.id } == listOf("ep-1") }
            viewModel.dispatch(MainAction.AddToQueue("art-mid"))
            viewModel.dispatch(MainAction.AddToQueue("ep-2"))
            val queuedState = viewModel.queueState.first { it.queueEntries.size == 2 }
            assertEquals(listOf("ep-1", "ep-2"), queuedState.queueEntries.map { it.id })
            assertEquals(
                "ep-1",
                findNextQueuedAudioEntry(
                        queuedState.entryById,
                        queuedState.audioQueueEntryIds,
                        excludeEntryId = null,
                    )
                    ?.id,
            )

            // Play ep-1: applies podcast customPlaybackSpeed (2.65x), parses chapters, sets
            // next queued audio to ep-2
            viewModel.dispatch(MainAction.PlayAudioEntry("ep-1", openFullscreen = true))
            val playingEp1Player =
                viewModel.playerState.first { it.currentEntryId == "ep-1" && !it.isBuffering }
            viewModel.shellState.first { it.isPlayerFullscreenOpen }
            assertEquals(2.65f, playingEp1Player.playbackSpeed, 1e-3f)
            assertEquals(3, playingEp1Player.chapters.size)
            assertEquals("Tokio Internals", playingEp1Player.chapters[1].title)
            val currentQueue = viewModel.queueState.value
            assertEquals(
                "ep-2",
                findNextQueuedAudioEntry(
                        currentQueue.entryById,
                        currentQueue.audioQueueEntryIds,
                        excludeEntryId = "ep-1",
                    )
                    ?.id,
            )

            // Seek ep-1 to 25%, then SkipToNextQueuedAudio: must NOT archive ep-1 or mark its
            // progress 1.0; rotates ep-1 behind ep-2 and starts ep-2; ep-1 stays in In Progress
            viewModel.dispatch(MainAction.SeekPlayerToFraction(0.25f))
            viewModel.inboxState.first {
                abs(it.allEntries.first { e -> e.id == "ep-1" }.readProgress - 0.25) < 1e-2
            }
            viewModel.dispatch(MainAction.SkipToNextQueuedAudio)
            viewModel.playerState.first { it.currentEntryId == "ep-2" && !it.isBuffering }
            val playingEp2Queue =
                viewModel.queueState.first {
                    it.queueEntries.map { e -> e.id } == listOf("ep-2", "ep-1") &&
                        it.inProgressItems.any { item -> item.entryId == "ep-1" }
                }
            val skippedEp1 = viewModel.inboxState.value.allEntries.first { it.id == "ep-1" }
            assertFalse(skippedEp1.isArchived)
            assertEquals(0.25, skippedEp1.readProgress, 1e-2)
            assertEquals(
                listOf("ep-2", "ep-1"),
                playingEp2Queue.queueEntries.map { it.id },
            )
            assertFalse(
                viewModel.inboxState.value.allEntries.first { it.id == "art-mid" }.isArchived
            )

            // Actual episode completion DOES mark ep-2 100% read & archived and autoplays ep-1
            viewModel.playerController.handleActiveEpisodeFinished()
            viewModel.playerState.first { it.currentEntryId == "ep-1" && !it.isBuffering }
            val afterEp2CompletedInbox =
                viewModel.inboxState.first {
                    it.visibleEntries.none { e -> e.id == "ep-2" } &&
                        !it.visibleEntries.first { e -> e.id == "ep-1" }.readAt.isNullOrBlank()
                }
            val afterEp2CompletedQueue =
                viewModel.queueState.first { it.queueEntries.map { e -> e.id } == listOf("ep-1") }
            val ep2History = requireNotNull(repository.inbox.loadInboxEntry("ep-2"))
            val ep1History = afterEp2CompletedInbox.visibleEntries.first { it.id == "ep-1" }
            assertTrue(ep2History.isArchived)
            assertEquals(1.0, ep2History.readProgress, 1e-3)
            assertTrue(!ep1History.readAt.isNullOrBlank())
            assertTrue(!ep2History.readAt.isNullOrBlank())
            assertTrue(ep2History.isFinished)
            assertEquals("Played now · Finished", ep2History.formattedListeningHistoryLabel)
            assertEquals(listOf("ep-1"), afterEp2CompletedQueue.queueEntries.map { it.id })

            // Verify favoriting/starring a podcast episode adds it to starredEntries
            viewModel.dispatch(MainAction.ToggleStar("ep-1"))
            viewModel.starredState.first { state -> state.starredEntries.any { it.id == "ep-1" } }
            assertTrue(
                viewModel.inboxState
                    .first { it.allEntries.first { e -> e.id == "ep-1" }.isFavorite }
                    .allEntries
                    .first { it.id == "ep-1" }
                    .isFavorite
            )

            // Reorder audio Up Next queue and test speed & podcast settings
            viewModel.dispatch(MainAction.AddToQueue("ep-3"))
            viewModel.queueState.first {
                it.queueEntries.map { e -> e.id } == listOf("ep-1", "ep-3")
            }
            viewModel.dispatch(MainAction.MoveQueueItemToTop("ep-3"))
            val reordered =
                viewModel.queueState.first {
                    it.queueEntries.map { e -> e.id } == listOf("ep-3", "ep-1")
                }
            assertEquals(listOf("ep-3", "ep-1"), reordered.queueEntries.map { it.id })

            viewModel.dispatch(MainAction.ReorderQueue(listOf("ep-1", "ep-3")))
            val dragReordered =
                viewModel.queueState.first {
                    it.queueEntries.map { e -> e.id } == listOf("ep-1", "ep-3")
                }
            assertEquals(listOf("ep-1", "ep-3"), dragReordered.queueEntries.map { it.id })
            viewModel.dispatch(MainAction.ReorderQueue(listOf("ep-3", "ep-1")))
            viewModel.queueState.first {
                it.queueEntries.map { e -> e.id } == listOf("ep-3", "ep-1")
            }

            viewModel.dispatch(
                MainAction.SetPlaybackSpeed(speed = 2.75f, applyToCurrentPodcast = true)
            )
            viewModel.readerState.first {
                abs((it.resolveActivePlayerFeed("ep-1")?.customPlaybackSpeed ?: 0f) - 2.75f) < 1e-3f
            }
            assertEquals(2.75f, viewModel.playerState.value.playbackSpeed, 1e-3f)

            // Explicitly marking active episode finished clears active player and removes from
            // audio Up Next queue
            viewModel.dispatch(MainAction.MarkFeedEntryFinished("ep-1"))
            viewModel.playerState.first { it.currentEntryId == null }
            viewModel.queueState.first { it.queueEntries.map { e -> e.id } == listOf("ep-3") }
            viewModel.inboxState.first { it.visibleEntries.none { e -> e.id == "ep-1" } }
            viewModel.transientState.first { it.optimisticArchives.isEmpty() }
            assertTrue(requireNotNull(repository.inbox.loadInboxEntry("ep-1")).isArchived)

            inboxJob.cancel()
            queueJob.cancel()
            shellJob.cancel()
            starredJob.cancel()
            readerJob.cancel()
        }

    @Test
    fun `playback backend handles lock screen transport and playback speed events`() = runTest {
        val podcastFeed = testFeed("f-pod", "Systems Cast").copy(feedType = "podcast")
        val ep1 =
            testItem("ep-a", "Episode A", "f-pod")
                .copy(
                    feedTitle = "Systems Cast",
                    contentType = "audio",
                    audioUrl = "https://example.com/a.mp3",
                    duration = "30:00",
                )
        val ep2 =
            testItem("ep-b", "Episode B", "f-pod")
                .copy(
                    feedTitle = "Systems Cast",
                    contentType = "audio",
                    audioUrl = "https://example.com/b.mp3",
                    duration = "40:00",
                )
        database.dao().upsertFeeds(listOf(podcastFeed))
        database.dao().upsertItems(listOf(ep1, ep2))

        val inboxJob = collectInBackground(viewModel.inboxState)
        val queueJob = collectInBackground(viewModel.queueState)
        viewModel.inboxState.first { it.allEntries.size == 2 }
        viewModel.dispatch(MainAction.AddToQueue("ep-a"))
        viewModel.dispatch(MainAction.AddToQueue("ep-b"))
        viewModel.queueState.first { it.queueEntries.size == 2 }
        viewModel.dispatch(MainAction.PlayAudioEntry("ep-a"))

        viewModel.playerState.first {
            it.currentEntryId == "ep-a" && !it.isBuffering && it.hasNextQueuedAudio
        }
        assertEquals("Episode A", playerBackend.lastMetadata?.episodeTitle)
        assertTrue(playerBackend.lastHasNextQueuedAudio)

        // Seek, Pause & Play via Media3 Player.Listener external events
        playerBackend.emitExternalSeek(60_000L)
        assertEquals(60_000L, viewModel.playerController.state.value.positionMs)
        playerBackend.emitExternalSeek(90_000L)
        assertEquals(90_000L, viewModel.playerController.state.value.positionMs)
        playerBackend.emitExternalSeek(75_000L)
        assertEquals(75_000L, viewModel.playerController.state.value.positionMs)
        playerBackend.emitExternalPlayState(false)
        assertFalse(viewModel.playerController.state.value.isPlaying)
        playerBackend.emitExternalPlayState(true)
        assertTrue(viewModel.playerController.state.value.isPlaying)

        // Lock-screen Skip to Next advances to ep-b even when UI slices have zero active UI
        // subscribers (app in background).
        inboxJob.cancel()
        queueJob.cancel()
        viewModel.playerController.requestSkipToNext()
        viewModel.playerController.state.first { it.currentEntryId == "ep-b" && !it.isBuffering }
        assertEquals("Episode B", playerBackend.lastMetadata?.episodeTitle)
        assertTrue(playerBackend.lastHasNextQueuedAudio)
        assertFalse(repository.inbox.loadInboxEntry("ep-a")!!.isArchived)

        // Changing playback speed from MediaSession respects podcast customPlaybackSpeed
        viewModel.dispatch(MainAction.SetRememberPodcastSpeed("f-pod", true))
        repository.domainStreams.feeds.first { feeds ->
            feeds.feeds.firstOrNull { it.id == "f-pod" }?.customPlaybackSpeed != null
        }
        playerBackend.emitExternalSpeed(1.75f)
        val updatedFeeds =
            repository.domainStreams.feeds.first { feeds ->
                val spd = feeds.feeds.firstOrNull { it.id == "f-pod" }?.customPlaybackSpeed ?: 0f
                abs(spd - 1.75f) < 1e-3f
            }
        assertEquals(1.75f, viewModel.playerController.state.value.playbackSpeed, 1e-3f)
        assertEquals(
            1.75f,
            updatedFeeds.feeds.first { it.id == "f-pod" }.customPlaybackSpeed ?: 0f,
            1e-3f,
        )
        viewModel.playerController.stopAndClear()
    }

    @Test
    internal fun `playback backend failure stops playback without silent ticking and SetSmartRewind persists`() =
        runTest {
            val podcastFeed = testFeed("f-pod", "Systems Cast").copy(feedType = "podcast")
            val ep =
                testItem("ep-fail", "Unreachable Episode", "f-pod")
                    .copy(
                        feedTitle = "Systems Cast",
                        contentType = "audio",
                        audioUrl = "https://example.com/unreachable.mp3",
                        duration = "20:00",
                    )
            database.dao().upsertFeeds(listOf(podcastFeed))
            database.dao().upsertItems(listOf(ep))

            val inboxJob = collectInBackground(viewModel.inboxState)
            val shellJob = collectInBackground(viewModel.shellState)
            val settingsJob = collectInBackground(viewModel.settingsState)
            viewModel.inboxState.first { it.allEntries.size == 1 }

            playerBackend.failNextLoad = true
            viewModel.dispatch(MainAction.PlayAudioEntry("ep-fail"))
            viewModel.shellState.first {
                it.statusBanner == PodcastPlayerController.DEFAULT_PLAYBACK_ERROR_MESSAGE
            }
            assertFalse(viewModel.playerState.value.isPlaying)
            assertFalse(viewModel.playerState.value.isBuffering)
            val failedEntry = viewModel.inboxState.value.allEntries.first { it.id == "ep-fail" }
            assertFalse(failedEntry.isArchived)
            assertEquals(0.0, failedEntry.readProgress, 1e-4)

            // Recovering when connection returns reloads and plays cleanly
            playerBackend.failNextLoad = false
            viewModel.dispatch(MainAction.TogglePlayPause)
            val resumedState = viewModel.playerState.first { it.isPlaying && !it.isBuffering }
            assertTrue(resumedState.isPlaying)

            // Toggle Smart Rewind off and back on
            viewModel.dispatch(MainAction.SetSmartRewind(false))
            viewModel.settingsState.first { !it.settings.smartRewindEnabled }
            assertFalse(viewModel.playerState.first { !it.smartRewindEnabled }.smartRewindEnabled)
            viewModel.dispatch(MainAction.SetSmartRewind(true))
            viewModel.settingsState.first { it.settings.smartRewindEnabled }
            assertTrue(viewModel.playerState.first { it.smartRewindEnabled }.smartRewindEnabled)

            viewModel.playerController.stopAndClear()
            inboxJob.cancel()
            shellJob.cancel()
            settingsJob.cancel()
        }

    @Test
    internal fun `HTML anchor sanitizer resolves relative links and ImageFailureTracker enforces retry cooldown`() =
        runTest {
            assertEquals(
                "https://blog.example.com/2026/other-post",
                resolveSafeAnchorHref("/2026/other-post", "https://blog.example.com/posts/intro"),
            )
            assertEquals(
                "https://blog.example.com/posts/part-2.html",
                resolveSafeAnchorHref("part-2.html", "https://blog.example.com/posts/intro"),
            )
            assertEquals(
                "mailto:editor@example.com",
                resolveSafeAnchorHref("mailto:editor@example.com", "https://blog.example.com"),
            )
            assertNull(resolveSafeAnchorHref("javascript:alert(1)", "https://blog.example.com"))
            assertNull(resolveSafeAnchorHref("/relative/only", null))

            val blocks =
                parseHtmlArticleDocument(
                        rawHtml =
                            """<p>Read <a href="/archive">the archive</a> or <a href="javascript:void(0)">bad link</a>.</p>""",
                        baseUrl = "https://blog.example.com/entry/1",
                    )
                    .blocks
            val paragraphHtml = (blocks.single() as ArticleBlock.Paragraph).html
            assertTrue("""href="https://blog.example.com/archive"""" in paragraphHtml)
            assertFalse("javascript:" in paragraphHtml)
            assertTrue("bad link" in paragraphHtml)

            // ImageFailureTracker retries transient failures after FAILED_RETRY_COOLDOWN_MS
            var nowMs = 1_000L
            val tracker = ImageFailureTracker(clockMs = { nowMs })
            val imageUrl = "https://example.com/thumb.jpg"
            assertFalse(tracker.isRecentlyFailed(imageUrl))
            tracker.recordFailure(imageUrl)

            // Within 60s cooldown, avoids hammering failed URL
            nowMs += 10_000L
            assertTrue(tracker.isRecentlyFailed(imageUrl))

            // After 60s cooldown expires, allows retry
            nowMs += FAILED_RETRY_COOLDOWN_MS
            assertFalse(tracker.isRecentlyFailed(imageUrl))
        }

    @Test
    internal fun `settingsState caches localNetworkTier without IPC on ticks and refreshes on sync`() =
        runTest {
            var currentTier = NetworkTier.CELLULAR
            var tierQueryCount = 0
            val countingRepo =
                mockRepository(
                    database = database,
                    settings = settings,
                    transport = { HttpResponse(statusCode = 200, body = "{}") },
                    networkTierProvider =
                        NetworkTierProvider {
                            tierQueryCount++
                            currentTier
                        },
                    dispatchers = testDispatchers(testDispatcher),
                )
            val localBackend = FakeAudioPlayerBackend()
            val localVm =
                MainViewModel(
                    repository = countingRepo,
                    settingsRepository = settings,
                    playerBackend = localBackend,
                )
            val shellJob = collectInBackground(localVm.shellState)
            val settingsJob = collectInBackground(localVm.settingsState)
            val inboxJob = collectInBackground(localVm.inboxState)
            val searchJob = collectInBackground(localVm.searchState)
            val readerJob = collectInBackground(localVm.readerState)
            try {
                assertEquals(1, tierQueryCount)

                localVm.shellState.first { !it.isInitialLoading }
                val initialSettings = localVm.settingsState.first()
                assertEquals(NetworkTier.CELLULAR, initialSettings.localNetworkTier)
                assertEquals(1, tierQueryCount)

                val podcastFeed = testFeed("f-tier-pod", "Systems Cast").copy(feedType = "podcast")
                val episode =
                    testItem("ep-tier-1", "Episode 1", "f-tier-pod")
                        .copy(
                            contentType = "audio",
                            audioUrl = "https://example.com/tier-1.mp3",
                            duration = "10:00",
                        )
                database.dao().upsertFeeds(listOf(podcastFeed))
                database.dao().upsertItems(listOf(episode))
                localVm.inboxState.first { it.allEntries.size == 1 }

                localVm.dispatch(MainAction.SelectTab(AppTab.FEEDS))
                localVm.shellState.first { it.activeTab == AppTab.FEEDS }
                localVm.dispatch(MainAction.UpdateSearchQuery("Episode"))
                localVm.awaitBackgroundUiWorkForTest()
                localVm.searchState.first { it.searchQuery == "Episode" }
                localVm.dispatch(MainAction.PlayAudioEntry("ep-tier-1"))
                localVm.playerState.first { it.currentEntryId == "ep-tier-1" && !it.isBuffering }
                localVm.readerState.first { it.activePlayerNotesContent != null }
                localVm.playerController.cancelAutoTickerForTest()
                localVm.dispatch(MainAction.SeekPlayerToMs(10_100L))
                localVm.playerState.first { it.positionMs == 10_100L }
                assertEquals(1, tierQueryCount)

                var playerEmissions = 0
                val playerCollectJob =
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                        localVm.playerController.state.collect { playerEmissions++ }
                    }
                assertEquals(1, playerEmissions)

                // Stalled and sub-second ticks within the same whole second do not emit state
                // updates
                assertTrue(localVm.playerController.advanceSingleTick(tickCount = 1))
                assertEquals(1, playerEmissions)
                localBackend.setSimulatedPositionMs(10_850L)
                assertTrue(localVm.playerController.advanceSingleTick(tickCount = 2))
                assertEquals(1, playerEmissions)

                // Crossing a whole-second boundary emits once and still avoids ConnectivityManager
                // IPC
                localBackend.setSimulatedPositionMs(11_200L)
                assertTrue(localVm.playerController.advanceSingleTick(tickCount = 3))
                assertEquals(2, playerEmissions)
                assertEquals(
                    11_200L,
                    localVm.playerState.first { it.positionMs == 11_200L }.positionMs,
                )
                assertEquals(1, tierQueryCount)

                // Active sleep timer ticks still emit countdown updates even when position is
                // stalled
                localVm.playerController.setSleepTimerMode(SleepTimerMode.Countdown(60))
                assertEquals(3, playerEmissions)
                assertTrue(
                    localVm.playerController.advanceSingleTick(
                        tickCount = 4,
                        nowMonotonicMs = localVm.playerController.currentMonotonicMs() + 1_000L,
                    )
                )
                assertEquals(4, playerEmissions)
                assertEquals(59, localVm.playerController.state.value.sleepTimerRemainingSec)
                playerCollectJob.cancel()

                // SyncNow and PollFeedsOnDeviceNow refresh localNetworkTier in TransientUiState
                currentTier = NetworkTier.WIFI
                assertEquals(NetworkTier.CELLULAR, localVm.settingsState.value.localNetworkTier)
                localVm.dispatch(MainAction.SyncNow)
                localVm.shellState.first { !it.isSyncing }
                val afterSync =
                    localVm.settingsState.first { it.localNetworkTier == NetworkTier.WIFI }
                assertEquals(NetworkTier.WIFI, afterSync.localNetworkTier)
                assertTrue(tierQueryCount > 1)

                currentTier = NetworkTier.OFFLINE
                localVm.dispatch(MainAction.PollFeedsOnDeviceNow)
                localVm.shellState.first { !it.isSyncing }
                val afterPoll =
                    localVm.settingsState.first { it.localNetworkTier == NetworkTier.OFFLINE }
                assertEquals(NetworkTier.OFFLINE, afterPoll.localNetworkTier)
            } finally {
                localVm.playerController.releaseController()
                shellJob.cancel()
                settingsJob.cancel()
                inboxJob.cancel()
                searchJob.cancel()
                readerJob.cancel()
                localVm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    internal fun `reader section outline heading map deduplicates headings`() {
        val html =
            "<p>Lead paragraph</p>" +
                "<h2>Overview</h2>" +
                "<p>Long uneven section with figures</p>" +
                "<h2>Overview</h2>" +
                "<h3>   </h3>" +
                "<h2>Benchmarks</h2>" +
                "<p>Short conclusion</p>"
        val doc = parseHtmlArticleDocument(rawHtml = html, baseUrl = "https://example.com/post")

        assertEquals(listOf("Overview", "Benchmarks"), doc.outlineHeadings)
        assertEquals(listOf(1, 4), doc.orderedHeadingBlockIndices)
    }

    @Test
    internal fun `decoupled playerState ticks emit zero screen slice updates and keep memoized lists identical`() =
        runTest {
            val activeFeed = testFeed("f-pod-stage", "Systems Podcast").copy(feedType = "podcast")
            val archivedFeed = testFeed("f-arch-stage", "Archived Blog").copy(isActive = false)
            val episode =
                testItem("ep-stage-1", "Systems Kernel Episode", "f-pod-stage")
                    .copy(
                        contentType = "audio",
                        audioUrl = "https://example.com/stage-1.mp3",
                        duration = "30:00",
                        isFavorite = true,
                        isCachedOffline = true,
                    )
            val article =
                testItem("art-stage-2", "Systems Storage Notes", "f-pod-stage")
                    .copy(contentType = "article")
            val episode2 =
                testItem("ep-stage-2", "Systems Storage Episode", "f-pod-stage")
                    .copy(
                        contentType = "audio",
                        audioUrl = "https://cdn.example.com/stage-2.mp3",
                        duration = "22:00",
                    )
            database.dao().upsertFeeds(listOf(activeFeed, archivedFeed))
            database.dao().upsertItems(listOf(episode, article, episode2))

            val sliceJobs =
                listOf(
                    collectInBackground(viewModel.shellState),
                    collectInBackground(viewModel.inboxState),
                    collectInBackground(viewModel.feedsState),
                    collectInBackground(viewModel.starredState),
                    collectInBackground(viewModel.offlineState),
                    collectInBackground(viewModel.queueState),
                    collectInBackground(viewModel.searchState),
                    collectInBackground(viewModel.readerState),
                    collectInBackground(viewModel.modalState),
                )
            viewModel.inboxState.first { it.allEntries.size == 3 && it.feeds.size == 2 }
            val seededSeq = viewModel.shellState.value.messageSequence

            viewModel.dispatch(MainAction.AddToQueue("ep-stage-1"))
            viewModel.dispatch(MainAction.AddToQueue("ep-stage-2"))
            viewModel.queueState.first { it.queueEntries.size == 2 }
            viewModel.shellState.first { it.messageSequence >= seededSeq + 2L }
            viewModel.dispatch(MainAction.UpdateSearchQuery("Systems"))
            viewModel.dispatch(MainAction.PlayAudioEntry("ep-stage-1"))
            viewModel.awaitBackgroundUiWorkForTest()

            viewModel.playerState.first { it.currentEntryId == "ep-stage-1" && !it.isBuffering }
            val beforeInbox =
                viewModel.inboxState.first {
                    !it.allEntries.first { e -> e.id == "ep-stage-1" }.readAt.isNullOrBlank()
                }
            val beforeSearch =
                viewModel.searchState.first {
                    it.searchQuery == "Systems" &&
                        it.searchResults.size == 3 &&
                        it.totalLiveEntryCount != null &&
                        !it.searchResults.first { e -> e.id == "ep-stage-1" }.readAt.isNullOrBlank()
                }
            val beforeQueue =
                viewModel.queueState.first {
                    it.queueEntries.size == 2 &&
                        !it.queueEntries.first { e -> e.id == "ep-stage-1" }.readAt.isNullOrBlank()
                }
            viewModel.readerState.first(::isStageReaderSettled)
            viewModel.shellState.first { !it.isInitialLoading && it.isPlayerFullscreenOpen }
            viewModel.playerController.cancelAutoTickerForTest()
            assertEquals(3, beforeInbox.visibleEntries.size)
            assertEquals(3, beforeSearch.searchResults.size)
            assertEquals(
                1,
                viewModel.feedsState.first { it.activeFeeds.size == 1 }.activeFeeds.size,
            )
            assertEquals(1, viewModel.feedsState.value.archivedFeeds.size)
            assertEquals(
                1,
                viewModel.starredState.first { it.starredEntries.size == 1 }.starredEntries.size,
            )
            assertEquals(
                1,
                viewModel.offlineState.first { it.offlineEntries.size == 1 }.offlineEntries.size,
            )

            // Non-list transient UI updates (e.g. context sheet / snackbar) keep derived lists
            // reference-identical via reactive per-slice Flows
            viewModel.dispatch(MainAction.OpenContextSheet("art-stage-2"))
            viewModel.modalState.first { it.activeModal.entryContextId == "art-stage-2" }
            assertSame(beforeInbox.visibleEntries, viewModel.inboxState.value.visibleEntries)
            assertSame(beforeSearch.searchResults, viewModel.searchState.value.searchResults)
            assertSame(beforeQueue.queueEntries, viewModel.queueState.value.queueEntries)
            viewModel.dispatch(MainAction.CloseContextSheet)
            viewModel.modalState.first { it.activeModal.entryContextId == null }

            // 1-second playback ticks and sleep-timer updates emit on playerState ONLY with zero
            // shell/screen slice emissions
            var sliceEmissionCount = 0
            val countJobs =
                listOf(
                        viewModel.shellState,
                        viewModel.inboxState,
                        viewModel.queueState,
                        viewModel.readerState,
                    )
                    .map { slice ->
                        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                            slice.collect { sliceEmissionCount++ }
                        }
                    }
            assertEquals(4, sliceEmissionCount)

            playerBackend.setSimulatedPositionMs(5_200L)
            assertTrue(viewModel.playerController.advanceSingleTick(tickCount = 1))
            val afterTick = viewModel.playerState.first { it.positionMs == 5_200L }
            assertEquals(5_200L, afterTick.positionMs)
            assertEquals(4, sliceEmissionCount)

            viewModel.playerController.setSleepTimerMode(SleepTimerMode.Countdown(15 * 60))
            viewModel.playerState.first { it.sleepTimerRemainingSec == 900 }
            assertEquals(4, sliceEmissionCount)

            playerBackend.setSimulatedPositionMs(8_400L)
            assertTrue(
                viewModel.playerController.advanceSingleTick(
                    tickCount = 2,
                    nowMonotonicMs = viewModel.playerController.currentMonotonicMs() + 1_000L,
                )
            )
            val afterSecondTick = viewModel.playerState.first { it.positionMs == 8_400L }
            assertEquals(899, afterSecondTick.sleepTimerRemainingSec)
            assertEquals(4, sliceEmissionCount)
            countJobs.forEach { it.cancel() }

            // Seeking on a shared controller without DB mutation updates playerState.positionMs
            // with zero screen slice emissions
            val seekBackend = FakeAudioPlayerBackend()
            val seekScope =
                CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            val seekController = PodcastPlayerController(scope = seekScope, backend = seekBackend)
            val seekVm =
                MainViewModel(
                    repository = repository,
                    settingsRepository = settings,
                    sharedPlayerController = seekController,
                )
            val seekSliceJobs =
                listOf(
                    collectInBackground(seekVm.shellState),
                    collectInBackground(seekVm.inboxState),
                    collectInBackground(seekVm.searchState),
                    collectInBackground(seekVm.readerState),
                )
            try {
                awaitDecoupledSeekSlicesSettled(seekVm, seekController)
                val seekBeforeInbox = seekVm.inboxState.value
                val seekBeforeSearch = seekVm.searchState.value
                var seekUiEmissions = 0
                val seekCountJobs =
                    listOf(
                            seekVm.shellState,
                            seekVm.inboxState,
                            seekVm.searchState,
                            seekVm.readerState,
                        )
                        .map { slice ->
                            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                                slice.collect { seekUiEmissions++ }
                            }
                        }
                assertEquals(4, seekUiEmissions)
                seekVm.dispatch(MainAction.SeekPlayerToMs(42_000L))
                val afterSeek = seekVm.playerState.first { it.positionMs == 42_000L }
                assertEquals(42_000L, afterSeek.positionMs)
                assertEquals(4, seekUiEmissions)
                assertSame(seekBeforeInbox.visibleEntries, seekVm.inboxState.value.visibleEntries)
                assertSame(seekBeforeSearch.searchResults, seekVm.searchState.value.searchResults)
                seekCountJobs.forEach { it.cancel() }
            } finally {
                seekController.releaseController()
                seekSliceJobs.forEach { it.cancel() }
                seekVm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
                seekScope.coroutineContext[Job]?.cancelAndJoin()
            }
            viewModel.playerController.stopAndClear()
            sliceJobs.forEach { it.cancel() }
        }

    private suspend fun awaitDecoupledSeekSlicesSettled(
        seekVm: MainViewModel,
        seekController: PodcastPlayerController,
    ) {
        seekVm.dispatch(MainAction.UpdateSearchQuery("Systems"))
        seekVm.awaitBackgroundUiWorkForTest()
        seekVm.shellState.first { !it.isInitialLoading }
        val initialSeekInbox = seekVm.inboxState.first { !it.isInitialLoading }
        seekVm.searchState.first {
            it.searchQuery == "Systems" &&
                it.searchResults.size == 3 &&
                it.totalLiveEntryCount != null
        }
        seekController.playEntry(
            entry = initialSeekInbox.allEntries.first { it.id == "ep-stage-1" },
            sourceUriOrPath = "https://example.com/stage-1.mp3",
            speed = 1.0f,
            skipSilenceEnabled = false,
        )
        seekController.cancelAutoTickerForTest()
        seekVm.playerState.first { it.currentEntryId == "ep-stage-1" && !it.isBuffering }
        seekVm.readerState.first(::isStageReaderSettled)
    }

    private fun isStageReaderSettled(state: ReaderUiState): Boolean =
        state.activePlayerNotesContent != null &&
            state.feeds.size == 1 &&
            state.queueEntries.size == 2 &&
            "ep-stage-1" in state.simulcastBundlesByEntryId

    @Test
    internal fun `observePlayerControllerSync propagates queue and settings changes with shared orchestrator`() =
        runTest {
            val sharedOrchestrator =
                PodcastPlaybackOrchestrator(
                    repository = repository,
                    settingsRepository = settings,
                )
            val podcastFeed = testFeed("f-sync-pod", "Sync Cast").copy(feedType = "podcast")
            val epNow =
                testItem("ep-sync-1", "Now Playing", "f-sync-pod")
                    .copy(
                        feedTitle = "Sync Cast",
                        contentType = "audio",
                        audioUrl = "https://example.com/sync-1.mp3",
                        duration = "20:00",
                    )
            val epNext =
                testItem("ep-sync-2", "Up Next", "f-sync-pod")
                    .copy(
                        feedTitle = "Sync Cast",
                        contentType = "audio",
                        audioUrl = "https://example.com/sync-2.mp3",
                        duration = "25:00",
                    )
            database.dao().upsertFeeds(listOf(podcastFeed))
            database.dao().upsertItems(listOf(epNow, epNext))

            val localBackend = FakeAudioPlayerBackend()
            val localVm =
                MainViewModel(
                    repository = repository,
                    settingsRepository = settings,
                    playerBackend = localBackend,
                    sharedPlaybackOrchestrator = sharedOrchestrator,
                )
            assertSame(sharedOrchestrator, localVm.playbackOrchestrator)
            val inboxJob = collectInBackground(localVm.inboxState)
            try {
                localVm.inboxState.first { it.allEntries.size == 2 }
                localVm.dispatch(MainAction.PlayAudioEntry("ep-sync-1", openFullscreen = false))
                localVm.playerState.first { it.currentEntryId == "ep-sync-1" && !it.isBuffering }
                localVm.playerController.cancelAutoTickerForTest()
                assertFalse(localVm.playerState.value.hasNextQueuedAudio)

                localVm.dispatch(MainAction.AddToQueue("ep-sync-2"))
                localVm.playerState.first { it.hasNextQueuedAudio }
                assertTrue(localVm.playerState.value.hasNextQueuedAudio)

                localVm.dispatch(MainAction.RemoveFromQueue("ep-sync-2"))
                localVm.playerState.first { !it.hasNextQueuedAudio }
                assertFalse(localVm.playerState.value.hasNextQueuedAudio)

                localVm.dispatch(MainAction.SetSkipSilence(false))
                localVm.playerState.first { !it.skipSilenceEnabled }
                assertFalse(localBackend.lastSkipSilence)
            } finally {
                localVm.playerController.releaseController()
                inboxJob.cancel()
                localVm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    internal fun `sharedPlayerController survives MainViewModel clear and attaches to recreated ViewModel`() =
        runTest {
            val appScope = CoroutineScope(SupervisorJob() + testDispatcher)
            val sharedBackend = FakeAudioPlayerBackend()
            val sharedController =
                createManagedPlayerController(
                    scope = appScope,
                    repository = repository,
                    settingsRepository = settings,
                    playerBackend = sharedBackend,
                    observerScope = appScope,
                )
            val store1 = ViewModelStore()
            val store2 = ViewModelStore()
            var vm1: MainViewModel? = null
            var vm2: MainViewModel? = null
            try {
                val podcastFeed =
                    testFeed("f-shared-pod", "Durable Cast").copy(feedType = "podcast")
                val ep1 =
                    testItem("ep-shared-1", "Background Episode 1", "f-shared-pod")
                        .copy(
                            feedTitle = "Durable Cast",
                            contentType = "audio",
                            audioUrl = "https://example.com/shared-1.mp3",
                            duration = "25:00",
                        )
                val ep2 =
                    testItem("ep-shared-2", "Background Episode 2", "f-shared-pod")
                        .copy(
                            feedTitle = "Durable Cast",
                            contentType = "audio",
                            audioUrl = "https://example.com/shared-2.mp3",
                            duration = "30:00",
                        )
                database.dao().upsertFeeds(listOf(podcastFeed))
                database.dao().upsertItems(listOf(ep1, ep2))

                val factory =
                    MainViewModel.factory(
                        repository = repository,
                        settings = settings,
                        sharedPlayerController = sharedController,
                    )
                val firstVm = ViewModelProvider(store1, factory)[MainViewModel::class.java]
                vm1 = firstVm
                val inboxJob1 = collectInBackground(firstVm.inboxState)
                val queueJob1 = collectInBackground(firstVm.queueState)
                firstVm.inboxState.first { it.allEntries.size == 2 }

                firstVm.dispatch(MainAction.AddToQueue("ep-shared-1"))
                firstVm.dispatch(MainAction.AddToQueue("ep-shared-2"))
                firstVm.queueState.first { it.queueEntries.size == 2 }
                firstVm.dispatch(MainAction.PlayAudioEntry("ep-shared-1"))
                firstVm.playerState.first {
                    it.currentEntryId == "ep-shared-1" &&
                        it.isPlaying &&
                        !it.isBuffering &&
                        it.hasNextQueuedAudio
                }
                val firstQueue = firstVm.queueState.value
                assertEquals(
                    "ep-shared-2",
                    findNextQueuedAudioEntry(
                            firstQueue.entryById,
                            firstQueue.audioQueueEntryIds,
                            excludeEntryId = "ep-shared-1",
                        )
                        ?.id,
                )
                sharedController.cancelAutoTickerForTest()

                // Finish Activity 1: cancels vm1.viewModelScope and invokes vm1.onCleared()
                inboxJob1.cancel()
                queueJob1.cancel()
                store1.clear()
                firstVm.viewModelScope.coroutineContext[Job]?.join()

                assertTrue(sharedController.state.value.isPlaying)
                assertTrue(sharedBackend.isPlaying())
                assertEquals("ep-shared-1", sharedController.state.value.currentEntryId)

                // Background playback continues advancing while no ViewModel is alive
                sharedBackend.setSimulatedPositionMs(18_000L)
                assertTrue(sharedController.advanceSingleTick(tickCount = 5))
                assertEquals(18_000L, sharedController.state.value.positionMs)

                // Recreate MainViewModel: immediately observes live playing episode
                val secondVm = ViewModelProvider(store2, factory)[MainViewModel::class.java]
                vm2 = secondVm
                assertEquals("ep-shared-1", secondVm.playerState.value.currentEntryId)
                assertTrue(secondVm.playerState.value.isPlaying)

                val shellJob2 = collectInBackground(secondVm.shellState)
                val readerJob2 = collectInBackground(secondVm.readerState)
                secondVm.shellState.first { !it.isInitialLoading }
                val liveReader =
                    secondVm.readerState.first {
                        it.resolveActivePlayerEntry("ep-shared-1")?.id == "ep-shared-1"
                    }
                assertTrue(secondVm.playerState.value.isPlaying)
                assertEquals(18_000L, secondVm.playerState.value.positionMs)
                assertEquals(
                    "ep-shared-2",
                    findNextQueuedAudioEntry(
                            liveReader.entryById,
                            liveReader.audioQueueEntryIds,
                            excludeEntryId = "ep-shared-1",
                        )
                        ?.id,
                )

                shellJob2.cancel()
                readerJob2.cancel()
            } finally {
                store1.clear()
                store2.clear()
                vm1?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                vm2?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
                sharedController.releaseController()
                appScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    internal fun `RocheImageSourcePipeline coalesces concurrent server media requests and Coil DiskCache enforces byte cap`() =
        runTest {
            settings.update {
                it.copy(
                    serverUrl = "https://100.64.0.12:8080",
                    bearerToken = "tok-thumbs",
                )
            }
            val fetchCount = AtomicInteger(0)
            val enteredTransport = CompletableDeferred<Unit>()
            val releaseTransport = CompletableDeferred<Unit>()
            val readyCount = AtomicInteger(0)
            val allCallersReady = CompletableDeferred<Unit>()
            val coalescingCache =
                DiskCache.Builder()
                    .directory(File(tempDir, "coil_coalesce_cache").toOkioPath())
                    .maxSizeBytes(1024L * 1024L)
                    .build()

            val coalescingTransport = HttpTransport { request ->
                if (request.url.endsWith("/api/v1/media/shared-cover")) {
                    fetchCount.incrementAndGet()
                    enteredTransport.complete(Unit)
                    releaseTransport.await()
                }
                HttpResponse(
                    statusCode = 200,
                    body = "",
                    bodyBytes = byteArrayOf(10, 20, 30, 40),
                )
            }
            val pipeline =
                RocheImageSourcePipeline(
                    mediaStorageLayout = MediaStorageLayout(null),
                    serverApi = tailnetServerApi(coalescingTransport),
                    settings = settings,
                )
            val model = RocheImageModel.ServerMediaImage("shared-cover")
            try {
                val jobs =
                    (1..8).map {
                        async(Dispatchers.Default) {
                            if (readyCount.incrementAndGet() == 8) {
                                allCallersReady.complete(Unit)
                            }
                            allCallersReady.await()
                            pipeline.fetchServerMedia(model, coalescingCache).source.use {
                                it.source().readByteArray().size
                            }
                        }
                    }
                enteredTransport.await()
                releaseTransport.complete(Unit)
                val sizes = jobs.awaitAll()
                assertEquals(1, fetchCount.get())
                assertTrue(sizes.all { it == 4 })
            } finally {
                coalescingCache.shutdown()
            }

            // Coil DiskCache byte cap evicts older entries asynchronously after commit()
            val boundedCache =
                DiskCache.Builder()
                    .directory(File(tempDir, "coil_bounded_cache").toOkioPath())
                    .maxSizeBytes(400L)
                    .build()
            try {
                for (idx in 1..10) {
                    val editor = checkNotNull(boundedCache.openEditor("key-$idx"))
                    boundedCache.fileSystem.write(editor.data) {
                        write(ByteArray(100) { idx.toByte() })
                    }
                    editor.commit()
                }
                withContext(Dispatchers.IO) {
                    val deadlineNs = System.nanoTime() + 2_000_000_000L
                    while (boundedCache.size > 400L && System.nanoTime() < deadlineNs) {
                        Thread.sleep(5)
                    }
                }
                assertTrue(boundedCache.size <= 400L)
                assertNull(boundedCache.openSnapshot("key-1"))
                boundedCache.openSnapshot("key-10").use { assertNotNull(it) }
            } finally {
                boundedCache.shutdown()
            }
        }

    @Test
    internal fun `prewarmed repository initializes MainViewModel with instant non-loading home and inbox`() =
        runTest {
            database.dao().upsertFeeds(SeedData.feeds)
            database.dao().upsertItems(SeedData.items)
            settings.prewarm()
            repository.prewarmColdStart()
            repository.domainStreams.inboxStamped(flowOf(InboxWindowQuery())).first()

            val warmViewModel =
                MainViewModel(
                    repository = repository,
                    settingsRepository = settings,
                    playerBackend = playerBackend,
                )
            try {
                // Before even starting a collector, shellState, homeState, and inboxState initial
                // values already have cached prewarmed entries without a loading spinner.
                assertFalse(warmViewModel.shellState.value.isInitialLoading)
                assertTrue(warmViewModel.shellState.value.inboxUnreadCount > 0)
                assertFalse(warmViewModel.homeState.value.isInitialLoading)
                assertTrue(warmViewModel.homeState.value.allEntries.isNotEmpty())
                assertFalse(warmViewModel.inboxState.value.isInitialLoading)
                assertTrue(warmViewModel.inboxState.value.visibleEntries.isNotEmpty())
            } finally {
                warmViewModel.playerController.releaseController()
                warmViewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    internal fun `ToggleStar updates UI optimistically and SearchOverlay merges deep body matches`() =
        runTest {
            val deepText =
                "Lead text. " + "z".repeat(8_000) + " DeepOverlayKeyword42 inside full text."
            database
                .dao()
                .upsertFeed(
                    FeedRow(
                        id = "f-1",
                        title = "Test Feed",
                        url = "https://example.com/feed.xml",
                        siteUrl = null,
                        feedType = "rss",
                    )
                )
            database
                .dao()
                .upsertItem(
                    testItem(id = "item-fast-star", title = "Optimistic Star Target")
                        .copy(contentText = deepText, contentHtml = "<p>$deepText</p>")
                )
            val inboxJob = collectInBackground(viewModel.inboxState)
            val shellJob = collectInBackground(viewModel.shellState)
            val searchJob = collectInBackground(viewModel.searchState)
            val readerJob = collectInBackground(viewModel.readerState)
            viewModel.inboxState.first { it.visibleEntries.any { e -> e.id == "item-fast-star" } }

            // ToggleStar flips favorite immediately in inboxState
            viewModel.dispatch(MainAction.ToggleStar("item-fast-star"))
            viewModel.inboxState.first {
                it.visibleEntries.firstOrNull { e -> e.id == "item-fast-star" }?.isFavorite == true
            }
            assertEquals(
                "Added to Starred",
                viewModel.shellState.first { it.statusBanner == "Added to Starred" }.statusBanner,
            )

            viewModel.dispatch(MainAction.ToggleStar("item-fast-star"))
            viewModel.inboxState.first {
                it.visibleEntries.firstOrNull { e -> e.id == "item-fast-star" }?.isFavorite == false
            }
            assertEquals(
                "Removed from Starred",
                viewModel.shellState.first { it.undoEvent != null }.undoEvent?.message,
            )

            // OpenSearch -> UpdateSearchQuery finds deep text beyond 2KB list preview ->
            // CloseSearch
            viewModel.dispatch(MainAction.OpenSearch)
            assertTrue(viewModel.searchState.first { it.isSearchOpen }.isSearchOpen)

            viewModel.dispatch(MainAction.UpdateSearchQuery("DeepOverlayKeyword42"))
            val searched =
                viewModel.searchState.first { state ->
                    state.searchResults.any { it.id == "item-fast-star" }
                }
            assertEquals("item-fast-star", searched.searchResults.single().id)

            // Opening Reader from Search keeps isSearchOpen true so CloseReader returns to Search
            viewModel.dispatch(MainAction.OpenReader("item-fast-star"))
            assertEquals(
                "item-fast-star",
                viewModel.readerState
                    .first { it.selectedReaderEntryId == "item-fast-star" }
                    .selectedReaderEntryId,
            )
            viewModel.dispatch(MainAction.CloseReader)
            viewModel.readerState.first { it.selectedReaderEntryId == null }
            val backInSearch = viewModel.searchState.first { it.isSearchOpen }
            assertTrue(backInSearch.isSearchOpen)
            assertEquals("DeepOverlayKeyword42", backInSearch.searchQuery)

            viewModel.dispatch(MainAction.CloseSearch)
            val closedSearch = viewModel.searchState.first { !it.isSearchOpen }
            assertEquals("", closedSearch.searchQuery)

            inboxJob.cancel()
            shellJob.cancel()
            searchJob.cancel()
            readerJob.cancel()
        }

    @Test
    fun `collection generator draws from manual list pool never auto rotates and settles focused rank`() =
        runTest {
            val listId = repository.catalog.createCustomList("Essential Albums")
            listOf(
                    com.grayvines.roche.data.catalog.UpsertCatalogEntryInput(
                        id = "11111111-1111-4111-8111-111111111111",
                        kind = EntryKind.ALBUM,
                        title = "First Canon Album",
                        creators = listOf("Artist One"),
                        releaseYear = 1971,
                        identifiers =
                            listOf(
                                EntryIdentifierDto(
                                    "spotify",
                                    "sp1",
                                )
                            ),
                    ),
                    com.grayvines.roche.data.catalog.UpsertCatalogEntryInput(
                        id = "22222222-2222-4222-8222-222222222222",
                        kind = EntryKind.ALBUM,
                        title = "Second Canon Album",
                        creators = listOf("Artist Two"),
                        releaseYear = 1975,
                        identifiers =
                            listOf(
                                EntryIdentifierDto(
                                    "spotify",
                                    "sp2",
                                )
                            ),
                    ),
                    com.grayvines.roche.data.catalog.UpsertCatalogEntryInput(
                        id = "33333333-3333-4333-8333-333333333333",
                        kind = EntryKind.ALBUM,
                        title = "Third Canon Album",
                        creators = listOf("Artist Three"),
                        releaseYear = 1980,
                        identifiers =
                            listOf(
                                EntryIdentifierDto(
                                    "spotify",
                                    "sp3",
                                )
                            ),
                    ),
                )
                .forEachIndexed { idx, input ->
                    val id = repository.catalog.upsertEntry(input)
                    repository.catalog.addCollectionEntry(
                        listId,
                        id,
                        position = (idx + 1).toDouble(),
                    )
                }
            val homeJob = collectInBackground(viewModel.homeState)
            val modalJob = collectInBackground(viewModel.modalState)
            try {
                assertTrue(viewModel.homeState.value.activeCollectionDraws.isEmpty())

                viewModel.dispatch(MainAction.SetCollectionGeneratorEnabled(listId, true))
                val drawn1 =
                    viewModel.homeState.first {
                        it.catalog.generatorFor(listId)?.currentDraw != null
                    }
                val firstDraw = drawn1.catalog.generatorFor(listId)!!.currentDraw!!
                val firstAlbumId = firstDraw.entryId
                assertEquals(1, firstDraw.drawNumber)
                assertEquals(3, firstDraw.totalCount)

                // Re-enabling NEVER auto-rotates an active unfinished draw
                viewModel.dispatch(MainAction.SetCollectionGeneratorEnabled(listId, true))
                assertEquals(
                    firstAlbumId,
                    viewModel.homeState.value.catalog.generatorFor(listId)?.currentDraw?.entryId,
                )

                // Finishing #1 item logs consumed and draws #2
                viewModel.dispatch(MainAction.ConfirmFinishDraw(listId, "Loved the opener"))
                val afterFirst =
                    viewModel.homeState.first {
                        val current = it.catalog.generatorFor(listId)?.currentDraw
                        current != null && current.entryId != firstAlbumId
                    }
                val genAfterFirst = afterFirst.catalog.generatorFor(listId)!!
                val secondDraw = genAfterFirst.currentDraw!!
                val secondAlbumId = secondDraw.entryId
                assertEquals(1, genAfterFirst.consumedCount)
                assertEquals(2, genAfterFirst.totalCount - genAfterFirst.completedCount)

                // Finishing #2 item opens FocusedRankSession comparing #1 and #2, then settles!
                viewModel.dispatch(MainAction.ConfirmFinishDraw(listId, "Even better"))
                viewModel.rankSessionState.first { it != null && it.cluster.size == 2 }
                viewModel.dispatchRank(
                    RankSessionAction.SubmitCluster(
                        listOf(listOf(secondAlbumId), listOf(firstAlbumId))
                    )
                )
                val settled = viewModel.rankSessionState.first { it?.settlement != null }
                assertEquals(1, settled?.settlement?.rank)
                assertEquals(2, settled?.settlement?.totalCount)

                // Abandoning #3 completes the pool cleanly
                viewModel.dispatchRank(RankSessionAction.Close)
                viewModel.dispatch(MainAction.ConfirmAbandonDraw(listId, "Not for me"))
                val finishedPool =
                    viewModel.homeState.first {
                        it.catalog.generatorFor(listId)?.abandonedCount == 1
                    }
                val finalGen = finishedPool.catalog.generatorFor(listId)!!
                assertNull(finalGen.currentDraw)
                assertEquals(2, finalGen.consumedCount)
            } finally {
                homeJob.cancel()
                modalJob.cancel()
            }
        }

    @Test
    fun `want queue priority scope completion rank handoff custom list add and tie grouping work without races`() =
        runTest {
            val queueJob = collectInBackground(viewModel.queueState)
            val listsJob = collectInBackground(viewModel.listsState)
            try {
                // Seed one consumed movie so completing a Want movie has >= 2 items to rank
                viewModel.dispatch(
                    MainAction.SubmitQuickLog(
                        kind = EntryKind.MOVIE,
                        title = "Arrival",
                        creatorsCsv = "Denis Villeneuve",
                        releaseYear = 2016,
                        status = ConsumptionStatus.CONSUMED,
                        notes = "Great",
                        addToWant = false,
                        rankAfterLog = false,
                    )
                )
                // Add two movies to Want Queue and immediately start ranking on Want Queue
                viewModel.dispatch(
                    MainAction.SubmitQuickLog(
                        kind = EntryKind.MOVIE,
                        title = "Stalker",
                        creatorsCsv = "Andrei Tarkovsky",
                        releaseYear = 1979,
                        status = ConsumptionStatus.CONSUMED,
                        notes = "",
                        addToWant = true,
                        rankAfterLog = false,
                    )
                )
                viewModel.dispatch(
                    MainAction.SubmitQuickLog(
                        kind = EntryKind.MOVIE,
                        title = "Solaris",
                        creatorsCsv = "Andrei Tarkovsky",
                        releaseYear = 1972,
                        status = ConsumptionStatus.CONSUMED,
                        notes = "",
                        addToWant = true,
                        rankAfterLog = false,
                    )
                )
                viewModel.queueState.first { state ->
                    state.catalog.wantQueues.any { it.entryCount == 2 }
                }
                viewModel.dispatch(MainAction.StartRankingSession("want:movie"))
                val wantRankState =
                    viewModel.rankSessionState.first { it != null && it.cluster.size == 2 }
                // Priority ranking MUST be scoped to the Want collection (not global null)
                assertNotNull(wantRankState?.scopeCollectionId)

                // Verify tie-grouping & display rank helpers
                val cands = wantRankState!!.cluster
                val tiedBoard = RankBoardState.fromCandidates(cands, setOf(cands[1].entryId))
                val tiedGroups = tiedBoard.toOrderingGroups()
                assertEquals(1, tiedGroups.size)
                assertEquals(2, tiedGroups[0].size)
                assertEquals(
                    listOf(1, 1),
                    tiedBoard.rows().map { it.displayRank },
                )

                viewModel.dispatchRank(RankSessionAction.Close)

                // CompleteWantEntry(rankImmediately = true) must open global quality rank
                // (scopeCollectionId == null)
                val stalkerId = cands.first().entryId
                viewModel.dispatch(
                    MainAction.CompleteWantEntry(entryId = stalkerId, rankImmediately = true)
                )
                val qualityRankState =
                    viewModel.rankSessionState.first {
                        it != null && it.focusEntryId == stalkerId
                    }
                assertNull(qualityRankState?.scopeCollectionId)
                assertEquals("movies", qualityRankState?.collectionIdOrSlug)
                viewModel.dispatchRank(RankSessionAction.Close)

                // Create custom manual list and log+add directly into it
                viewModel.dispatch(MainAction.CreateCustomCatalogList("Tarkovsky Essentials"))
                val withCustomList =
                    viewModel.listsState.first { state ->
                        state.catalog.lists.any { it.title == "Tarkovsky Essentials" }
                    }
                val customListId =
                    withCustomList.catalog.lists
                        .first { it.title == "Tarkovsky Essentials" }
                        .collectionId
                viewModel.dispatch(
                    MainAction.SubmitQuickLog(
                        kind = EntryKind.MOVIE,
                        title = "Mirror",
                        creatorsCsv = "Andrei Tarkovsky",
                        releaseYear = 1975,
                        status = ConsumptionStatus.CONSUMED,
                        notes = "Poetic",
                        addToWant = false,
                        rankAfterLog = false,
                        targetCollectionId = customListId,
                    )
                )
                val populatedCustom =
                    viewModel.listsState.first { state ->
                        state.catalog.lists
                            .firstOrNull { it.collectionId == customListId }
                            ?.entryCount == 1
                    }
                assertEquals(
                    1,
                    populatedCustom.catalog.lists
                        .first { it.collectionId == customListId }
                        .entryCount,
                )
                assertEquals(
                    "Mirror",
                    repository.catalog
                        .loadCollectionPage(customListId)
                        .entries
                        .single()
                        .entry
                        .title,
                )
            } finally {
                queueJob.cancel()
                listsJob.cancel()
            }
        }

    @Test
    fun `observeActiveEpisodeNotes cancels superseded slow hydration when skipping episodes`() =
        runTest {
            settings.update {
                it.copy(
                    serverUrl = "https://roche.internal:8080",
                    bearerToken = "test-token",
                )
            }
            val slowStarted = CompletableDeferred<Unit>()
            val slowGate = CompletableDeferred<Unit>()
            val slowCancelled = CompletableDeferred<Boolean>()
            val transport = HttpTransport { req ->
                when {
                    req.url.endsWith("/items/ep-slow") -> {
                        slowStarted.complete(Unit)
                        try {
                            slowGate.await()
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"id":"ep-slow","title":"Slow Ep","url":"https://example.com/slow","content_html":"<p>Slow notes</p>","content_text":"Slow notes"}""",
                            )
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            slowCancelled.complete(true)
                            throw ce
                        }
                    }
                    req.url.endsWith("/items/ep-fast") -> {
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"id":"ep-fast","title":"Fast Ep","url":"https://example.com/fast","content_html":"<p>Fast notes</p>","content_text":"Fast notes"}""",
                        )
                    }
                    else -> {
                        HttpResponse(statusCode = 200, body = "{}")
                    }
                }
            }
            val localRepo =
                mockRepository(
                    database = database,
                    settings = settings,
                    transport = transport,
                    cacheDir = File(tempDir, "notes_collect_latest_cache"),
                    backgroundScope = backgroundScope,
                    dispatchers = testDispatchers(testDispatcher),
                    mutationDebounceMs = DEFAULT_MUTATION_DEBOUNCE_MS,
                )
            val localVm =
                MainViewModel(
                    repository = localRepo,
                    settingsRepository = settings,
                    playerBackend = FakeAudioPlayerBackend(),
                )
            val inboxJob = collectInBackground(localVm.inboxState)
            val readerJob = collectInBackground(localVm.readerState)
            try {
                val podcastFeed = testFeed("f-skip-pod", "Skip Cast").copy(feedType = "podcast")
                val slowEp =
                    testItem("ep-slow", "Slow Ep", "f-skip-pod")
                        .copy(
                            contentType = "audio",
                            audioUrl = "https://example.com/slow.mp3",
                            contentHtml = null,
                            contentText = null,
                        )
                val fastEp =
                    testItem("ep-fast", "Fast Ep", "f-skip-pod")
                        .copy(
                            contentType = "audio",
                            audioUrl = "https://example.com/fast.mp3",
                            contentHtml = null,
                            contentText = null,
                        )
                database.dao().upsertFeeds(listOf(podcastFeed))
                database.dao().upsertItems(listOf(slowEp, fastEp))
                localVm.inboxState.first { it.allEntries.size == 2 }

                localVm.dispatch(MainAction.PlayAudioEntry("ep-slow"))
                slowStarted.await()

                // Skip immediately to ep-fast while ep-slow is still blocked on network.
                localVm.dispatch(MainAction.PlayAudioEntry("ep-fast"))
                localVm.playerState.first { it.currentEntryId == "ep-fast" && !it.isBuffering }
                val hydratedFast =
                    localVm.readerState.first {
                        it.activePlayerNotesContent?.itemId == "ep-fast" &&
                            it.activePlayerNotesContent.contentHtml == "<p>Fast notes</p>"
                    }
                assertEquals(
                    "<p>Fast notes</p>",
                    hydratedFast.activePlayerNotesContent?.contentHtml,
                )
                assertTrue(slowCancelled.await())
                assertFalse(slowGate.isCompleted)
            } finally {
                slowGate.complete(Unit)
                localVm.playerController.releaseController()
                inboxJob.cancel()
                readerJob.cancel()
                localVm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    private class FakeAudioPlayerBackend : AudioPlayerBackend {
        @Volatile var failNextLoad: Boolean = false
        @Volatile var lastSkipSilence: Boolean = false
        @Volatile var lastHasNextQueuedAudio: Boolean = false
        @Volatile var lastMetadata: AudioPlaybackMetadata? = null
        @Volatile private var positionMs: Long = 0L
        @Volatile private var durationMs: Long = 1_800_000L
        @Volatile private var playing: Boolean = false
        @Volatile private var speed: Float = 1.0f
        @Volatile private var listener: AudioBackendListener? = null

        fun setSimulatedPositionMs(nextPositionMs: Long) {
            positionMs = nextPositionMs.coerceAtLeast(0L)
        }

        fun emitExternalPlayState(isNowPlaying: Boolean) {
            playing = isNowPlaying
            listener?.onPlayStateChanged(
                isPlaying = isNowPlaying,
                isBuffering = false,
                positionMs = positionMs,
                durationMs = durationMs,
            )
        }

        fun emitExternalSeek(nextPositionMs: Long) {
            positionMs = nextPositionMs.coerceIn(0L, durationMs)
            listener?.onPositionSeeked(positionMs)
        }

        fun emitExternalSpeed(nextSpeed: Float) {
            speed = nextSpeed
            listener?.onSpeedChanged(nextSpeed)
        }

        override fun bindListener(listener: AudioBackendListener?) {
            this.listener = listener
        }

        override fun loadAndPlay(request: AudioLoadRequest) {
            if (failNextLoad || request.source.isBlank()) {
                playing = false
                listener?.onError()
                return
            }
            durationMs = request.fallbackDurationMs.takeIf { it > 0L } ?: 1_800_000L
            positionMs = request.initialPositionMs.coerceIn(0L, durationMs)
            speed = request.speed
            lastSkipSilence = request.skipSilenceEnabled
            lastHasNextQueuedAudio = request.hasNextQueuedAudio
            lastMetadata = request.metadata
            playing = request.playWhenReady
            listener?.onPrepared(durationMs)
        }

        override fun play() {
            playing = true
        }

        override fun pause() {
            playing = false
        }

        override fun seekTo(positionMs: Long) {
            this.positionMs = positionMs.coerceIn(0L, durationMs)
        }

        override fun setSpeed(speed: Float) {
            this.speed = speed
        }

        override fun setSkipSilence(enabled: Boolean) {
            lastSkipSilence = enabled
        }

        override fun updateHasNextQueuedAudio(hasNext: Boolean) {
            lastHasNextQueuedAudio = hasNext
        }

        override fun currentPositionMs(): Long = positionMs

        fun isPlaying(): Boolean = playing

        override fun release() {
            playing = false
        }
    }

    @Test
    fun `SaveUrlOrFeed keeps add sheet busy during feed discovery navigates on success and separates Want to Read from Feed Inbox`() =
        runTest {
            val networkGate = CompletableDeferred<Unit>()
            val slowTransport = HttpTransport { request ->
                networkGate.await()
                when (request.url) {
                    "https://blog.example.com" ->
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """<html><head><title>Systems Blog</title>""" +
                                    """<link rel="alternate" type="application/rss+xml" href="/feed.xml">""" +
                                    """</head><body>Welcome</body></html>""",
                        )
                    "https://blog.example.com/feed.xml" ->
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """<?xml version="1.0" encoding="UTF-8"?>""" +
                                    """<rss version="2.0"><channel><title>Systems Blog</title>""" +
                                    """<link>https://blog.example.com</link>""" +
                                    """<item><title>Feed Post 1</title><link>https://blog.example.com/p1</link></item>""" +
                                    """</channel></rss>""",
                        )
                    else -> HttpResponse(statusCode = 404, body = "")
                }
            }
            val slowRepo =
                mockRepository(
                    database = database,
                    settings = settings,
                    transport = slowTransport,
                    dispatchers = testDispatchers(testDispatcher),
                )
            val slowVm =
                MainViewModel(
                    repository = slowRepo,
                    settingsRepository = settings,
                    playerBackend = playerBackend,
                )
            try {
                val shellJob = collectInBackground(slowVm.shellState)
                val modalJob = collectInBackground(slowVm.modalState)
                val inboxJob = collectInBackground(slowVm.inboxState)
                val queueJob = collectInBackground(slowVm.queueState)
                assertEquals(AppTab.HOME, slowVm.shellState.value.activeTab)

                slowVm.dispatch(
                    MainAction.OpenAddSheet(
                        prefilledUrl = "https://papers.example.com/consensus.pdf"
                    )
                )
                assertNotNull(
                    slowVm.modalState
                        .first { it.activeModal.addUrlOrFeed != null }
                        .activeModal
                        .addUrlOrFeed
                )

                slowVm.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url = "https://papers.example.com/consensus.pdf",
                        titleOverride = "Consensus Paper",
                        tagCsv = "distributed",
                        mode = AddSheetMode.WANT_TO_READ,
                    )
                )

                // Add sheet closes and item is persisted locally BEFORE networkGate completes!
                val closedModal = slowVm.modalState.first { it.activeModal.addUrlOrFeed == null }
                val immediateQueue =
                    slowVm.queueState.first {
                        it.catalog.wantQueues.any { q ->
                            q.slug == "want:read" && q.entryCount == 1
                        }
                    }
                val immediateInbox = slowVm.inboxState.first { !it.isInitialLoading }
                assertNull(closedModal.activeModal.addUrlOrFeed)
                val savedPdfRow =
                    database.dao().getAllEntries().first {
                        it.url == "https://papers.example.com/consensus.pdf"
                    }
                val savedPdf = requireNotNull(slowRepo.inbox.loadInboxEntry(savedPdfRow.id))
                assertFalse(savedPdf.inFeedInbox)
                assertTrue(immediateInbox.visibleEntries.none { it.id == savedPdf.id })
                assertTrue(
                    immediateQueue.catalog.wantQueues.any {
                        it.slug == "want:read" && it.entryCount == 1
                    }
                )

                // Subscribe Feed mode keeps sheet open in inline busy state while RSS
                // autodiscovery is gated, then closes and navigates directly to the feed!
                slowVm.dispatch(MainAction.OpenAddSheet(prefilledUrl = "https://blog.example.com"))
                assertNotNull(
                    slowVm.modalState
                        .first { it.activeModal.addUrlOrFeed != null }
                        .activeModal
                        .addUrlOrFeed
                )
                slowVm.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url = "https://blog.example.com",
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.SUBSCRIBE_FEED,
                    )
                )
                val whileDiscovering =
                    slowVm.modalState.first { it.activeModal.addUrlOrFeed?.isSubmitting == true }
                assertTrue(whileDiscovering.activeModal.addUrlOrFeed?.isSubmitting == true)

                networkGate.complete(Unit)
                val closedAfterSubscribe =
                    slowVm.modalState.first { it.activeModal.addUrlOrFeed == null }
                assertNull(closedAfterSubscribe.activeModal.addUrlOrFeed)
                val subscribedFeedId =
                    database
                        .dao()
                        .getAllFeeds()
                        .single { it.url == "https://blog.example.com/feed.xml" }
                        .id
                assertEquals(subscribedFeedId, slowVm.navBackStack.value.selectedFeedId)
                val subscribedState =
                    slowVm.inboxState.first { state ->
                        state.visibleEntries.any { it.url == "https://blog.example.com/p1" }
                    }
                assertTrue(subscribedState.visibleEntries.all { it.inFeedInbox })
                assertTrue(subscribedState.visibleEntries.none { it.id == savedPdf.id })
                shellJob.cancel()
                modalJob.cancel()
                inboxJob.cancel()
                queueJob.cancel()
            } finally {
                slowVm.playerController.releaseController()
                slowVm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `PairWithServer and SyncNow surface RFC 9457 rate-limit invalid-code and token-invalid banners`() =
        runTest {
            var pairAttempt = 0
            val problemTransport = HttpTransport { request ->
                when (request.url) {
                    "https://100.64.0.12:8080/auth/pair" -> {
                        pairAttempt++
                        if (pairAttempt == 1) {
                            HttpResponse(
                                statusCode = 429,
                                body =
                                    """{"type":"urn:roche:problem:pairing-rate-limited","title":"Too Many Requests","status":429,"detail":"Rate limited"}""",
                                headers = mapOf("Retry-After" to "42"),
                            )
                        } else {
                            HttpResponse(
                                statusCode = 401,
                                body =
                                    """{"type":"urn:roche:problem:pairing-code-invalid","title":"Unauthorized","status":401,"detail":"Code expired"}""",
                            )
                        }
                    }
                    "https://100.64.0.12:8080/api/v1/sync/peer" -> {
                        HttpResponse(
                            statusCode = 401,
                            body =
                                """{"type":"urn:roche:problem:token-invalid","title":"Unauthorized","status":401,"detail":"Token revoked"}""",
                        )
                    }
                    else -> {
                        HttpResponse(statusCode = 404, body = "{}")
                    }
                }
            }
            val problemRepo =
                mockRepository(
                    database = database,
                    settings = settings,
                    transport = problemTransport,
                    dispatchers = testDispatchers(testDispatcher),
                )
            val problemVm =
                MainViewModel(
                    repository = problemRepo,
                    settingsRepository = settings,
                    playerBackend = playerBackend,
                )
            try {
                val shellJob = collectInBackground(problemVm.shellState)
                problemVm.shellState.first { !it.isInitialLoading }

                problemVm.dispatch(
                    MainAction.PairWithServer(
                        serverUrl = "https://100.64.0.12:8080",
                        pairingCode = "123456",
                    )
                )
                val rateLimitedBanner =
                    problemVm.shellState
                        .first { it.statusBanner?.contains("Try again in 42s") == true }
                        .statusBanner
                assertTrue(rateLimitedBanner?.startsWith("Pairing failed") == true)

                problemVm.dispatch(MainAction.DismissMessages)
                problemVm.shellState.first { it.statusBanner == null }

                problemVm.dispatch(
                    MainAction.PairWithServer(
                        serverUrl = "https://100.64.0.12:8080",
                        pairingCode = "654321",
                    )
                )
                val invalidCodeBanner =
                    problemVm.shellState
                        .first {
                            it.statusBanner?.contains("invalid or expired", ignoreCase = true) ==
                                true
                        }
                        .statusBanner
                assertTrue(invalidCodeBanner?.startsWith("Pairing failed") == true)

                problemVm.dispatch(MainAction.DismissMessages)
                problemVm.shellState.first { it.statusBanner == null }
                settings.update {
                    it.copy(serverUrl = "https://100.64.0.12:8080", bearerToken = "revoked-tok")
                }
                problemVm.dispatch(MainAction.SyncNow)
                val tokenRevokedBanner =
                    problemVm.shellState
                        .first {
                            !it.isSyncing &&
                                it.statusBanner?.contains("re-pair", ignoreCase = true) == true
                        }
                        .statusBanner
                assertTrue(tokenRevokedBanner?.contains("Settings") == true)

                shellJob.cancel()
            } finally {
                problemVm.playerController.releaseController()
                problemVm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    private fun testFeed(id: String, title: String) =
        FeedRow(id, title, "https://example.com/$id.xml", "https://example.com", "rss")

    private fun testItem(
        id: String,
        title: String,
        feedId: String = "f-1",
        status: String = "unread",
    ) =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Test Feed",
            title = title,
            url = "https://example.com/$id",
            author = "Author",
            summary = "Summary",
            contentText = null,
            contentHtml = "<p>Body</p>",
            contentType = "article",
            status = status,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = "2026-06-01T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
        )
}
