package com.grayvines.roche.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import com.grayvines.roche.core.RocheDispatchers
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.data.local.BatchDismissSummaryRow
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FEED_STATS_BY_IDS_SQL
import com.grayvines.roche.data.local.FEED_STATS_SQL
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.ui.inbox.isInboxBatchDismissSummaryPending
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
class InboxAsyncBatchDismissAndFeedStatsTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `DomainStreams inboxStamped emits immediately without querying batch dismiss summary`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val env = TestRocheEnv(tempDir, "spy_inbox_stamped.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                seedFeed(realDao, FEED_A, "Feed A", "https://a.example.com/rss.xml")
                val now = Instant.now()
                seedEntry(
                    realDao,
                    "e-1",
                    FEED_A,
                    formatUtcMillisIso(now.minus(2, ChronoUnit.DAYS)),
                )
                seedEntry(
                    realDao,
                    "e-2",
                    FEED_A,
                    formatUtcMillisIso(now.minus(10, ChronoUnit.DAYS)),
                )

                val spyDao = SpyBatchDismissRocheDao(realDao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )

                val queryFlow = MutableStateFlow(InboxWindowQuery(filter = InboxFilter.UNREAD))
                val emission = streams.inboxStamped(queryFlow).first()
                val windowData = emission.data

                assertEquals(2, windowData.visibleEntries.size)
                assertFalse(windowData.isBatchDismissSummaryLoaded)
                assertEquals(InboxBatchDismissSummary(), windowData.batchDismissSummary)
                assertEquals(realDao.getRepositoryStamp().toInboxInputStamp(), emission.inputStamp)
                assertEquals(0, spyDao.unreadSummaryCalls.get())
                assertEquals(0, spyDao.starredSummaryCalls.get())
                assertEquals(0, spyDao.tagSummaryCalls.get())
            } finally {
                env.close()
            }
        }

    @Test
    fun `DomainStreams inboxBatchDismissSummary caches by stamp and scope, ignores pagination, and invalidates on DB writes`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val env = TestRocheEnv(tempDir, "summary_cache_invalidation.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                seedFeed(realDao, FEED_A, "Feed A", "https://a.example.com/rss.xml")
                realDao.upsertTag(TagRow(id = "tag-sys", name = "systems"))
                val now = Instant.now()
                val freshIso = formatUtcMillisIso(now.minus(1, ChronoUnit.DAYS))
                val oldIso = formatUtcMillisIso(now.minus(12, ChronoUnit.DAYS))
                seedEntry(realDao, "e-fresh", FEED_A, freshIso)
                seedEntry(realDao, "e-old", FEED_A, oldIso)
                realDao.insertItemTag(ItemTagRow("e-old", "tag-sys"))

                val spyDao = SpyBatchDismissRocheDao(realDao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )

                val unscoped = InboxBatchDismissScopeKey(filter = InboxFilter.UNREAD)
                val tagScope =
                    InboxBatchDismissScopeKey(filter = InboxFilter.UNREAD, selectedTag = "systems")
                val scopeFlow = MutableStateFlow(unscoped)

                val firstEmission = streams.inboxBatchDismissSummary(scopeFlow).first()
                assertEquals(unscoped, firstEmission.scope)
                assertEquals(2, firstEmission.summary?.dismissibleCount)
                assertEquals(1, firstEmission.summary?.olderThan7DaysCount)
                assertEquals(1, spyDao.unreadSummaryCalls.get())
                assertEquals(1, streams.inboxBatchDismissSummaryLoadCount.get())

                // Re-subscribing at the same DB revision hits the stamp-keyed cache (0 SQL calls).
                val secondEmission = streams.inboxBatchDismissSummary(scopeFlow).first()
                assertEquals(firstEmission.summary, secondEmission.summary)
                assertEquals(1, spyDao.unreadSummaryCalls.get())
                assertEquals(1, streams.inboxBatchDismissSummaryLoadCount.get())

                // Switching to a tag scope queries tag summary, then flipping back to unscoped at
                // the same stamp serves unscoped from cache with 0 extra unread summary queries.
                scopeFlow.value = tagScope
                val tagEmission =
                    streams.inboxBatchDismissSummary(scopeFlow).first { it.scope == tagScope }
                assertEquals(1, tagEmission.summary?.dismissibleCount)
                assertEquals(1, spyDao.tagSummaryCalls.get())

                scopeFlow.value = unscoped
                val cachedBackEmission =
                    streams.inboxBatchDismissSummary(scopeFlow).first { it.scope == unscoped }
                assertEquals(2, cachedBackEmission.summary?.dismissibleCount)
                assertEquals(1, spyDao.unreadSummaryCalls.get())

                // Unsupported scopes run 0 summary queries (feed-scoped returns null; ARCHIVED and
                // FINISHED return empty InboxBatchDismissSummary()).
                val feedScope = InboxBatchDismissScopeKey(selectedFeedId = FEED_A)
                scopeFlow.value = feedScope
                val feedEmission =
                    streams.inboxBatchDismissSummary(scopeFlow).first { it.scope == feedScope }
                assertNull(feedEmission.summary)
                for (terminal in
                    listOf(
                        InboxBatchDismissScopeKey(filter = InboxFilter.ARCHIVED),
                        InboxBatchDismissScopeKey(filter = InboxFilter.FINISHED),
                    )) {
                    scopeFlow.value = terminal
                    val terminalEmission =
                        streams.inboxBatchDismissSummary(scopeFlow).first { it.scope == terminal }
                    assertEquals(InboxBatchDismissSummary(), terminalEmission.summary)
                }
                assertEquals(1, spyDao.unreadSummaryCalls.get())
                assertEquals(1, spyDao.tagSummaryCalls.get())
                assertEquals(0, spyDao.starredSummaryCalls.get())

                // Mutating entry_state invalidates the cache immediately.
                scopeFlow.value = unscoped
                val stateBefore = realDao.getEntryStateById("e-fresh")!!
                realDao.upsertEntryState(stateBefore.copy(inboxState = "dismissed"))
                val afterDismiss =
                    streams.inboxBatchDismissSummary(scopeFlow).first {
                        it.scope == unscoped && it.summary?.dismissibleCount == 1
                    }
                assertEquals(1, afterDismiss.summary?.dismissibleCount)
                assertEquals(2, spyDao.unreadSummaryCalls.get())

                // Toggling feed_sources.showInInbox (changes feedsStamp, NOT ArchiveRevisionStamp)
                // ALSO invalidates the cache!
                val feedSource = realDao.getFeedSourceById(FEED_A)!!
                realDao.upsertFeedSource(feedSource.copy(showInInbox = false))
                val afterHideFeed =
                    streams.inboxBatchDismissSummary(scopeFlow).first {
                        it.scope == unscoped && it.summary?.dismissibleCount == 0
                    }
                assertEquals(0, afterHideFeed.summary?.dismissibleCount)
                assertEquals(3, spyDao.unreadSummaryCalls.get())
            } finally {
                env.close()
            }
        }

    @Test
    fun `InboxDestinationController merges async summary with optimistic overlays, skips summary on loadMore, and reads cache synchronously on revisit`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                TestRocheEnv(
                    tempDir,
                    "controller_async_summary.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            var vm1: MainViewModel? = null
            var vm2: MainViewModel? = null
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedFeed(dao, FEED_A, "Feed A", "https://a.example.com/rss.xml")
                val now = Instant.now()
                val tenDaysIso = formatUtcMillisIso(now.minus(10, ChronoUnit.DAYS))
                repeat(DEFAULT_INBOX_PAGE_SIZE + 15) { idx ->
                    val ts = formatUtcMillisIso(now.minus(idx.toLong() + 1L, ChronoUnit.MINUTES))
                    seedEntry(
                        dao = dao,
                        id = "item-${idx.toString().padStart(3, '0')}",
                        feedId = FEED_A,
                        publishedAt = if (idx < 10) tenDaysIso else ts,
                    )
                }

                val firstVm =
                    MainViewModel(
                            repository = env.repository,
                            settingsRepository = env.settings,
                            savedStateHandle = SavedStateHandle(),
                        )
                        .also { vm1 = it }
                val inboxJob = collectInBackground(firstVm.inboxState)

                val loaded =
                    firstVm.inboxState.first {
                        !it.isInitialLoading &&
                            it.visibleEntries.size == DEFAULT_INBOX_PAGE_SIZE &&
                            it.batchDismissSummary?.dismissibleCount == DEFAULT_INBOX_PAGE_SIZE + 15
                    }
                assertTrue(loaded.hasMore)
                assertEquals(10, loaded.batchDismissSummary?.olderThan7DaysCount)
                assertFalse(isInboxBatchDismissSummaryPending(loaded, null, null))

                val summaryLoadsBeforePaginate =
                    env.repository.domainStreams.inboxBatchDismissSummaryLoadCount.get()
                firstVm.dispatch(MainAction.LoadMoreInbox)
                val paginated =
                    firstVm.inboxState.first {
                        it.visibleEntries.size == DEFAULT_INBOX_PAGE_SIZE + 15 && !it.isLoadingMore
                    }
                assertFalse(paginated.hasMore)
                assertEquals(
                    DEFAULT_INBOX_PAGE_SIZE + 15,
                    paginated.batchDismissSummary?.dismissibleCount,
                )
                // Pagination limit increase must NOT re-run the DB-wide summary query.
                assertEquals(
                    summaryLoadsBeforePaginate,
                    env.repository.domainStreams.inboxBatchDismissSummaryLoadCount.get(),
                )

                // Optimistic triage adjusts the async summary immediately and settles cleanly.
                val firstEntry = paginated.visibleEntries.first()
                firstVm.dispatch(MainAction.ToggleArchive(firstEntry))
                val afterDismiss =
                    firstVm.inboxState.first {
                        it.visibleEntries.size == DEFAULT_INBOX_PAGE_SIZE + 14 &&
                            it.batchDismissSummary?.dismissibleCount == DEFAULT_INBOX_PAGE_SIZE + 14
                    }
                assertEquals(
                    DEFAULT_INBOX_PAGE_SIZE + 14,
                    afterDismiss.batchDismissSummary?.dismissibleCount,
                )

                // Optimistic star on STARRED filter merges cleanly with async starred summary.
                val starTarget = afterDismiss.visibleEntries.first()
                firstVm.dispatch(MainAction.ToggleStar(starTarget.id))
                firstVm.dispatch(MainAction.SelectFilter(InboxFilter.STARRED))
                val starredLoaded =
                    firstVm.inboxState.first {
                        it.activeFilter == InboxFilter.STARRED &&
                            it.visibleEntries.any { e -> e.id == starTarget.id } &&
                            it.batchDismissSummary?.dismissibleCount == 1
                    }
                assertEquals(1, starredLoaded.batchDismissSummary?.dismissibleCount)

                // Switch back to UNREAD at the same DB stamp -> cached summary hits with 0 DB runs
                // and a fresh controller sharing DomainStreams reads the summary synchronously via
                // snapshotNow() before collecting!
                firstVm.dispatch(MainAction.SelectFilter(InboxFilter.UNREAD))
                firstVm.inboxState.first {
                    it.activeFilter == InboxFilter.UNREAD &&
                        it.batchDismissSummary?.dismissibleCount == DEFAULT_INBOX_PAGE_SIZE + 14
                }
                inboxJob.cancel()

                val revisitVm =
                    MainViewModel(
                            repository = env.repository,
                            settingsRepository = env.settings,
                            savedStateHandle = SavedStateHandle(),
                        )
                        .also { vm2 = it }
                assertFalse(revisitVm.inboxState.value.isInitialLoading)
                assertEquals(
                    DEFAULT_INBOX_PAGE_SIZE + 14,
                    revisitVm.inboxState.value.batchDismissSummary?.dismissibleCount,
                )
            } finally {
                vm1?.playerController?.releaseController()
                vm1?.let {
                    runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                }
                vm2?.playerController?.releaseController()
                vm2?.let {
                    runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `isInboxBatchDismissSummaryPending guards only paginated scopes awaiting exact DB summary`() {
        val loadedSummary = InboxBatchDismissSummary(dismissibleCount = 500)
        assertTrue(
            isInboxBatchDismissSummaryPending(
                state = InboxUiState(isInitialLoading = false, hasMore = true),
                selectedFeedId = null,
                selectedTag = null,
            )
        )
        assertTrue(
            isInboxBatchDismissSummaryPending(
                state =
                    InboxUiState(isInitialLoading = false, hasMore = true, selectedTag = "rust"),
                selectedFeedId = null,
                selectedTag = "rust",
            )
        )
        assertFalse(
            isInboxBatchDismissSummaryPending(
                state =
                    InboxUiState(
                        isInitialLoading = false,
                        hasMore = true,
                        batchDismissSummary = loadedSummary,
                    ),
                selectedFeedId = null,
                selectedTag = null,
            )
        )
        assertFalse(
            isInboxBatchDismissSummaryPending(
                state = InboxUiState(isInitialLoading = false, hasMore = false),
                selectedFeedId = null,
                selectedTag = null,
            )
        )
        assertFalse(
            isInboxBatchDismissSummaryPending(
                state =
                    InboxUiState(
                        isInitialLoading = false,
                        hasMore = true,
                        activeFilter = InboxFilter.ARCHIVED,
                    ),
                selectedFeedId = null,
                selectedTag = null,
            )
        )
        assertFalse(
            isInboxBatchDismissSummaryPending(
                state =
                    InboxUiState(
                        isInitialLoading = false,
                        hasMore = true,
                        activeFilter = InboxFilter.FINISHED,
                    ),
                selectedFeedId = null,
                selectedTag = null,
            )
        )
        assertFalse(
            isInboxBatchDismissSummaryPending(
                state = InboxUiState(isInitialLoading = false, hasMore = true),
                selectedFeedId = FEED_A,
                selectedTag = null,
            )
        )
    }

    @Test
    fun `unloaded window emission does not stall on gated summary and merges when summary completes`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "gated_summary_controller.db",
                    prefsFileName = "gated_summary_controller.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            var vm: MainViewModel? = null
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                seedFeed(realDao, FEED_A, "Feed A", "https://a.example.com/rss.xml")
                val ts = "2026-12-01T10:00:00Z"
                repeat(DEFAULT_INBOX_PAGE_SIZE + 5) { idx ->
                    seedEntry(realDao, "g-$idx", FEED_A, ts)
                }

                val firstGate = CompletableDeferred<Unit>()
                val secondGate = CompletableDeferred<Unit>()
                val gatedSpyDao =
                    SpyBatchDismissRocheDao(
                        realDao,
                        unreadSummaryGates = listOf(firstGate, secondGate),
                    )
                val gatedStreams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = gatedSpyDao,
                    )
                val gatedRepo = env.repositoryWithStreams(gatedStreams)
                val model =
                    MainViewModel(
                            repository = gatedRepo,
                            settingsRepository = env.settings,
                            savedStateHandle = SavedStateHandle(),
                        )
                        .also { vm = it }
                val inboxJob = collectInBackground(model.inboxState)

                // Window renders immediately BEFORE the DB-wide summary completes!
                val renderedFirst =
                    model.inboxState.first {
                        !it.isInitialLoading && it.visibleEntries.size == DEFAULT_INBOX_PAGE_SIZE
                    }
                assertTrue(renderedFirst.hasMore)
                assertNull(renderedFirst.batchDismissSummary)
                assertTrue(renderedFirst.isBatchDismissSummaryPending)
                assertTrue(isInboxBatchDismissSummaryPending(renderedFirst, null, null))

                // Releasing the gate merges the exact DB-wide summary seamlessly.
                firstGate.complete(Unit)
                val withSummary =
                    model.inboxState.first {
                        !it.isBatchDismissSummaryPending &&
                            it.batchDismissSummary?.dismissibleCount == DEFAULT_INBOX_PAGE_SIZE + 5
                    }
                assertFalse(isInboxBatchDismissSummaryPending(withSummary, null, null))
                assertEquals(
                    DEFAULT_INBOX_PAGE_SIZE + 5,
                    withSummary.batchDismissSummary?.dismissibleCount,
                )

                // Advancing DB while the next summary is gated renders the updated window
                // immediately and clears the stale summary until the new revision's summary lands.
                val state0 = realDao.getEntryStateById("g-0")!!
                realDao.upsertEntryState(state0.copy(inboxState = "dismissed"))
                val afterDbAdvanceWindow =
                    model.inboxState.first {
                        it.visibleEntries.none { e -> e.id == "g-0" } &&
                            it.batchDismissSummary == null
                    }
                assertTrue(afterDbAdvanceWindow.hasMore)
                assertTrue(afterDbAdvanceWindow.isBatchDismissSummaryPending)
                assertTrue(isInboxBatchDismissSummaryPending(afterDbAdvanceWindow, null, null))

                secondGate.complete(Unit)
                val settledAfterAdvance =
                    model.inboxState.first {
                        !it.isBatchDismissSummaryPending &&
                            it.batchDismissSummary?.dismissibleCount == DEFAULT_INBOX_PAGE_SIZE + 4
                    }
                assertFalse(isInboxBatchDismissSummaryPending(settledAfterAdvance, null, null))

                inboxJob.cancel()
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `FEED_STATS and FEED_STATS_BY_IDS preserve stateless liveness parity and use streaming GROUP BY without TEMP B-TREE`() =
        runTest {
            val dbFile = File(tempDir, "feed_stats_parity_and_plan.db")
            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                val dao = db.dao()
                seedFeedStatsParityFixture(dao)

                val allById = dao.getFeedStats().associateBy { it.id }
                val feedA = allById[FEED_A]
                val feedB = allById[FEED_B]
                assertNotNull(feedA)
                assertNotNull(feedB)

                // FEED_A live primary entries:
                // 1. a-unread (unread) -> unread +1, entry +1
                // 2. a-ec-only (NO entry_state, live via entry_content) -> unread +1, entry +1
                // 3. a-want-only (NO entry_state, NO entry_content, live via want) -> unread +1,
                //    entry +1
                // 4. a-read-non-want (inboxState='none', readAt!=null, live via ec) -> archived,
                //    entry +1
                // 5. a-read-want (inboxState='none', readAt!=null, in want, live via ec) ->
                //    unread +1, entry +1
                // 6. a-consumed (consumed log) -> consumed +1, entry +1
                // 7. a-prop-d (linked to b-dismissed) -> archived via _prop_d, entry +1
                // 8. a-orig (shadowed by newer rebroadcast a-reb) -> shadowed via _reb_sh,
                //    entry +1
                // 9. a-reb (unread rebroadcast) -> unread +1, entry +1
                // Excluded: a-orphan (no entry_state, no entry_content, no want/list)
                assertEquals(9, feedA!!.entryCount)
                assertEquals(5, feedA.unreadCount)
                assertEquals(1, feedA.consumedCount)
                assertEquals("2026-12-10T00:00:00.000Z", feedA.latestEntryAt)

                // FEED_B live primary entries:
                // 1. b-dismissed (dismissed) -> entry +1
                // 2. b-prop-c (linked to a-consumed) -> consumed +1 via _prop_c, entry +1
                // Multi-feed entry a-ec-only was added earlier to FEED_A, so attributed to FEED_A.
                assertEquals(2, feedB!!.entryCount)
                assertEquals(0, feedB.unreadCount)
                assertEquals(1, feedB.consumedCount)

                assertEquals(
                    allById,
                    dao.getFeedStatsByIds(listOf(FEED_A, FEED_B)).associateBy { it.id },
                )
                assertEquals(
                    mapOf(FEED_A to feedA),
                    dao.getFeedStatsByIds(listOf(FEED_A)).associateBy { it.id },
                )
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }

            ConfiguredBundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
                assertStreamingFeedStatsPlan(conn, FEED_STATS_SQL, "FEED_STATS_SQL")
                assertStreamingFeedStatsPlan(
                    conn,
                    FEED_STATS_BY_IDS_SQL.replace(":feedIds", "'$FEED_A', '$FEED_B'"),
                    "FEED_STATS_BY_IDS_SQL",
                )
            }
        }

    private fun assertStreamingFeedStatsPlan(
        conn: SQLiteConnection,
        sql: String,
        label: String,
    ) {
        val plan =
            conn.prepare("EXPLAIN QUERY PLAN $sql").use { stmt ->
                buildList {
                    while (stmt.step()) {
                        add(stmt.getText(3))
                    }
                }
            }
        assertFalse(
            plan.any { "USE TEMP B-TREE FOR GROUP BY" in it },
            "Expected zero TEMP B-TREE GROUP BY in $label: $plan",
        )
        assertFalse(
            plan.any { "SCAN entries" in it || "SCAN entry_state" in it },
            "Expected zero full scans of entries/entry_state in $label: $plan",
        )
        assertTrue(
            plan.any { "index_collection_entries_entryId_addedAt_collectionId" in it },
            "Expected primary-feed attribution index in $label: $plan",
        )
    }

    private suspend fun seedFeedStatsParityFixture(dao: RocheDao) {
        seedFeed(dao, FEED_A, "Feed A", "https://a.example.com/rss.xml")
        seedFeed(dao, FEED_B, "Feed B", "https://b.example.com/rss.xml")
        dao.insertEntryIgnore(
            EntryEntity(
                id = WANT_TO_READ_COLLECTION_ID,
                kind = "collection",
                title = "Want",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                hlc = TEST_HLC,
            )
        )
        dao.upsertCollectionSpec(
            CollectionSpecEntity(collectionId = WANT_TO_READ_COLLECTION_ID, role = "want")
        )

        // 1. Standard unread
        seedEntry(dao, "a-unread", FEED_A, "2026-12-01T00:00:00Z")

        // 2. Stateless entry_content-only item (NO entry_state row), also in FEED_B later
        dao.upsertEntry(
            EntryEntity(
                id = "a-ec-only",
                kind = "article",
                title = "Content Only",
                url = "https://a.example.com/ec",
                publishedAt = "2026-12-02T00:00:00Z",
                createdAt = "2026-12-02T00:00:00Z",
                updatedAt = "2026-12-02T00:00:00Z",
                hlc = TEST_HLC,
            )
        )
        dao.upsertEntryContent(EntryContentEntity(entryId = "a-ec-only", contentType = "article"))
        addCteTestToCollection(dao, FEED_A, "a-ec-only", "2026-12-02T00:00:00Z")
        addCteTestToCollection(dao, FEED_B, "a-ec-only", "2026-12-02T01:00:00Z")

        // 3. Stateless want-only item (NO entry_state, NO entry_content)
        dao.upsertEntry(
            EntryEntity(
                id = "a-want-only",
                kind = "article",
                title = "Want Only",
                url = "https://a.example.com/want",
                publishedAt = "2026-12-03T00:00:00Z",
                createdAt = "2026-12-03T00:00:00Z",
                updatedAt = "2026-12-03T00:00:00Z",
                hlc = TEST_HLC,
            )
        )
        addCteTestToCollection(dao, FEED_A, "a-want-only", "2026-12-03T00:00:00Z")
        addCteTestToCollection(
            dao,
            WANT_TO_READ_COLLECTION_ID,
            "a-want-only",
            "2026-12-03T00:00:00Z",
        )

        // 4. Non-live orphan (NO entry_state, NO entry_content, NO want/list) -> excluded
        dao.upsertEntry(
            EntryEntity(
                id = "a-orphan",
                kind = "article",
                title = "Orphan",
                url = "https://a.example.com/orphan",
                publishedAt = "2026-12-12T00:00:00Z",
                createdAt = "2026-12-12T00:00:00Z",
                updatedAt = "2026-12-12T00:00:00Z",
                hlc = TEST_HLC,
            )
        )
        addCteTestToCollection(dao, FEED_A, "a-orphan", "2026-12-12T00:00:00Z")

        // 5. inboxState='none' + readAt!=null, NOT in want -> archived (not unread)
        seedEntry(dao, "a-read-non-want", FEED_A, "2026-12-04T00:00:00Z")
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "a-read-non-want",
                inboxState = "none",
                readAt = "2026-12-04T05:00:00Z",
                updatedAt = "2026-12-04T05:00:00Z",
                hlc = TEST_HLC,
            )
        )

        // 6. inboxState='none' + readAt!=null, IN want -> unread
        seedEntry(dao, "a-read-want", FEED_A, "2026-12-05T00:00:00Z")
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "a-read-want",
                inboxState = "none",
                readAt = "2026-12-05T05:00:00Z",
                updatedAt = "2026-12-05T05:00:00Z",
                hlc = TEST_HLC,
            )
        )
        addCteTestToCollection(
            dao,
            WANT_TO_READ_COLLECTION_ID,
            "a-read-want",
            "2026-12-05T05:00:00Z",
        )

        // 7. Consumed item + linked sibling in FEED_B (propagated consumed)
        seedEntry(dao, "a-consumed", FEED_A, "2026-12-06T00:00:00Z")
        addCteTestLog(dao, "cl-a-consumed", "a-consumed", "consumed", "2026-12-06T02:00:00Z")
        seedEntry(dao, "b-prop-c", FEED_B, "2026-12-06T00:00:00Z")
        linkCteTestSim(dao, "a-consumed", "b-prop-c")

        // 8. Propagated dismissed via linked sibling b-dismissed
        seedEntry(dao, "a-prop-d", FEED_A, "2026-12-07T00:00:00Z")
        seedEntry(dao, "b-dismissed", FEED_B, "2026-12-07T00:00:00Z")
        setCteTestState(dao, "b-dismissed", inboxState = "dismissed")
        linkCteTestSim(dao, "a-prop-d", "b-dismissed")

        // 9. Rebroadcast shadow: a-orig shadowed by newer a-reb
        seedEntry(dao, "a-orig", FEED_A, "2026-12-08T00:00:00Z")
        seedEntry(dao, "a-reb", FEED_A, "2026-12-10T00:00:00Z")
        linkCteTestReb(dao, "a-orig", "a-reb", hasUpdates = false)
    }

    private suspend fun seedFeed(dao: RocheDao, id: String, title: String, url: String) {
        dao.upsertFeed(FeedRow(id = id, title = title, url = url, showInInbox = true))
    }

    private suspend fun seedEntry(
        dao: RocheDao,
        id: String,
        feedId: String,
        publishedAt: String,
    ) {
        seedCteTestEntry(dao, id, feedId, kind = "article", publishedAt = publishedAt)
    }

    private companion object {
        private const val FEED_A = "feed-a"
        private const val FEED_B = "feed-b"
        private const val TEST_HLC = "001796000001000-0000-peer"
    }
}

