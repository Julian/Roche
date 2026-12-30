package com.grayvines.roche.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.grayvines.roche.data.DomainStreams
import com.grayvines.roche.data.FeedStatsCache
import com.grayvines.roche.data.FeedStatsStamp
import com.grayvines.roche.data.InboxBatchDismissScopeKey
import com.grayvines.roche.data.InboxFeedStatsEmission
import com.grayvines.roche.data.InboxInputStamp
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.loadFeedContextModalDataFromDao
import com.grayvines.roche.data.loadFeedsAndRecordStats
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedStatsRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.resolveSingleFeedStatsEmission
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.data.toFeedStatsStamp
import com.grayvines.roche.data.toInboxInputStamp
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.inbox.ScopedFeedEmptyPrimaryActionKind
import com.grayvines.roche.ui.inbox.dispatchScopedFeedEmptyPrimaryAction
import com.grayvines.roche.ui.inbox.isInboxScopeRefreshing
import com.grayvines.roche.ui.inbox.resolveFeedStatsForInboxWindow
import com.grayvines.roche.ui.inbox.resolveInboxHeaderBadgeText
import com.grayvines.roche.ui.inbox.resolveInboxRefreshAction
import com.grayvines.roche.ui.inbox.resolveScopedFeedEmptyState
import com.grayvines.roche.ui.inbox.shouldShowScopedFeedStatusBanners
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class ScopedFeedAndRefreshBehaviorTest {
    @TempDir lateinit var tempDir: File

    private val cleanupActions = mutableListOf<() -> Unit>()

    @AfterEach
    fun tearDown() {
        cleanupActions.forEach { it() }
        cleanupActions.clear()
    }

    @Test
    fun `inboxFeedStatsForSettledWindow hydrates single-feed exact stats without full scan and updates on dismiss`() =
        runTest {
            val (db, _, repo) =
                createEnvWithTransport("scoped_stats.preferences_pb") {
                    HttpResponse(statusCode = 200, body = "{}")
                }
            repo.catalog.ensureSystemSeeded()
            val realDao = db.dao()
            realDao.upsertFeed(FeedRow("feed-a", "Feed A", "https://a.example/rss.xml"))
            seedEntry(realDao, "feed-a", "e-1", "unread")
            seedEntry(realDao, "feed-a", "e-2", "unread")
            seedEntry(realDao, "feed-a", "e-3", "dismissed")

            val fullScanCalls = AtomicInteger(0)
            val singleFeedCalls = AtomicInteger(0)
            val spyDao = spyFeedStatsDao(realDao, fullScanCalls, singleFeedCalls)
            val streams =
                DomainStreams(
                    catalog = repo.catalog,
                    syncManager = repo.sync,
                    dao = spyDao,
                )
            val scope = InboxBatchDismissScopeKey(selectedFeedId = "feed-a")
            val s1 = realDao.getRepositoryStamp().toInboxInputStamp()
            val settled = MutableStateFlow(scope to s1)

            val emissions = mutableListOf<InboxFeedStatsEmission>()
            val firstDone = CompletableDeferred<Unit>()
            val job = launch {
                streams.inboxFeedStatsForSettledWindow(settled).take(2).collect { emission ->
                    emissions.add(emission)
                    firstDone.complete(Unit)
                }
            }
            firstDone.await()
            assertEquals(0, fullScanCalls.get())
            assertEquals(1, singleFeedCalls.get())
            assertEquals("feed-a", emissions.first().scopeFeedId)
            assertEquals(2, emissions.first().statsById["feed-a"]?.unreadCount)
            assertEquals(3, emissions.first().statsById["feed-a"]?.entryCount)

            realDao.upsertEntryState(
                EntryStateEntity(
                    entryId = "e-1",
                    inboxState = "dismissed",
                    updatedAt = "2026-06-02T00:00:00Z",
                )
            )
            settled.value = scope to realDao.getRepositoryStamp().toInboxInputStamp()
            job.join()

            assertEquals(0, fullScanCalls.get())
            assertEquals(2, singleFeedCalls.get())
            assertEquals(1, emissions.last().statsById["feed-a"]?.unreadCount)
            assertEquals(3, emissions.last().statsById["feed-a"]?.entryCount)
        }

    @Test
    fun `0-entry feed uses FeedStatsCache hit without querying getFeedStatsByIds`() = runTest {
        val (db, _, repo) =
            createEnvWithTransport("zero_entry_cache_hit.preferences_pb") {
                HttpResponse(statusCode = 200, body = "{}")
            }
        repo.catalog.ensureSystemSeeded()
        val realDao = db.dao()
        realDao.upsertFeed(FeedRow("feed-empty", "Empty Feed", "https://empty.example/rss.xml"))
        realDao.upsertFeed(FeedRow("feed-full", "Full Feed", "https://full.example/rss.xml"))
        seedEntry(realDao, "feed-full", "e-1", "unread")

        val fullScanCalls = AtomicInteger(0)
        val singleFeedCalls = AtomicInteger(0)
        val spyDao = spyFeedStatsDao(realDao, fullScanCalls, singleFeedCalls)
        val cache = FeedStatsCache()

        loadFeedsAndRecordStats(spyDao, cache)
        assertEquals(1, fullScanCalls.get())
        assertEquals(0, singleFeedCalls.get())

        val currentStamp = realDao.getRepositoryStamp().toFeedStatsStamp()
        val singleEmission =
            resolveSingleFeedStatsEmission(
                dao = spyDao,
                cache = cache,
                feedId = "feed-empty",
                triggerStamp = currentStamp,
            )
        assertEquals("feed-empty", singleEmission.scopeFeedId)
        assertTrue(singleEmission.statsById.isEmpty())
        assertEquals(0, singleFeedCalls.get())

        val modalData =
            loadFeedContextModalDataFromDao(
                dao = spyDao,
                feedId = "feed-empty",
                feedStatsCache = cache,
            )
        assertEquals("feed-empty", modalData.feed?.id)
        assertEquals(0, modalData.feed?.entryCount)
        assertEquals(0, singleFeedCalls.get())
    }

    @Test
    fun `resolveFeedStatsForInboxWindow blocks stale affinity unreadCount after dismiss and cross-feed leaks`() {
        val rowAStale =
            FeedStatsRow(
                id = "feed-a",
                unreadCount = 420,
                consumedCount = 10,
                entryCount = 500,
                latestEntryAt = null,
            )
        val rowAFresh =
            FeedStatsRow(
                id = "feed-a",
                unreadCount = 419,
                consumedCount = 10,
                entryCount = 500,
                latestEntryAt = null,
            )
        val rowB =
            FeedStatsRow(
                id = "feed-b",
                unreadCount = 200,
                consumedCount = 5,
                entryCount = 300,
                latestEntryAt = null,
            )
        val stampBeforeDismiss =
            FeedStatsStamp(
                entriesStamp = 1,
                contentsStamp = 1,
                specsStamp = 1,
                membersStamp = 1,
                feedsStamp = 1,
                logsStamp = 1,
                statesStamp = 1,
            )
        val windowAfterDismiss =
            InboxInputStamp(
                entriesStamp = 1,
                identsStamp = 1,
                specsStamp = 1,
                membersStamp = 1,
                logsStamp = 1,
                statesStamp = 2,
                contentsStamp = 1,
                feedsStamp = 1,
            )

        // Global affinity cached before dismiss MUST NOT leak stale unreadCount into ScopedInbox.
        val staleAffinity =
            InboxFeedStatsEmission(
                statsById = mapOf("feed-a" to rowAStale),
                scopeFeedId = null,
                statsStamp = stampBeforeDismiss,
            )
        assertTrue(
            resolveFeedStatsForInboxWindow("feed-a", windowAfterDismiss, staleAffinity).isEmpty()
        )
        // Fresh global affinity at >= window stamp IS valid on Frame 1 of ScopedInbox.
        val freshAffinity =
            InboxFeedStatsEmission(
                statsById = mapOf("feed-a" to rowAFresh),
                scopeFeedId = null,
                statsStamp = windowAfterDismiss.toFeedStatsStamp(),
            )
        assertEquals(
            mapOf("feed-a" to rowAFresh),
            resolveFeedStatsForInboxWindow("feed-a", windowAfterDismiss, freshAffinity),
        )

        // Rapid feed-a -> feed-b switch MUST NOT overlay feed-a's single-feed map onto feed-b.
        val singleFeedA =
            InboxFeedStatsEmission(
                statsById = mapOf("feed-a" to rowAStale),
                scopeFeedId = "feed-a",
                statsStamp = stampBeforeDismiss,
            )
        assertTrue(
            resolveFeedStatsForInboxWindow("feed-b", windowAfterDismiss, singleFeedA).isEmpty()
        )
        // Unscoped Inbox MUST NOT overlay a single-feed map.
        assertTrue(resolveFeedStatsForInboxWindow(null, windowAfterDismiss, singleFeedA).isEmpty())
        // In-feed mutation keeps SAME feed's stats across the 1-frame settle window to avoid
        // flicker.
        assertEquals(
            mapOf("feed-a" to rowAStale),
            resolveFeedStatsForInboxWindow("feed-a", windowAfterDismiss, singleFeedA),
        )
        val singleFeedB =
            InboxFeedStatsEmission(
                statsById = mapOf("feed-b" to rowB),
                scopeFeedId = "feed-b",
                statsStamp = windowAfterDismiss.toFeedStatsStamp(),
            )
        assertEquals(
            mapOf("feed-b" to rowB),
            resolveFeedStatsForInboxWindow("feed-b", windowAfterDismiss, singleFeedB),
        )
    }

    @Test
    fun `pull-to-refresh helpers dispatch RefreshFeed and observe refreshingFeedIds for single-feed scope`() {
        assertEquals(MainAction.ManualRefresh, resolveInboxRefreshAction(selectedFeedId = null))
        assertEquals(
            MainAction.RefreshFeed("feed-42"),
            resolveInboxRefreshAction(selectedFeedId = "feed-42"),
        )

        val state =
            InboxUiState(
                isInitialLoading = false,
                isManualRefreshing = true,
                refreshingFeedIds = setOf("feed-42"),
            )
        assertTrue(isInboxScopeRefreshing(state, selectedFeedId = null))
        assertTrue(isInboxScopeRefreshing(state, selectedFeedId = "feed-42"))
        assertFalse(isInboxScopeRefreshing(state, selectedFeedId = "feed-other"))
        assertTrue(
            isInboxScopeRefreshing(
                state.copy(isManualRefreshing = false),
                selectedFeedId = "feed-42",
            )
        )
    }

    @Test
    fun `resolveInboxHeaderBadgeText formats scoped totals and blocks global unreadCount and cross-scope hasMore leaks`() {
        val pagedEntries = List(150) { idx -> sampleEntry("e-$idx") }
        val bigFeed =
            sampleFeed(
                id = "feed-big",
                title = "Big Feed",
                unreadCount = 420,
                consumedCount = 210,
                entryCount = 1250,
            )

        val scopedState =
            InboxUiState(
                isInitialLoading = false,
                selectedFeedId = "feed-big",
                activeFilter = InboxFilter.UNREAD,
                hasMore = true,
                inboxUnreadCount = 999,
            )
        assertEquals(
            "420",
            resolveInboxHeaderBadgeText(scopedState, pagedEntries, "feed-big", bigFeed, null),
        )
        assertEquals(
            "1,250",
            resolveInboxHeaderBadgeText(
                scopedState.copy(activeFilter = InboxFilter.ALL),
                pagedEntries,
                "feed-big",
                bigFeed,
                null,
            ),
        )
        assertEquals(
            "210",
            resolveInboxHeaderBadgeText(
                scopedState.copy(activeFilter = InboxFilter.FINISHED),
                pagedEntries,
                "feed-big",
                bigFeed,
                null,
            ),
        )
        assertEquals(
            "150+",
            resolveInboxHeaderBadgeText(
                scopedState.copy(activeFilter = InboxFilter.ARCHIVED),
                pagedEntries,
                "feed-big",
                bigFeed,
                null,
            ),
        )
        assertEquals(
            "150+",
            resolveInboxHeaderBadgeText(
                scopedState.copy(
                    activeFilter = InboxFilter.ALL,
                    activeFormatFilter = InboxFormatFilter.VIDEOS,
                ),
                pagedEntries,
                "feed-big",
                bigFeed,
                null,
            ),
        )
        assertEquals(
            "150+",
            resolveInboxHeaderBadgeText(
                scopedState,
                pagedEntries,
                "feed-big",
                sampleFeed("feed-big", "Unhydrated"),
                null,
            ),
        )

        // selectedFeedId != null && selectedFeed == null MUST NEVER leak global inboxUnreadCount.
        assertNull(
            resolveInboxHeaderBadgeText(
                scopedState.copy(isInitialLoading = true),
                pagedEntries.take(3),
                "feed-big",
                selectedFeed = null,
                selectedTag = null,
            )
        )
        assertEquals(
            "3+",
            resolveInboxHeaderBadgeText(
                scopedState,
                pagedEntries.take(3),
                "feed-big",
                selectedFeed = null,
                selectedTag = null,
            ),
        )

        // Scope mismatch MUST NOT leak state.hasMore into the rendered scope.
        assertEquals(
            "3",
            resolveInboxHeaderBadgeText(
                scopedState.copy(selectedFeedId = null, hasMore = true),
                pagedEntries.take(3),
                selectedFeedId = "feed-big",
                selectedFeed = bigFeed,
                selectedTag = null,
            ),
        )
        assertEquals(
            "12",
            resolveInboxHeaderBadgeText(
                scopedState.copy(
                    selectedFeedId = "feed-big",
                    activeFilter = InboxFilter.ALL,
                    hasMore = true,
                ),
                pagedEntries.take(12),
                selectedFeedId = null,
                selectedFeed = null,
                selectedTag = null,
            ),
        )
        // Unscoped Inbox UNREAD still uses global inboxUnreadCount cleanly.
        assertEquals(
            "999",
            resolveInboxHeaderBadgeText(
                scopedState.copy(selectedFeedId = null, activeFilter = InboxFilter.UNREAD),
                pagedEntries.take(12),
                selectedFeedId = null,
                selectedFeed = null,
                selectedTag = null,
            ),
        )
    }

    @Test
    fun `shouldShowScopedFeedStatusBanners suppresses duplicate Paused and Error banners only on 0-item empty feed`() {
        // 0-item feed where ScopedFeedEmptyState renders RESUME_FEED / RETRY_REFRESH -> suppress.
        assertFalse(
            shouldShowScopedFeedStatusBanners(
                entriesEmpty = true,
                isInitialLoading = false,
                hasEntriesAtAll = false,
            )
        )
        // Feed with existing items hidden by active filter -> keep banner visible.
        assertTrue(
            shouldShowScopedFeedStatusBanners(
                entriesEmpty = true,
                isInitialLoading = false,
                hasEntriesAtAll = true,
            )
        )
        // Feed with visible items -> keep banner visible.
        assertTrue(
            shouldShowScopedFeedStatusBanners(
                entriesEmpty = false,
                isInitialLoading = false,
                hasEntriesAtAll = true,
            )
        )
        // Initial loading state -> keep banner visible while loading.
        assertTrue(
            shouldShowScopedFeedStatusBanners(
                entriesEmpty = true,
                isInitialLoading = true,
                hasEntriesAtAll = false,
            )
        )
    }

    @Test
    fun `resolveScopedFeedEmptyState returns feed-specific copy and resets format filters cleanly on 0-entry feeds`() {
        val paused = sampleFeed("f-p", "Oxide and Friends", isActive = false)
        val pausedModel =
            resolveScopedFeedEmptyState(
                feed = paused,
                hasEntriesAtAll = false,
                activeFilter = InboxFilter.ALL,
                activeFormatFilter = InboxFormatFilter.ALL,
                isRefreshing = false,
            )
        assertEquals("Oxide and Friends is paused.", pausedModel.headline)
        assertEquals("Resume Feed", pausedModel.primaryActionLabel)
        assertEquals(ScopedFeedEmptyPrimaryActionKind.RESUME_FEED, pausedModel.primaryActionKind)

        val errored = sampleFeed("f-e", "Broken Blog", lastError = "HTTP 502")
        val erroredModel =
            resolveScopedFeedEmptyState(
                feed = errored,
                hasEntriesAtAll = false,
                activeFilter = InboxFilter.ALL,
                activeFormatFilter = InboxFormatFilter.ALL,
                isRefreshing = false,
            )
        assertEquals("Couldn't refresh Broken Blog.", erroredModel.headline)
        assertEquals("HTTP 502", erroredModel.detail)
        assertEquals("Retry Refresh", erroredModel.primaryActionLabel)
        assertFalse(erroredModel.isPrimaryActionBusy)

        val retryingModel =
            resolveScopedFeedEmptyState(
                feed = errored,
                hasEntriesAtAll = false,
                activeFilter = InboxFilter.ALL,
                activeFormatFilter = InboxFormatFilter.ALL,
                isRefreshing = true,
            )
        assertEquals("Refreshing…", retryingModel.primaryActionLabel)
        assertTrue(retryingModel.isPrimaryActionBusy)

        val filteredUnread =
            resolveScopedFeedEmptyState(
                feed = sampleFeed("f-u", "Dan Luu"),
                hasEntriesAtAll = true,
                activeFilter = InboxFilter.UNREAD,
                activeFormatFilter = InboxFormatFilter.ALL,
                isRefreshing = false,
            )
        assertEquals("No new items in Dan Luu.", filteredUnread.headline)
        assertEquals("Show All Items", filteredUnread.primaryActionLabel)
        assertEquals(
            ScopedFeedEmptyPrimaryActionKind.SHOW_ALL_ITEMS,
            filteredUnread.primaryActionKind,
        )

        val filteredFormatWithItems =
            resolveScopedFeedEmptyState(
                feed = sampleFeed("f-f", "Dan Luu"),
                hasEntriesAtAll = true,
                activeFilter = InboxFilter.ALL,
                activeFormatFilter = InboxFormatFilter.VIDEOS,
                isRefreshing = false,
            )
        assertEquals(
            ScopedFeedEmptyPrimaryActionKind.CLEAR_FILTERS,
            filteredFormatWithItems.primaryActionKind,
        )

        // On a 0-entry feed with format filter, clearing resets to UNREAD + ALL (no stray [All]
        // chip).
        val zeroEntryWithFormat =
            resolveScopedFeedEmptyState(
                feed = sampleFeed("f-z", "Zero Feed"),
                hasEntriesAtAll = false,
                activeFilter = InboxFilter.UNREAD,
                activeFormatFilter = InboxFormatFilter.VIDEOS,
                isRefreshing = false,
            )
        assertEquals(
            ScopedFeedEmptyPrimaryActionKind.RESET_FILTERS,
            zeroEntryWithFormat.primaryActionKind,
        )
        val dispatched = mutableListOf<MainAction>()
        dispatchScopedFeedEmptyPrimaryAction(
            feedId = "f-z",
            kind = zeroEntryWithFormat.primaryActionKind,
            onAction = dispatched::add,
        )
        assertEquals(
            listOf(
                MainAction.SelectFilter(InboxFilter.UNREAD),
                MainAction.SelectInboxFormatFilter(InboxFormatFilter.ALL),
            ),
            dispatched,
        )

        val emptyActive =
            resolveScopedFeedEmptyState(
                feed = sampleFeed("f-empty", "Fresh Podcast"),
                hasEntriesAtAll = false,
                activeFilter = InboxFilter.ALL,
                activeFormatFilter = InboxFormatFilter.ALL,
                isRefreshing = false,
            )
        assertEquals("No items in Fresh Podcast yet.", emptyActive.headline)
        assertEquals("Refresh Feed", emptyActive.primaryActionLabel)
        assertEquals(ScopedFeedEmptyPrimaryActionKind.REFRESH_FEED, emptyActive.primaryActionKind)
    }

    private fun spyFeedStatsDao(
        realDao: RocheDao,
        fullScanCalls: AtomicInteger,
        singleFeedCalls: AtomicInteger,
    ): RocheDao =
        object : RocheDao by realDao {
            override suspend fun getFeedStats(): List<FeedStatsRow> {
                fullScanCalls.incrementAndGet()
                return realDao.getFeedStats()
            }

            override suspend fun getFeedStatsByIds(feedIds: List<String>): List<FeedStatsRow> {
                singleFeedCalls.incrementAndGet()
                return realDao.getFeedStatsByIds(feedIds)
            }
        }

    private fun createEnvWithTransport(
        prefsFileName: String,
        transport: suspend (HttpRequest) -> HttpResponse,
    ): Triple<RocheDatabase, SettingsRepository, RocheRepository> {
        val managedDb = ManagedTestDatabase()
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val settings =
            SettingsRepository(
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(tempDir, prefsFileName) },
                )
            )
        runBlocking { settings.prewarm() }
        val repo =
            mockRepository(
                database = managedDb.database,
                settings = settings,
                transport = transport,
            )
        cleanupActions.add {
            runBlocking { dataStoreScope.coroutineContext[Job]?.cancelAndJoin() }
            managedDb.close()
        }
        return Triple(managedDb.database, settings, repo)
    }

    private suspend fun seedEntry(
        dao: RocheDao,
        feedId: String,
        entryId: String,
        inboxState: String,
    ) {
        val ts = "2026-06-01T12:00:00Z"
        dao.upsertEntry(
            EntryEntity(
                id = entryId,
                kind = "article",
                title = "Title $entryId",
                url = "https://a.example/$entryId",
                publishedAt = ts,
                createdAt = ts,
                updatedAt = ts,
            )
        )
        dao.upsertEntryContent(EntryContentEntity(entryId = entryId, contentType = "article"))
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = entryId,
                inboxState = inboxState,
                updatedAt = ts,
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(collectionId = feedId, entryId = entryId, addedAt = ts)
        )
    }

    private fun sampleFeed(
        id: String,
        title: String,
        unreadCount: Int = 0,
        consumedCount: Int = 0,
        entryCount: Int = 0,
        isActive: Boolean = true,
        lastError: String? = null,
    ): FeedItem =
        FeedItem(
            id = id,
            title = title,
            url = "https://example.org/$id.xml",
            siteUrl = null,
            feedType = FeedType.RSS,
            unreadCount = unreadCount,
            lastError = lastError,
            isActive = isActive,
            consumedCount = consumedCount,
            entryCount = entryCount,
        )

    private fun sampleEntry(id: String): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "feed-big",
            feedTitle = "Big Feed",
            title = "Entry $id",
            url = "https://example.org/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.ARTICLE,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T12:00:00Z",
            createdAt = "2026-06-01T12:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            tags = emptyList(),
        )
}
