package com.grayvines.roche.data

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.local.BatchDismissSummaryRow
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.IdUnreadCountRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.model.AppTab
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.ui.inbox.InboxDestinationController
import com.grayvines.roche.ui.inbox.InboxFeedsFeatureModel
import com.grayvines.roche.ui.inbox.buildFeedAffinityMap
import com.grayvines.roche.ui.shell.DestinationUiEnv
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.RocheNavKey
import com.grayvines.roche.ui.shell.TransientUiState
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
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
class InboxPrewarmAndSummarySequencingTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `prewarmDefaultInbox makes Inbox open instant with zero duplicate SQL load and invalidates on DB write`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                TestRocheEnv(
                    tempDir,
                    "prewarm_inbox_instant.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            var vm: MainViewModel? = null
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                seedCteTestEntry(dao, "p-1", FEED_A, "article", "2026-12-10T10:00:00Z")
                seedCteTestEntry(dao, "p-2", FEED_A, "article", "2026-12-11T10:00:00Z")

                env.repository.prewarmColdStart()
                assertEquals(0, env.repository.domainStreams.inboxLoadCount.get())

                env.repository.prewarmDefaultInbox()
                assertNotNull(env.repository.domainStreams.latestInboxEmission)
                assertEquals(0, env.repository.domainStreams.inboxLoadCount.get())

                // Opening Inbox immediately renders prewarmed items on Frame 1 via snapshotNow()!
                val model =
                    MainViewModel(
                            repository = env.repository,
                            settingsRepository = env.settings,
                            savedStateHandle = SavedStateHandle(),
                        )
                        .also { vm = it }
                assertFalse(model.inboxState.value.isInitialLoading)
                assertEquals(2, model.inboxState.value.visibleEntries.size)

                // Subscribing at the same DB stamp reuses prewarmed emission with 0 extra window
                // loads.
                val inboxJob = collectInBackground(model.inboxState)
                val settled =
                    model.inboxState.first {
                        !it.isInitialLoading &&
                            it.visibleEntries.size == 2 &&
                            it.batchDismissSummary?.dismissibleCount == 2
                    }
                assertEquals(2, settled.visibleEntries.size)
                assertEquals(0, env.repository.domainStreams.inboxLoadCount.get())

                // DB mutation invalidates prewarmed emission and triggers a fresh window load.
                val state1 = dao.getEntryStateById("p-1")!!
                dao.upsertEntryState(state1.copy(inboxState = "dismissed"))
                val afterWrite =
                    model.inboxState.first {
                        it.visibleEntries.size == 1 && it.batchDismissSummary?.dismissibleCount == 1
                    }
                assertEquals(listOf("p-2"), afterWrite.visibleEntries.map { it.id })
                assertEquals(1, env.repository.domainStreams.inboxLoadCount.get())

                inboxJob.cancel()
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `summarySnapshotFlow waits until active Inbox window finishes loading before starting batch dismiss scan`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "summary_sequencing.db",
                    prefsFileName = "summary_sequencing.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            var vm: MainViewModel? = null
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                seedCteTestEntry(realDao, "s-1", FEED_A, "article", "2026-12-10T10:00:00Z")
                seedCteTestEntry(realDao, "s-2", FEED_A, "article", "2026-12-11T10:00:00Z")

                val windowStarted = CompletableDeferred<Unit>()
                val releaseWindow = CompletableDeferred<Unit>()
                val spyDao = SequencingSpyDao(realDao, windowStarted, releaseWindow)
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

                // Wait until the Inbox window query is actively in flight.
                windowStarted.await()
                // Summary scan MUST NOT have started while the Inbox window is still loading!
                assertEquals(0, spyDao.summaryCalls.get())

                // Release window -> window renders AND summary executes sequentially afterwards.
                releaseWindow.complete(Unit)
                val settled =
                    model.inboxState.first {
                        !it.isInitialLoading &&
                            it.visibleEntries.size == 2 &&
                            it.batchDismissSummary?.dismissibleCount == 2
                    }
                assertEquals(2, settled.visibleEntries.size)
                assertEquals(1, spyDao.summaryCalls.get())
                assertTrue(spyDao.summaryStartedAfterWindowFinished)

                inboxJob.cancel()
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `LightweightInboxMetadataCache reuses feeds across triage writes and reuses feeds and tags across scope switches`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val env = TestRocheEnv(tempDir, "metadata_cache.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                realDao.upsertTag(TagRow("tag-1", "Systems"))
                seedCteTestEntry(realDao, "m-1", FEED_A, "article", "2026-12-10T10:00:00Z")
                seedCteTestEntry(realDao, "m-2", FEED_A, "article", "2026-12-11T10:00:00Z")
                realDao.insertItemTag(ItemTagRow("m-1", "tag-1"))

                val spyDao = MetadataCountingSpyDao(realDao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )
                val queryFlow = MutableStateFlow(InboxWindowQuery(filter = InboxFilter.UNREAD))
                val first = streams.inboxStamped(queryFlow).first()
                assertEquals(2, first.data.visibleEntries.size)
                assertEquals(1, spyDao.getAllFeedsCalls.get())
                assertEquals(1, spyDao.getTagUnreadCountsCalls.get())

                // Switch filter at same stamp -> both feeds AND tag unread counts hit cache!
                queryFlow.value = InboxWindowQuery(filter = InboxFilter.ALL)
                streams.inboxStamped(queryFlow).first { it.query.filter == InboxFilter.ALL }
                assertEquals(1, spyDao.getAllFeedsCalls.get())
                assertEquals(1, spyDao.getTagUnreadCountsCalls.get())

                // Mutate entry_state (triage) -> feedsStamp/entriesStamp unchanged so getAllFeeds
                // STILL hits cache (1 call total), while tag unread counts refreshes (2 calls)!
                val st = realDao.getEntryStateById("m-1")!!
                realDao.upsertEntryState(st.copy(inboxState = "dismissed"))
                queryFlow.value = InboxWindowQuery(filter = InboxFilter.UNREAD)
                val afterDismiss =
                    streams.inboxStamped(queryFlow).first {
                        it.query.filter == InboxFilter.UNREAD && it.data.visibleEntries.size == 1
                    }
                assertEquals(0, afterDismiss.data.tags.first { it.id == "tag-1" }.unreadCount)
                assertEquals(1, spyDao.getAllFeedsCalls.get())
                assertEquals(2, spyDao.getTagUnreadCountsCalls.get())
            } finally {
                env.close()
            }
        }

    @Test
    fun `reopening Inbox on scoped feed after unsubscribe does not leak prior global summary scan`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                TestRocheEnv(
                    tempDir,
                    "settled_window_non_leak.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                seedCteTestEntry(realDao, "l-1", FEED_A, "article", "2026-12-10T10:00:00Z")

                val spyDao = SpyBatchDismissRocheDao(realDao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )
                val repo =
                    RocheRepository(
                        sync = env.repository.sync,
                        catalog = env.repository.catalog,
                        domainStreams = streams,
                        inbox = env.repository.inbox,
                        feeds = env.repository.feeds,
                        boards = env.repository.boards,
                        audioQueue = env.repository.audioQueue,
                        simulcast = env.repository.simulcast,
                        rebroadcast = env.repository.rebroadcast,
                        dispatchers = testDispatchers(testDispatcher),
                    )
                val navStack =
                    MutableStateFlow<List<RocheNavKey>>(listOf(RocheNavKey.Tab(AppTab.INBOX)))
                val transient = MutableStateFlow(TransientUiState())
                val feedsFeature =
                    InboxFeedsFeatureModel(
                        scope = controllerScope,
                        inbox = repo.inbox,
                        sync = repo.sync,
                    )
                val uiEnv =
                    DestinationUiEnv(
                        scope = controllerScope,
                        repository = repo,
                        settingsRepository = env.settings,
                        navBackStack = navStack,
                        transientState = transient,
                        inboxFeedsFeature = feedsFeature,
                        stopTimeoutMillis = 0L,
                        computationDispatcher = testDispatcher,
                    )
                val controller = InboxDestinationController(uiEnv)

                // Subscribe on unscoped Inbox -> global unread summary runs once.
                val job1 = collectInBackground(controller.state)
                controller.state.first {
                    !it.isInitialLoading && it.batchDismissSummary?.dismissibleCount == 1
                }
                assertEquals(1, spyDao.unreadSummaryCalls.get())
                job1.cancelAndJoin()

                // Mutate DB while unsubscribed, switch nav to Feed A, then resubscribe -> must NOT
                // trigger a global unread summary scan for the previous unscoped session!
                seedCteTestEntry(realDao, "l-2", FEED_A, "article", "2026-12-11T10:00:00Z")
                navStack.value =
                    listOf(
                        RocheNavKey.Tab(AppTab.INBOX),
                        RocheNavKey.ScopedInbox(feedId = FEED_A, tag = null),
                    )
                val job2 = collectInBackground(controller.state)
                controller.state.first {
                    it.selectedFeedId == FEED_A && it.visibleEntries.size == 2
                }
                assertEquals(1, spyDao.unreadSummaryCalls.get())
                job2.cancelAndJoin()
            } finally {
                runBlocking { controllerScope.coroutineContext[Job]?.cancelAndJoin() }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `stale prewarmDefaultInbox never resurrects dismissed Home items or poisons recentEntries`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                TestRocheEnv(
                    tempDir,
                    "stale_prewarm_no_resurrection.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            var vm: MainViewModel? = null
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                seedCteTestEntry(dao, "g-1", FEED_A, "article", "2026-12-10T10:00:00Z")
                seedCteTestEntry(dao, "g-2", FEED_A, "article", "2026-12-11T10:00:00Z")

                env.repository.prewarmColdStart()
                env.repository.domainStreams.recentEntries.clear()
                env.repository.prewarmDefaultInbox()
                assertNull(
                    env.repository.domainStreams.recentEntries.get("g-1"),
                    "background prewarmDefaultInbox must not write into recentEntries",
                )

                val model =
                    MainViewModel(
                            repository = env.repository,
                            settingsRepository = env.settings,
                            savedStateHandle = SavedStateHandle(),
                        )
                        .also { vm = it }
                val homeJob = collectInBackground(model.homeState)
                model.homeState.first { !it.isInitialLoading && it.inboxUnreadCount == 2 }

                // Dismiss g-1 while on Home -> Home commits S2 -> stale S1 Inbox prewarm is
                // invalidated so Frame 1 on Inbox never resurrects g-1!
                val st1 = dao.getEntryStateById("g-1")!!
                dao.upsertEntryState(st1.copy(inboxState = "dismissed"))
                model.homeState.first { it.inboxUnreadCount == 1 }
                assertNull(env.repository.domainStreams.latestInboxEmission)
                assertTrue(model.inboxState.value.isInitialLoading)
                assertTrue(model.inboxState.value.visibleEntries.isEmpty())

                val inboxJob = collectInBackground(model.inboxState)
                val settled = model.inboxState.first { !it.isInitialLoading }
                assertEquals(listOf("g-2"), settled.visibleEntries.map { it.id })
                inboxJob.cancel()
                homeJob.cancel()
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `multi-page pull stamp skew resolves pending summary and Feed Affinity overlays stats asynchronously`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                OnDiskWalTestEnv(
                    tempDir = tempDir,
                    dbFileName = "stamp_skew_and_affinity.db",
                    prefsFileName = "stamp_skew_and_affinity.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            var vm: MainViewModel? = null
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                // Seed 6 consumed + 1 unread so Feed Affinity crosses WARM/HIGH threshold.
                repeat(6) { idx ->
                    val id = "aff-c-$idx"
                    seedCteTestEntry(
                        realDao,
                        id,
                        FEED_A,
                        "article",
                        "2026-12-0${idx + 1}T10:00:00Z",
                    )
                    addCteTestLog(
                        realDao,
                        "cl-aff-$idx",
                        id,
                        "consumed",
                        "2026-12-0${idx + 1}T12:00:00Z",
                    )
                }
                seedCteTestEntry(realDao, "aff-u-1", FEED_A, "article", "2026-12-10T10:00:00Z")

                val beforeLoadCount = AtomicInteger(0)
                val spyDao = FrozenStampSpyDao(realDao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        beforeDomainLoad = {
                            if (beforeLoadCount.incrementAndGet() == 2) {
                                seedCteTestEntry(
                                    realDao,
                                    "aff-u-2-skew",
                                    FEED_A,
                                    "article",
                                    "2026-12-11T10:00:00Z",
                                )
                            }
                        },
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

                // Window loads at S1 while DB advances to S2 before summary reads live S2 ->
                // summary MUST resolve (not stay stuck pending) AND Feed Affinity stats overlay!
                val settled =
                    model.inboxState.first { state ->
                        !state.isInitialLoading &&
                            !state.isBatchDismissSummaryPending &&
                            state.batchDismissSummary?.dismissibleCount == 2 &&
                            state.feeds.any { it.id == FEED_A && it.consumedCount == 6 }
                    }
                assertEquals(2, settled.batchDismissSummary?.dismissibleCount)
                val affinity = buildFeedAffinityMap(settled.feeds)[FEED_A]
                assertNotNull(affinity)
                assertTrue(affinity!!.hasVisualHint)
                assertEquals(6, affinity.consumedCount)
                assertTrue(affinity.entryCount >= 7)

                inboxJob.cancel()
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `shared throttledStampFlow deduplicates observeRepositoryStamp across concurrent collectors`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val env = TestRocheEnv(tempDir, "shared_stamp_flow.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val realDao = env.database.dao()
                realDao.upsertFeed(
                    FeedRow(FEED_A, "Feed A", "https://a.example/rss", showInInbox = true)
                )
                seedCteTestEntry(realDao, "sh-1", FEED_A, "article", "2026-12-10T10:00:00Z")

                val spyDao = StampObserverCountingSpyDao(realDao)
                val streams =
                    DomainStreams(
                        catalog = env.repository.catalog,
                        syncManager = env.repository.sync,
                        dispatchers = testDispatchers(testDispatcher),
                        dao = spyDao,
                    )
                val homeReady = CompletableDeferred<Unit>()
                val feedsReady = CompletableDeferred<Unit>()
                val inboxReady = CompletableDeferred<Unit>()
                val j1 =
                    launch(testDispatcher) {
                        streams.homeStamped.collect { homeReady.complete(Unit) }
                    }
                val j2 =
                    launch(testDispatcher) {
                        streams.feeds.collect { feedsReady.complete(Unit) }
                    }
                val j3 =
                    launch(testDispatcher) {
                        streams.inboxStamped(MutableStateFlow(InboxWindowQuery())).collect {
                            inboxReady.complete(Unit)
                        }
                    }
                homeReady.await()
                feedsReady.await()
                inboxReady.await()
                assertEquals(1, spyDao.observeStampCalls.get())
                j1.cancelAndJoin()
                j2.cancelAndJoin()
                j3.cancelAndJoin()
            } finally {
                env.close()
            }
        }

    private class FrozenStampSpyDao(private val delegate: RocheDao) : RocheDao by delegate {
        override fun observeRepositoryStamp(): Flow<RepositoryStampRow> = flow {
            emit(delegate.getRepositoryStamp())
            CompletableDeferred<Unit>().await()
        }
    }

    private class StampObserverCountingSpyDao(private val delegate: RocheDao) :
        RocheDao by delegate {
        val observeStampCalls = AtomicInteger(0)

        override fun observeRepositoryStamp(): Flow<RepositoryStampRow> {
            observeStampCalls.incrementAndGet()
            return delegate.observeRepositoryStamp()
        }
    }

    private class SequencingSpyDao(
        private val delegate: RocheDao,
        private val windowStarted: CompletableDeferred<Unit>,
        private val releaseWindow: CompletableDeferred<Unit>,
    ) : RocheDao by delegate {
        @Volatile var windowFinished: Boolean = false
        @Volatile var summaryStartedAfterWindowFinished: Boolean = false
        val summaryCalls = AtomicInteger(0)

        override suspend fun getVisibleUnreadInboxIds(
            formatMode: String,
            limit: Int,
        ): List<String> {
            windowStarted.complete(Unit)
            releaseWindow.await()
            val result = delegate.getVisibleUnreadInboxIds(formatMode, limit)
            windowFinished = true
            return result
        }

        override suspend fun getVisibleUnreadBatchDismissSummary(
            formatMode: String,
            cutoff7dIso: String,
            cutoff30dIso: String,
        ): BatchDismissSummaryRow {
            summaryCalls.incrementAndGet()
            summaryStartedAfterWindowFinished = windowFinished
            return delegate.getVisibleUnreadBatchDismissSummary(
                formatMode = formatMode,
                cutoff7dIso = cutoff7dIso,
                cutoff30dIso = cutoff30dIso,
            )
        }
    }

    private class MetadataCountingSpyDao(private val delegate: RocheDao) : RocheDao by delegate {
        val getAllFeedsCalls = AtomicInteger(0)
        val getTagUnreadCountsCalls = AtomicInteger(0)

        override suspend fun getAllFeeds(): List<FeedRow> {
            getAllFeedsCalls.incrementAndGet()
            return delegate.getAllFeeds()
        }

        override suspend fun getTagUnreadCounts(): List<IdUnreadCountRow> {
            getTagUnreadCountsCalls.incrementAndGet()
            return delegate.getTagUnreadCounts()
        }
    }

    private companion object {
        private const val FEED_A = "feed-a"
    }
}