internal class OnDiskWalTestEnv(
    tempDir: File,
    dbFileName: String,
    prefsFileName: String,
    val dispatchers: RocheDispatchers = RocheDispatchers.Default,
) {
    private val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val dbFile: File = File(tempDir, dbFileName)
    val database: RocheDatabase =
        Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
            .setDriver(ConfiguredBundledSQLiteDriver())
            .setQueryCoroutineContext(roomScope.coroutineContext)
            .addCallback(RocheDatabase.schemaCallback())
            .build()
    val settings: SettingsRepository =
        SettingsRepository(
            PreferenceDataStoreFactory.create(
                scope = dataStoreScope,
                produceFile = { File(tempDir, prefsFileName) },
            )
        )
    val repository: RocheRepository =
        mockRepository(
            database = database,
            settings = settings,
            transport = { HttpResponse(statusCode = 200, body = "{}") },
            dispatchers = dispatchers,
        )

    init {
        runBlocking { settings.prewarm() }
    }

    fun repositoryWithStreams(streams: DomainStreams): RocheRepository =
        RocheRepository(
            sync = repository.sync,
            catalog = repository.catalog,
            domainStreams = streams,
            inbox = repository.inbox,
            feeds = repository.feeds,
            boards = repository.boards,
            audioQueue = repository.audioQueue,
            simulcast = repository.simulcast,
            rebroadcast = repository.rebroadcast,
            dispatchers = dispatchers,
        )

    fun close() {
        runBlocking { dataStoreScope.coroutineContext[Job]?.cancelAndJoin() }
        runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
        database.close()
    }
}

