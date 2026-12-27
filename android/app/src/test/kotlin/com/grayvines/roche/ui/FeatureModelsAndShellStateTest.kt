package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.data.SyncStatusState
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.catalog.CollectionDrawSnapshot
import com.grayvines.roche.data.catalog.MusicTrackLaunchRequest
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.catalog.CollectionDrawLauncherFeatureModel
import com.grayvines.roche.ui.catalog.MusicLaunchEffect
import com.grayvines.roche.ui.catalog.musicResolveKey
import com.grayvines.roche.ui.inbox.buildInboxScopeBuckets
import com.grayvines.roche.ui.inbox.resolveInboxRowLayout
import com.grayvines.roche.ui.settings.SettingsUiState
import com.grayvines.roche.ui.settings.resolveSyncHealthPresentation
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.SettingsNavKey
import com.grayvines.roche.ui.shell.StarredUiState
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.UndoActionKind
import com.grayvines.roche.ui.shell.catalogDetailEntryId
import com.grayvines.roche.ui.shell.catalogDetailStack
import com.grayvines.roche.ui.shell.entriesForScope
import com.grayvines.roche.ui.shell.isUnpinnedDestination
import com.grayvines.roche.ui.shell.reduceUiAction
import com.grayvines.roche.ui.theme.DarkRocheColors
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class FeatureModelsAndShellStateTest {
    @TempDir lateinit var tempDir: File

    private lateinit var testDispatcher: TestDispatcher
    private var envOrNull: TestRocheEnv? = null
    private var viewModelOrNull: MainViewModel? = null

    private val env: TestRocheEnv
        get() =
            envOrNull
                ?: TestRocheEnv(
                        tempDir,
                        "feature_models_test.preferences_pb",
                        dispatchers = testDispatchers(testDispatcher),
                    )
                    .also { envOrNull = it }

    private val viewModel: MainViewModel
        get() =
            viewModelOrNull
                ?: MainViewModel(repository = env.repository, settingsRepository = env.settings)
                    .also { viewModelOrNull = it }

    @BeforeEach
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
    }

    @AfterEach
    fun tearDown() {
        viewModelOrNull?.let { vm ->
            vm.playerController.releaseController()
            runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        }
        viewModelOrNull = null
        envOrNull?.close()
        envOrNull = null
        Dispatchers.resetMain()
    }

    @Test
    fun `buildInboxScopeBuckets buckets tags case-insensitively and prioritizes tag over feed`() {
        val e1 = sampleEntry(id = "e1", feedId = "f1", tags = listOf("Systems", "systems"))
        val e2 = sampleEntry(id = "e2", feedId = "f2", tags = listOf("Rust"))
        val e3 =
            sampleEntry(id = "e3", feedId = "f1", inFeedInbox = false, tags = listOf("Systems"))

        val buckets = buildInboxScopeBuckets(listOf(e1, e2, e3), InboxFilter.ALL)
        assertEquals(listOf("e1", "e2"), buckets.unscopedEntries.map { it.id })
        assertEquals(listOf("e1", "e3"), buckets.entriesByFeedId["f1"]?.map { it.id })
        assertEquals(listOf("e1", "e3"), buckets.entriesByTag["systems"]?.map { it.id })
        val scopedState =
            InboxUiState(
                allEntries = listOf(e1, e2, e3),
                unscopedInboxEntries = buckets.unscopedEntries,
                entriesByFeedId = buckets.entriesByFeedId,
                entriesByTag = buckets.entriesByTag,
                hasPrecomputedBuckets = true,
            )
        assertEquals(
            listOf("e1", "e3"),
            scopedState.entriesForScope(feedId = "f2", tag = "SYSTEMS").map { it.id },
        )
        assertEquals(
            listOf("e2"),
            scopedState.entriesForScope(feedId = "f2", tag = null).map { it.id },
        )
    }

    @Test
    fun `resolveInboxRowLayout adapts star and archive chrome by width and swipe setting`() {
        val compactSwipeOn =
            resolveInboxRowLayout(isCompactWidth = true, swipeToArchiveEnabled = true)
        assertFalse(compactSwipeOn.showLeadingStarButton)
        assertTrue(compactSwipeOn.showCompactStarDot)
        assertFalse(compactSwipeOn.showTrailingArchiveButton)

        val compactSwipeOff =
            resolveInboxRowLayout(isCompactWidth = true, swipeToArchiveEnabled = false)
        assertFalse(compactSwipeOff.showLeadingStarButton)
        assertTrue(compactSwipeOff.showCompactStarDot)
        assertTrue(compactSwipeOff.showTrailingArchiveButton)

        val wideSwipeOn =
            resolveInboxRowLayout(isCompactWidth = false, swipeToArchiveEnabled = true)
        assertTrue(wideSwipeOn.showLeadingStarButton)
        assertFalse(wideSwipeOn.showCompactStarDot)
        assertTrue(wideSwipeOn.showTrailingArchiveButton)
    }

    @Test
    fun `resolveSyncHealthPresentation reports auth error offline sync error and relative sync time`() {
        val now = Instant.parse("2026-11-22T12:30:00Z")
        val cfg = Settings(serverUrl = "https://roche.example.ts.net", bearerToken = "tok-1")

        val unconfigured =
            resolveSyncHealthPresentation(SettingsUiState(), false, DarkRocheColors, now)
        assertEquals("Server Not Yet Paired", unconfigured.statusTitle)

        val authErr =
            SettingsUiState(
                settings = cfg,
                hasBearerToken = true,
                syncStatus = SyncStatusState(lastError = "401 Unauthorized", isAuthError = true),
            )
        val authRes = resolveSyncHealthPresentation(authErr, true, DarkRocheColors, now)
        assertEquals("Auth expired — Re-pair", authRes.statusTitle)
        assertEquals(DarkRocheColors.accentIndianRed, authRes.dotColor)

        val offlineState =
            SettingsUiState(
                settings = cfg,
                hasBearerToken = true,
                localNetworkTier = NetworkTier.OFFLINE,
            )
        assertEquals(
            "Offline · Server Paired",
            resolveSyncHealthPresentation(offlineState, true, DarkRocheColors, now).statusTitle,
        )

        val issueState =
            SettingsUiState(
                settings = cfg,
                hasBearerToken = true,
                syncStatus = SyncStatusState(lastError = "Connection timed out"),
            )
        val issueRes = resolveSyncHealthPresentation(issueState, true, DarkRocheColors, now)
        assertEquals("Sync issue", issueRes.statusTitle)
        assertEquals(DarkRocheColors.accentEcru, issueRes.dotColor)

        val syncedState =
            SettingsUiState(
                settings = cfg,
                hasBearerToken = true,
                syncStatus = SyncStatusState(lastSyncedAtIso = "2026-11-22T12:18:00Z"),
            )
        val syncedRes = resolveSyncHealthPresentation(syncedState, true, DarkRocheColors, now)
        assertEquals("Synced 12m ago", syncedRes.statusTitle)
        assertEquals(DarkRocheColors.accentVerdigris, syncedRes.dotColor)
    }

    @Test
    fun `UndoActionEvent restores removed queue item at original index`() = runTest {
        seedAudioFeedItems("f-q", listOf("q-1", "q-2", "q-3"))
        env.repository.audioQueue.enqueue("q-1")
        env.repository.audioQueue.enqueue("q-2")
        env.repository.audioQueue.enqueue("q-3")
        val queueJob = collectInBackground(viewModel.queueState)
        val shellJob = collectInBackground(viewModel.shellState)
        viewModel.queueState.first { it.queueEntries.size == 3 }

        viewModel.dispatch(MainAction.RemoveFromQueue("q-2"))
        viewModel.queueState.first { it.queueEntries.map(InboxEntry::id) == listOf("q-1", "q-3") }
        val afterRemove =
            viewModel.shellState.first { it.undoEvent?.kind is UndoActionKind.RestoreQueueItem }
        assertEquals("q-2", afterRemove.undoEvent?.itemId)

        viewModel.dispatch(MainAction.UndoLastArchive)
        viewModel.queueState.first {
            it.queueEntries.map(InboxEntry::id) == listOf("q-1", "q-2", "q-3")
        }
        assertNull(viewModel.shellState.first { it.undoEvent == null }.undoEvent)
        queueJob.cancel()
        shellJob.cancel()
    }

    @Test
    fun `UndoActionEvent restores removed catalog star membership`() = runTest {
        val albumId =
            env.repository.catalog.upsertEntry(
                UpsertCatalogEntryInput(
                    kind = EntryKind.ALBUM,
                    title = "In Rainbows",
                    creators = listOf("Radiohead"),
                    releaseYear = 2007,
                )
            )
        env.repository.catalog.addCollectionEntry(STARRED_COLLECTION_ID, albumId)
        val starredJob = collectInBackground(viewModel.starredState)
        val shellJob = collectInBackground(viewModel.shellState)
        viewModel.starredState.first { albumId in it.catalog.starredEntryIds }

        viewModel.dispatch(MainAction.RemoveWantEntry(STARRED_COLLECTION_ID, albumId))
        viewModel.starredState.first { albumId !in it.catalog.starredEntryIds }
        val afterRemove =
            viewModel.shellState.first {
                it.undoEvent?.kind is UndoActionKind.RestoreCollectionEntry
            }
        assertTrue(afterRemove.undoEvent?.message?.contains("Starred") == true)

        val isRestored: (StarredUiState) -> Boolean = { st ->
            albumId in st.catalog.starredEntryIds
        }
        val postUndoStates = CopyOnWriteArrayList<Pair<StarredUiState, Boolean>>()
        val restoredDeferred = CompletableDeferred<StarredUiState>()
        val undoTraceJob =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.starredState.collect { st ->
                    postUndoStates.add(st to (viewModel.currentTransientState().undoEvent == null))
                    if (isRestored(st)) {
                        restoredDeferred.complete(st)
                    }
                }
            }
        viewModel.dispatch(MainAction.UndoLastArchive)
        restoredDeferred.await()
        undoTraceJob.cancel()
        assertNull(viewModel.shellState.first { it.undoEvent == null }.undoEvent)
        assertTrue(postUndoStates.any { (st, _) -> isRestored(st) })
        assertTrue(postUndoStates.all { (st, undoCleared) -> !isRestored(st) || undoCleared })
        starredJob.cancel()
        shellJob.cancel()
    }

    @Test
    fun `LaunchCollectionDraw and PlayMusicTrack route unified MusicLaunchEffect flow`() = runTest {
        seedFeedItems("f-d", listOf("art-draw-1"))
        val effects = mutableListOf<MusicLaunchEffect>()
        val homeJob = collectInBackground(viewModel.homeState)
        val readerJob = collectInBackground(viewModel.readerState)
        val effectJob =
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.musicLaunchEffects.collect { effects.add(it) }
            }
        viewModel.homeState.first { "art-draw-1" in it.readableEntryIds }

        val albumDraw =
            CollectionDrawSnapshot(
                collectionId = "col-albums",
                entryId = "alb-1",
                kind = EntryKind.ALBUM,
                title = "Kind of Blue",
                creator = "Miles Davis",
                youtubeMusicId = "MPREb_123456",
            )
        viewModel.dispatch(MainAction.LaunchCollectionDraw(albumDraw))
        assertEquals(listOf(MusicLaunchEffect.ProbeOrLaunchMusicAlbum(albumDraw)), effects)

        val trackReq =
            MusicTrackLaunchRequest(
                trackTitle = "So What",
                albumTitle = "Kind of Blue",
                artist = "Miles Davis",
                spotifyUri = "spotify:track:123",
            )
        viewModel.dispatch(MainAction.PlayMusicTrack(trackReq))
        assertEquals(MusicLaunchEffect.LaunchMusicTrack(trackReq), effects.last())

        val externalBookDraw =
            CollectionDrawSnapshot(
                collectionId = "col-books",
                entryId = "book-1",
                kind = EntryKind.BOOK,
                title = "Designing Data-Intensive Applications",
                url = "https://dataintensive.net",
            )
        viewModel.dispatch(MainAction.LaunchCollectionDraw(externalBookDraw))
        assertEquals(
            MusicLaunchEffect.OpenExternalUrl("https://dataintensive.net"),
            effects.last(),
        )

        val readableArticleDraw =
            CollectionDrawSnapshot(
                collectionId = "col-articles",
                entryId = "art-draw-1",
                kind = EntryKind.ARTICLE,
                title = "Readable Essay",
            )
        viewModel.dispatch(MainAction.LaunchCollectionDraw(readableArticleDraw))
        val readerOpened = viewModel.readerState.first { it.selectedReaderEntryId == "art-draw-1" }
        assertEquals("art-draw-1", readerOpened.selectedReaderEntryId)

        effectJob.cancel()
        homeJob.cancel()
        readerJob.cancel()
    }

    @Test
    fun `EnrichAndLaunchMusicDraw uses fallback resolve key and clears resolving spinner`() =
        runTest {
            val effects = mutableListOf<MusicLaunchEffect>()
            val homeJob = collectInBackground(viewModel.homeState)
            val effectJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    viewModel.musicLaunchEffects.collect { effects.add(it) }
                }
            val blankIdDraw =
                CollectionDrawSnapshot(
                    collectionId = "col-albums",
                    entryId = "",
                    kind = EntryKind.ALBUM,
                    title = "A Love Supreme",
                    creator = "John Coltrane",
                )
            assertEquals("John Coltrane|A Love Supreme", blankIdDraw.musicResolveKey())
            viewModel.dispatch(MainAction.EnrichAndLaunchMusicDraw(blankIdDraw))
            assertEquals(
                listOf(MusicLaunchEffect.LaunchEnrichedMusicAlbum(blankIdDraw)),
                effects,
            )
            assertNull(
                viewModel.homeState.first { it.resolvingMusicEntryId == null }.resolvingMusicEntryId
            )
            effectJob.cancel()
            homeJob.cancel()
        }

    @Test
    fun `CollectionDrawLauncherFeatureModel cancels pending music resolve when another draw launches`() =
        runTest {
            val feature =
                CollectionDrawLauncherFeatureModel(
                    scope = this,
                    resolveStreaming = env.repository::resolveCollectionDrawStreaming,
                )
            val effects = mutableListOf<MusicLaunchEffect>()
            val collectJob =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    feature.musicLaunchEffects.collect { effects.add(it) }
                }
            val drawA =
                CollectionDrawSnapshot(
                    collectionId = "col-albums",
                    entryId = "alb-a",
                    kind = EntryKind.ALBUM,
                    title = "Album A",
                    creator = "Artist A",
                )
            val drawB =
                CollectionDrawSnapshot(
                    collectionId = "col-books",
                    entryId = "book-b",
                    kind = EntryKind.BOOK,
                    title = "Book B",
                    url = "https://example.com/book-b",
                )

            feature.enrichAndLaunchMusicDraw(drawA)
            assertEquals("alb-a", feature.resolvingMusicEntryId.value)

            feature.launchCollectionDraw(drawA, emptySet(), {}, {})
            assertTrue(effects.isEmpty())

            feature.launchCollectionDraw(drawB, emptySet(), {}, {})
            testScheduler.advanceUntilIdle()
            assertNull(feature.resolvingMusicEntryId.value)
            assertEquals(
                listOf(MusicLaunchEffect.OpenExternalUrl("https://example.com/book-b")),
                effects,
            )
            collectJob.cancel()
        }

    @Test
    fun `ResetSettingsToHub and catalog detail stack transitions update state cleanly`() = runTest {
        val shellJob = collectInBackground(viewModel.shellState)
        viewModel.shellState.first { !it.isInitialLoading }
        viewModel.dispatch(MainAction.SelectTab(AppTab.SETTINGS))
        viewModel.dispatch(MainAction.OpenSettingsSubpage(SettingsNavKey.Server))
        assertEquals(
            listOf(
                RocheNavKey.Tab(AppTab.HOME),
                RocheNavKey.Tab(AppTab.SETTINGS),
                RocheNavKey.SettingsPage(SettingsNavKey.Server),
            ),
            viewModel.navBackStack.value,
        )
        viewModel.dispatch(MainAction.ResetSettingsToHub)
        assertEquals(
            listOf(RocheNavKey.Tab(AppTab.HOME), RocheNavKey.Tab(AppTab.SETTINGS)),
            viewModel.navBackStack.value,
        )
        assertNull(
            viewModel.shellState.first { it.activeSettingsSubpage == null }.activeSettingsSubpage
        )

        val stacked =
            reduceUiAction(
                reduceUiAction(TransientUiState(), MainAction.OpenCatalogDetailSheet("alb-1")),
                MainAction.OpenCatalogDetailSheet("artist-1"),
            )
        assertEquals(listOf("alb-1", "artist-1"), stacked.activeModal.catalogDetailStack)
        assertEquals("artist-1", stacked.activeModal.catalogDetailEntryId)
        val popped = reduceUiAction(stacked, MainAction.PopCatalogDetailSheet)
        assertEquals(listOf("alb-1"), popped.activeModal.catalogDetailStack)
        val closed = reduceUiAction(popped, MainAction.CloseCatalogDetailSheet)
        assertTrue(closed.activeModal.catalogDetailStack.isEmpty())
        assertNull(closed.activeModal.catalogDetailEntryId)
        shellJob.cancel()
    }

    @Test
    fun `isUnpinnedDestination identifies tabs not in bottom nav while excluding Home`() {
        val settings =
            Settings(
                bottomNavTabs =
                    listOf(
                        AppTab.HOME,
                        AppTab.INBOX,
                        AppTab.LISTS,
                        AppTab.DIARY,
                        AppTab.SETTINGS,
                    )
            )
        assertFalse(settings.isUnpinnedDestination(AppTab.HOME))
        assertFalse(settings.isUnpinnedDestination(AppTab.INBOX))
        assertFalse(settings.isUnpinnedDestination(AppTab.SETTINGS))
        assertTrue(settings.isUnpinnedDestination(AppTab.OFFLINE))
        assertTrue(settings.isUnpinnedDestination(AppTab.QUEUE))
        assertTrue(settings.isUnpinnedDestination(AppTab.FEEDS))
    }

    @Test
    fun `entriesForScope respects hasPrecomputedBuckets and falls back to allEntries when unset`() {
        val e1 = sampleEntry(id = "e1", feedId = "f1", tags = listOf("Rust"))
        val rawState = InboxUiState(allEntries = listOf(e1))
        assertEquals(
            listOf("e1"),
            rawState.entriesForScope(feedId = "f1", tag = null).map { it.id },
        )
        assertEquals(
            listOf("e1"),
            rawState.entriesForScope(feedId = null, tag = "rust").map { it.id },
        )

        val emptyPrecomputed =
            InboxUiState(
                allEntries = listOf(e1),
                unscopedInboxEntries = emptyList(),
                entriesByFeedId = emptyMap(),
                entriesByTag = emptyMap(),
                hasPrecomputedBuckets = true,
            )
        assertTrue(emptyPrecomputed.entriesForScope(feedId = null, tag = null).isEmpty())
        assertTrue(emptyPrecomputed.entriesForScope(feedId = "f1", tag = null).isEmpty())
        assertTrue(emptyPrecomputed.entriesForScope(feedId = null, tag = "rust").isEmpty())
    }

    @Test
    fun `ManualRefresh finishes cleanly without leaving spinner stuck when unconfigured`() =
        runTest {
            val shellJob = collectInBackground(viewModel.shellState)
            val inboxJob = collectInBackground(viewModel.inboxState)
            viewModel.shellState.first { !it.isInitialLoading }
            viewModel.dispatch(MainAction.ManualRefresh)
            val settled = viewModel.inboxState.first { !it.isManualRefreshing && !it.isSyncing }
            assertFalse(settled.isManualRefreshing)
            shellJob.cancel()
            inboxJob.cancel()
        }

    private suspend fun seedFeedItems(feedId: String, itemIds: List<String>) {
        val dao = env.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = feedId,
                title = "Feed $feedId",
                url = "https://example.com/$feedId.xml",
                siteUrl = "https://example.com",
            )
        )
        itemIds.forEach { id ->
            dao.upsertItem(
                InboxItemRow(
                    id = id,
                    feedId = feedId,
                    feedTitle = "Feed $feedId",
                    title = "Entry $id",
                    url = "https://example.com/$id",
                    author = null,
                    summary = null,
                    contentText = null,
                    contentHtml = "<p>Body</p>",
                    contentType = "article",
                    status = "unread",
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-01-01T00:00:00Z",
                    createdAt = "2026-01-01T00:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = null,
                )
            )
        }
    }

    private suspend fun seedAudioFeedItems(feedId: String, ids: List<String>) {
        val dao = env.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = feedId,
                title = "Podcast $feedId",
                url = "https://example.com/$feedId.xml",
                siteUrl = "https://example.com",
                feedType = "podcast",
            )
        )
        ids.forEach { id ->
            dao.upsertItem(
                InboxItemRow(
                    id = id,
                    feedId = feedId,
                    feedTitle = "Podcast $feedId",
                    title = "Episode $id",
                    url = "https://example.com/$id",
                    author = null,
                    summary = null,
                    contentText = null,
                    contentHtml = "<p>Notes</p>",
                    contentType = "audio",
                    status = "unread",
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-01-01T00:00:00Z",
                    createdAt = "2026-01-01T00:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = "30:00",
                    audioUrl = "https://example.com/$id.mp3",
                )
            )
        }
    }

    private fun sampleEntry(
        id: String,
        feedId: String,
        inFeedInbox: Boolean = true,
        tags: List<String> = emptyList(),
    ): InboxEntry =
        InboxEntry(
            id = id,
            feedId = feedId,
            feedTitle = "Sample Feed",
            title = "Entry $id",
            url = "https://example.com/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.ARTICLE,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-11-20T10:00:00Z",
            createdAt = "2026-11-20T10:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            tags = tags,
            inFeedInbox = inFeedInbox,
        )
}
