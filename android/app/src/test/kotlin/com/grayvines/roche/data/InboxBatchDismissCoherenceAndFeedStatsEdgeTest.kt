package com.grayvines.roche.data

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FEED_STATS_BY_IDS_SQL
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.inbox.isInboxBatchDismissSummaryPending
import com.grayvines.roche.ui.inbox.resolveInboxBatchDismissSummary
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class InboxBatchDismissCoherenceAndFeedStatsEdgeTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `InboxBatchDismissSummaryCache enforces TTL, stale-write rejection, LRU eviction, and normalized tags`() {
        val clockMs = AtomicLong(1_700_000_000_000L)
        val cache = InboxBatchDismissSummaryCache(nowMillis = clockMs::get)

        // Case-insensitive & whitespace tag normalization.
        assertEquals(
            InboxBatchDismissScopeKey(selectedTag = "rust"),
            InboxBatchDismissScopeKey(selectedTag = "  RuSt "),
        )
        assertEquals(
            InboxBatchDismissScopeKey(selectedTag = null),
            InboxBatchDismissScopeKey(selectedTag = "   "),
        )

        val s1 = InboxInputStamp(1, 0, 0, 0, 0, 1, 0, 1)
        val s2 = InboxInputStamp(1, 0, 0, 0, 0, 2, 0, 1)
        val unscoped = InboxBatchDismissScopeKey(filter = InboxFilter.UNREAD)
        val sum1 = InboxBatchDismissSummary(dismissibleCount = 10)
        val sum2 = InboxBatchDismissSummary(dismissibleCount = 9)

        cache.put(s1, unscoped, sum1, s1.toArchiveRevisionStamp())
        assertEquals(sum1, cache.get(s1, unscoped)?.summary)
        assertEquals(sum1, cache.lookupLatestForScope(unscoped, s1)?.summary)
        // Wildcard null expectedInputStamp must NEVER match.
        assertNull(cache.lookupLatestForScope(unscoped, expectedInputStamp = null))

        // Advancing clock past 10-minute TTL expires both get() and lookupLatestForScope().
        clockMs.addAndGet(MAX_BATCH_DISMISS_SUMMARY_AGE_MS)
        assertNull(cache.get(s1, unscoped))
        assertNull(cache.lookupLatestForScope(unscoped, s1))

        // Clock jumping backwards past TTL also expires safely.
        cache.put(s1, unscoped, sum1, s1.toArchiveRevisionStamp())
        clockMs.addAndGet(-MAX_BATCH_DISMISS_SUMMARY_AGE_MS)
        assertNull(cache.lookupLatestForScope(unscoped, s1))

        // Stale backward put(s1) after put(s2) is rejected without overwriting s2.
        cache.put(s2, unscoped, sum2, s2.toArchiveRevisionStamp())
        cache.put(s1, unscoped, sum1, s1.toArchiveRevisionStamp())
        assertEquals(sum2, cache.get(s2, unscoped)?.summary)
        assertNull(cache.get(s1, unscoped))

        // LRU eviction at > MAX_BATCH_DISMISS_SUMMARY_CACHE_ENTRIES (16) scopes.
        val tag0 = InboxBatchDismissScopeKey(selectedTag = "tag-0")
        val tag1 = InboxBatchDismissScopeKey(selectedTag = "tag-1")
        cache.put(
            s2,
            tag0,
            InboxBatchDismissSummary(dismissibleCount = 1),
            s2.toArchiveRevisionStamp(),
        )
        repeat(MAX_BATCH_DISMISS_SUMMARY_CACHE_ENTRIES) { idx ->
            val key = InboxBatchDismissScopeKey(selectedTag = "tag-${idx + 1}")
            cache.put(
                s2,
                key,
                InboxBatchDismissSummary(dismissibleCount = idx + 2),
                s2.toArchiveRevisionStamp(),
            )
        }
        // Refreshing tag1 makes tag0/unscoped oldest; inserting one more evicts eldest.
        assertNotNull(cache.get(s2, tag1))
        assertNull(cache.get(s2, unscoped))
        assertNull(cache.get(s2, tag0))
        val tagLast =
            InboxBatchDismissScopeKey(selectedTag = "tag-$MAX_BATCH_DISMISS_SUMMARY_CACHE_ENTRIES")
        assertNotNull(cache.get(s2, tagLast))
    }

    @Test
    fun `DomainStreams TTL recomputes age buckets at same stamp and liveStamp prevents multi-page cache poisoning`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "ttl_and_live_stamp.db",
                    prefsFileName = "ttl_and_live_stamp.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )

                // Entry published 6d 23h 55m before t0 -> crosses 7d boundary after +10 min!
                val t0 = Instant.parse("2026-12-15T12:00:00Z")
                val clockMs = AtomicLong(t0.toEpochMilli())
                val borderlinePub =
                    formatUtcMillisIso(t0.minus(7, ChronoUnit.DAYS).plus(5, ChronoUnit.MINUTES))
                seedCteTestEntry(realDao, "e-border", FEED_A, "article", borderlinePub)

                val spyDao = SpyBatchDismissRocheDao(realDao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                        nowMillis = clockMs::get,
                    )
                val unscoped = InboxBatchDismissScopeKey(filter = InboxFilter.UNREAD)
                val settledWindowFlow =
                    combine(MutableStateFlow(unscoped), streams.inboxInputStampFlow(), ::Pair)

                val beforeExpiry =
                    streams.inboxBatchDismissSummaryForSettledWindow(settledWindowFlow).first()
                assertEquals(1, beforeExpiry.summary?.dismissibleCount)
                assertEquals(0, beforeExpiry.summary?.olderThan7DaysCount)
                assertEquals(1, spyDao.unreadSummaryCalls.get())

                // Advance fake clock by 10 min (TTL boundary) at the EXACT SAME DB stamp -> must
                // re-query SQLite with the new clock and flip olderThan7DaysCount 0 -> 1!
                clockMs.addAndGet(MAX_BATCH_DISMISS_SUMMARY_AGE_MS)
                val afterExpiry =
                    streams.inboxBatchDismissSummaryForSettledWindow(settledWindowFlow).first()
                assertEquals(1, afterExpiry.summary?.dismissibleCount)
                assertEquals(1, afterExpiry.summary?.olderThan7DaysCount)
                assertEquals(2, spyDao.unreadSummaryCalls.get())

                // Simulate throttled triggerStamp frozen at S1 while SQLite has already moved to
                // S2 (e.g. during isMultiPagePullActive). Live-stamp read inside tx MUST cache and
                // emit S2 — never poisoning S1!
                val frozenStampS1 = realDao.getRepositoryStamp().toInboxInputStamp()
                seedCteTestEntry(realDao, "e-during-pull", FEED_A, "article", borderlinePub)
                val liveStampS2 = realDao.getRepositoryStamp().toInboxInputStamp()
                assertTrue(liveStampS2 != frozenStampS1)

                val emissionDuringPull =
                    streams
                        .inboxBatchDismissSummaryForSettledWindow(flowOf(unscoped to frozenStampS1))
                        .first()
                assertEquals(liveStampS2, emissionDuringPull.inputStamp)
                assertEquals(2, emissionDuringPull.summary?.dismissibleCount)
                assertNull(streams.lookupCachedInboxBatchDismissSummary(unscoped, frozenStampS1))
                assertEquals(
                    2,
                    streams
                        .lookupCachedInboxBatchDismissSummary(unscoped, liveStampS2)
                        ?.summary
                        ?.dismissibleCount,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `non-archive showInInbox mutation clears stale gated summary without mislabeling S1 as S2`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "non_archive_gated.db",
                    prefsFileName = "non_archive_gated.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            var vm: MainViewModel? = null
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                realDao.upsertFeed(
                    FeedRow(FEED_B, "Feed B", "https://b.example/rss", showInInbox = true)
                )
                seedCteTestEntry(realDao, "a-1", FEED_A, "article", "2026-12-10T10:00:00Z")
                seedCteTestEntry(realDao, "b-1", FEED_B, "article", "2026-12-10T11:00:00Z")

                val gate1 = CompletableDeferred<Unit>()
                val gate2 = CompletableDeferred<Unit>()
                val spyDao =
                    SpyBatchDismissRocheDao(realDao, unreadSummaryGates = listOf(gate1, gate2))
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )
                val model =
                    MainViewModel(
                            repository = env.repositoryWithStreams(streams),
                            settingsRepository = env.settings,
                            savedStateHandle = SavedStateHandle(),
                        )
                        .also { vm = it }
                val inboxJob = collectInBackground(model.inboxState)

                // Even with <= 150 items (`hasMore == false`), pending async summary MUST mark
                // `isBatchDismissSummaryPending == true` until the DB-wide summary resolves!
                val initialWindow =
                    model.inboxState.first { !it.isInitialLoading && it.visibleEntries.size == 2 }
                assertFalse(initialWindow.hasMore)
                assertNull(initialWindow.batchDismissSummary)
                assertTrue(initialWindow.isBatchDismissSummaryPending)
                assertTrue(isInboxBatchDismissSummaryPending(initialWindow, null, null))

                gate1.complete(Unit)
                val settledS1 =
                    model.inboxState.first {
                        !it.isBatchDismissSummaryPending &&
                            it.batchDismissSummary?.dismissibleCount == 2
                    }
                assertFalse(isInboxBatchDismissSummaryPending(settledS1, null, null))

                // Toggle feed_sources.showInInbox (changes feedsStamp ONLY, NOT
                // ArchiveRevisionStamp!)
                // while S2 summary is gated -> stale S1 count (2) MUST clear immediately!
                val feedB = realDao.getFeedSourceById(FEED_B)!!
                realDao.upsertFeedSource(feedB.copy(showInInbox = false))
                val s2Pending =
                    model.inboxState.first {
                        it.visibleEntries.size == 1 &&
                            it.batchDismissSummary == null &&
                            it.isBatchDismissSummaryPending
                    }
                assertTrue(isInboxBatchDismissSummaryPending(s2Pending, null, null))

                gate2.complete(Unit)
                val settledS2 =
                    model.inboxState.first {
                        !it.isBatchDismissSummaryPending &&
                            it.batchDismissSummary?.dismissibleCount == 1
                    }
                assertEquals(1, settledS2.batchDismissSummary?.dismissibleCount)
                inboxJob.cancel()
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `scope-switch races across UNREAD-STARRED, tagA-tagB, and tag-to-Unscoped never expose stale summary`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "scope_switch_races.db",
                    prefsFileName = "scope_switch_races.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            var vm: MainViewModel? = null
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                realDao.upsertTag(TagRow(id = "t-alpha", name = "Alpha"))
                realDao.upsertTag(TagRow(id = "t-beta", name = "Beta"))
                repeat(DEFAULT_INBOX_PAGE_SIZE + 10) { idx ->
                    val id = "u-${idx.toString().padStart(3, '0')}"
                    seedCteTestEntry(realDao, id, FEED_A, "article", "2026-12-01T10:00:00Z")
                }
                addCteTestToCollection(
                    realDao,
                    STARRED_COLLECTION_ID,
                    "u-000",
                    "2026-12-01T12:00:00Z",
                )
                realDao.insertItemTag(ItemTagRow("u-000", "t-alpha"))
                realDao.insertItemTag(ItemTagRow("u-001", "t-beta"))
                realDao.insertItemTag(ItemTagRow("u-002", "t-beta"))

                val unreadGate1 = CompletableDeferred<Unit>()
                val unreadGate2 = CompletableDeferred<Unit>()
                val starredGate = CompletableDeferred<Unit>()
                val tagGate1 = CompletableDeferred<Unit>()
                val tagGate2 = CompletableDeferred<Unit>()
                val spyDao =
                    SpyBatchDismissRocheDao(
                        delegate = realDao,
                        unreadSummaryGates = listOf(unreadGate1, unreadGate2),
                        starredSummaryGates = listOf(starredGate),
                        tagSummaryGates = listOf(tagGate1, tagGate2),
                    )
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )
                val model =
                    MainViewModel(
                            repository = env.repositoryWithStreams(streams),
                            settingsRepository = env.settings,
                            savedStateHandle = SavedStateHandle(),
                        )
                        .also { vm = it }
                val inboxJob = collectInBackground(model.inboxState)

                // 1. Settle UNREAD (hasMore = true, 160 items).
                unreadGate1.complete(Unit)
                model.inboxState.first {
                    !it.isBatchDismissSummaryPending &&
                        it.batchDismissSummary?.dismissibleCount == DEFAULT_INBOX_PAGE_SIZE + 10
                }

                // 2. UNREAD -> STARRED with gated starred summary.
                verifyUnreadToStarredRace(model, starredGate)

                // 3. UNREAD -> #Alpha -> #Beta -> DB write -> Unscoped race.
                verifyTagSwitchingAndUnscopedReturnRace(
                    model = model,
                    realDao = realDao,
                    tagGate1 = tagGate1,
                    tagGate2 = tagGate2,
                    unreadGate2 = unreadGate2,
                )
                inboxJob.cancel()
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    private suspend fun verifyUnreadToStarredRace(
        model: MainViewModel,
        starredGate: CompletableDeferred<Unit>,
    ) {
        model.dispatch(MainAction.SelectFilter(InboxFilter.STARRED))
        val starredPending =
            model.inboxState.first {
                it.activeFilter == InboxFilter.STARRED &&
                    it.visibleEntries.size == 1 &&
                    it.isBatchDismissSummaryPending &&
                    it.batchDismissSummary == null
            }
        assertFalse(starredPending.hasMore)
        assertTrue(isInboxBatchDismissSummaryPending(starredPending, null, null))
        starredGate.complete(Unit)
        model.inboxState.first {
            it.activeFilter == InboxFilter.STARRED &&
                !it.isBatchDismissSummaryPending &&
                it.batchDismissSummary?.dismissibleCount == 1
        }
    }

    private suspend fun verifyTagSwitchingAndUnscopedReturnRace(
        model: MainViewModel,
        realDao: RocheDao,
        tagGate1: CompletableDeferred<Unit>,
        tagGate2: CompletableDeferred<Unit>,
        unreadGate2: CompletableDeferred<Unit>,
    ) {
        model.dispatch(MainAction.SelectFilter(InboxFilter.UNREAD))
        model.inboxState.first {
            it.activeFilter == InboxFilter.UNREAD && !it.isBatchDismissSummaryPending
        }
        verifyGatedTagTransition(model, tag = "Alpha", expectedCount = 1, gate = tagGate1)
        verifyGatedTagTransition(model, tag = "Beta", expectedCount = 2, gate = tagGate2)

        // Advance DB while on #Beta (hasMore=false), then navigate back to Unscoped (hasMore=true)
        // while Unscoped's new summary is gated: must NEVER treat stale #Beta hasMore=false as
        // ready!
        val state5 = realDao.getEntryStateById("u-005")!!
        realDao.upsertEntryState(state5.copy(inboxState = "dismissed"))
        model.dispatch(MainAction.FilterByTag(null))
        val unscopedPending =
            model.inboxState.first {
                it.selectedTag == null &&
                    it.batchDismissSummary == null &&
                    it.isBatchDismissSummaryPending
            }
        assertTrue(isInboxBatchDismissSummaryPending(unscopedPending, null, null))

        unreadGate2.complete(Unit)
        val unscopedSettled =
            model.inboxState.first {
                it.selectedTag == null &&
                    !it.isBatchDismissSummaryPending &&
                    it.batchDismissSummary?.dismissibleCount == DEFAULT_INBOX_PAGE_SIZE + 9
            }
        assertTrue(unscopedSettled.hasMore)
        assertFalse(isInboxBatchDismissSummaryPending(unscopedSettled, null, null))
    }

    private suspend fun verifyGatedTagTransition(
        model: MainViewModel,
        tag: String,
        expectedCount: Int,
        gate: CompletableDeferred<Unit>,
    ) {
        model.dispatch(MainAction.FilterByTag(tag))
        val pending =
            model.inboxState.first {
                it.selectedTag == tag &&
                    it.visibleEntries.size == expectedCount &&
                    it.isBatchDismissSummaryPending &&
                    it.batchDismissSummary == null
            }
        assertFalse(pending.hasMore)
        assertTrue(isInboxBatchDismissSummaryPending(pending, null, tag))
        gate.complete(Unit)
        model.inboxState.first {
            it.selectedTag == tag &&
                !it.isBatchDismissSummaryPending &&
                it.batchDismissSummary?.dismissibleCount == expectedCount
        }
    }

    @Test
    fun `STARRED fallback summary includes globally shadowed entries while UNREAD excludes them`() {
        val shadowedEntry =
            InboxEntry(
                id = "yt-shadowed",
                feedId = FEED_A,
                feedTitle = "YT",
                title = "Shadowed Video",
                url = "https://example.com/v",
                author = "Ada",
                summary = "",
                contentText = "",
                contentHtml = "",
                contentType = ContentType.VIDEO,
                status = ItemStatus.UNREAD,
                isFavorite = true,
                isCachedOffline = false,
                publishedAt = "2026-12-01T00:00:00Z",
                createdAt = "2026-12-01T00:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
                tags = emptyList(),
                entryKind = EntryKind.VIDEO,
                inFeedInbox = true,
                feedShowsInInbox = true,
                isShadowedInGlobalInbox = true,
            )
        val unreadFallback =
            resolveInboxBatchDismissSummary(
                state = InboxUiState(isInitialLoading = false, activeFilter = InboxFilter.UNREAD),
                entries = listOf(shadowedEntry),
                selectedFeedId = null,
                selectedTag = null,
            )
        assertEquals(0, unreadFallback.dismissibleCount)

        val starredFallback =
            resolveInboxBatchDismissSummary(
                state = InboxUiState(isInitialLoading = false, activeFilter = InboxFilter.STARRED),
                entries = listOf(shadowedEntry),
                selectedFeedId = null,
                selectedTag = null,
            )
        assertEquals(1, starredFallback.dismissibleCount)
    }

    @Test
    fun `FEED_STATS excludes empty and merged feeds, 1-ID plan streams without TEMP B-TREE, and non-state tables invalidate summary cache`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "feed_stats_edge_and_table_invalidation.db",
                    prefsFileName = "feed_stats_edge_and_table_invalidation.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                dao.upsertFeed(FeedRow(FEED_EMPTY, "Empty Feed", "https://empty.example/rss"))
                dao.upsertFeed(FeedRow(FEED_MERGED, "Merged Feed", "https://merged.example/rss"))
                seedCteTestEntry(dao, "e-a1", FEED_A, "article", "2026-12-01T00:00:00Z")
                seedCteTestEntry(dao, "e-a2", FEED_A, "video", "2026-12-02T00:00:00Z")
                seedCteTestEntry(dao, "e-a3", FEED_A, "article", "2026-12-03T00:00:00Z")
                seedCteTestEntry(dao, "e-m1", FEED_MERGED, "article", "2026-12-03T00:00:00Z")

                // Mark FEED_MERGED as merged into FEED_A -> must be excluded from FEED_STATS.
                val mergedFeedEntry = dao.getEntryById(FEED_MERGED)!!
                dao.upsertEntry(mergedFeedEntry.copy(mergedIntoId = FEED_A))

                val statsById = dao.getFeedStats().associateBy { it.id }
                assertEquals(setOf(FEED_A), statsById.keys)
                assertEquals(3, statsById[FEED_A]?.entryCount)
                assertNull(statsById[FEED_EMPTY])
                assertNull(statsById[FEED_MERGED])

                // Verify 1-ID FEED_STATS_BY_IDS_SQL EXPLAIN QUERY PLAN streams without TEMP B-TREE.
                ConfiguredBundledSQLiteDriver().open(env.dbFile.absolutePath).use { conn ->
                    val singleIdSql = FEED_STATS_BY_IDS_SQL.replace(":feedIds", "'$FEED_A'")
                    val plan =
                        conn.prepare("EXPLAIN QUERY PLAN $singleIdSql").use { stmt ->
                            buildList {
                                while (stmt.step()) {
                                    add(stmt.getText(3))
                                }
                            }
                        }
                    assertFalse(
                        plan.any { "USE TEMP B-TREE FOR GROUP BY" in it },
                        "Expected zero TEMP B-TREE GROUP BY in 1-ID FEED_STATS_BY_IDS_SQL: $plan",
                    )
                    assertFalse(
                        plan.any { "SCAN entries" in it || "SCAN entry_state" in it },
                        "Expected zero full scans in 1-ID FEED_STATS_BY_IDS_SQL: $plan",
                    )
                }

                // Verify entry_links, rebroadcast_links, entry_content, and collection_specs writes
                // each invalidate InboxBatchDismissSummaryCache via InboxInputStamp.
                val spyDao = SpyBatchDismissRocheDao(dao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )
                val articlesScope =
                    InboxBatchDismissScopeKey(
                        filter = InboxFilter.UNREAD,
                        formatFilter = InboxFormatFilter.ARTICLES,
                    )
                val settledWindowFlow =
                    combine(MutableStateFlow(articlesScope), streams.inboxInputStampFlow(), ::Pair)

                val initial =
                    streams.inboxBatchDismissSummaryForSettledWindow(settledWindowFlow).first()
                assertEquals(2, initial.summary?.dismissibleCount)
                assertEquals(1, spyDao.unreadSummaryCalls.get())

                // 1. entry_links mutation invalidates cache (linking video e-a2 to article e-a1
                // shadows e-a2 while keeping e-a1 & e-a3 visible; forces re-query).
                linkCteTestSim(dao, "e-a1", "e-a2")
                val afterSim =
                    streams.inboxBatchDismissSummaryForSettledWindow(settledWindowFlow).first()
                assertEquals(2, spyDao.unreadSummaryCalls.get())
                assertEquals(2, afterSim.summary?.dismissibleCount)

                // 2. rebroadcast_links mutation invalidates cache (e-a3 rebroadcasting e-a1 shadows
                // e-a1 -> count drops 2 -> 1).
                linkCteTestReb(dao, "e-a1", "e-a3", hasUpdates = false)
                val afterReb =
                    streams.inboxBatchDismissSummaryForSettledWindow(settledWindowFlow).first()
                assertEquals(3, spyDao.unreadSummaryCalls.get())
                assertEquals(1, afterReb.summary?.dismissibleCount)

                // 3. entry_content mutation invalidates cache.
                dao.upsertEntryContent(
                    EntryContentEntity(entryId = "e-a2", contentType = "article")
                )
                streams.inboxBatchDismissSummaryForSettledWindow(settledWindowFlow).first()
                assertEquals(4, spyDao.unreadSummaryCalls.get())

                // 4. collection_specs mutation invalidates cache.
                dao.upsertEntry(
                    EntryEntity(
                        id = "spec-col",
                        kind = "collection",
                        title = "Temp Spec",
                        createdAt = "2026-12-01T00:00:00Z",
                        updatedAt = "2026-12-01T00:00:00Z",
                        hlc = TEST_HLC,
                    )
                )
                dao.upsertCollectionSpec(
                    CollectionSpecEntity(collectionId = "spec-col", role = "tag")
                )
                streams.inboxBatchDismissSummaryForSettledWindow(settledWindowFlow).first()
                assertEquals(5, spyDao.unreadSummaryCalls.get())
            } finally {
                env.close()
            }
        }

    private companion object {
        private const val FEED_A = "feed-a"
        private const val FEED_B = "feed-b"
        private const val FEED_EMPTY = "feed-empty"
        private const val FEED_MERGED = "feed-merged"
        private const val TEST_HLC = "001796000001000-0000-peer"
    }
}