internal class SpyBatchDismissRocheDao(
    private val delegate: RocheDao,
    private val unreadSummaryGates: List<CompletableDeferred<Unit>> = emptyList(),
    private val starredSummaryGates: List<CompletableDeferred<Unit>> = emptyList(),
    private val tagSummaryGates: List<CompletableDeferred<Unit>> = emptyList(),
) : RocheDao by delegate {
    val unreadSummaryCalls = AtomicInteger(0)
    val starredSummaryCalls = AtomicInteger(0)
    val tagSummaryCalls = AtomicInteger(0)

    override suspend fun getVisibleUnreadBatchDismissSummary(
        formatMode: String,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow {
        val callIndex = unreadSummaryCalls.getAndIncrement()
        unreadSummaryGates.getOrNull(callIndex)?.await()
        return delegate.getVisibleUnreadBatchDismissSummary(
            formatMode = formatMode,
            cutoff7dIso = cutoff7dIso,
            cutoff30dIso = cutoff30dIso,
        )
    }

    override suspend fun getVisibleStarredBatchDismissSummary(
        formatMode: String,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow {
        val callIndex = starredSummaryCalls.getAndIncrement()
        starredSummaryGates.getOrNull(callIndex)?.await()
        return delegate.getVisibleStarredBatchDismissSummary(
            formatMode = formatMode,
            cutoff7dIso = cutoff7dIso,
            cutoff30dIso = cutoff30dIso,
        )
    }

    override suspend fun getTagScopedBatchDismissSummary(
        tagName: String,
        starredOnly: Boolean,
        formatMode: String,
        cutoff7dIso: String,
        cutoff30dIso: String,
    ): BatchDismissSummaryRow {
        val callIndex = tagSummaryCalls.getAndIncrement()
        tagSummaryGates.getOrNull(callIndex)?.await()
        return delegate.getTagScopedBatchDismissSummary(
            tagName = tagName,
            starredOnly = starredOnly,
            formatMode = formatMode,
            cutoff7dIso = cutoff7dIso,
            cutoff30dIso = cutoff30dIso,
        )
    }
}
