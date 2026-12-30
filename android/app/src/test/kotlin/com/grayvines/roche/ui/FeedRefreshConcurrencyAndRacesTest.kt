package com.grayvines.roche.ui

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.PAUSED_FEED_REFRESH_MESSAGE
import com.grayvines.roche.data.RocheRepository
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.loadAllPreviewItemsForTest
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.settings.SettingsRepository
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class FeedRefreshConcurrencyAndRacesTest {
    @TempDir lateinit var tempDir: File

    private val viewModels = mutableListOf<MainViewModel>()
    private val cleanupActions = mutableListOf<() -> Unit>()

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
        cleanupActions.forEach { it() }
        cleanupActions.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun `RefreshFeed runs during active global sync, deduplicates same feedId, exposes refreshingFeedIds, and preserves global sync lock`() =
        runTest {
            val feedStarted = CompletableDeferred<Unit>()
            val releaseFeed = CompletableDeferred<Unit>()
            val secondFeedStarted = CompletableDeferred<Unit>()
            val releaseSecondFeed = CompletableDeferred<Unit>()
            val feed1Calls = AtomicInteger(0)
            val feed2Calls = AtomicInteger(0)

            val (db, settings, repo) =
                createEnvWithTransport("refresh_concurrent.preferences_pb") { req ->
                    when (req.url) {
                        "https://feed1.example/rss.xml" -> {
                            feed1Calls.incrementAndGet()
                            feedStarted.complete(Unit)
                            releaseFeed.await()
                            HttpResponse(statusCode = 200, body = MINIMAL_RSS_FEED_1)
                        }
                        "https://feed2.example/rss.xml" -> {
                            feed2Calls.incrementAndGet()
                            secondFeedStarted.complete(Unit)
                            releaseSecondFeed.await()
                            HttpResponse(statusCode = 200, body = MINIMAL_RSS_FEED_2)
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "")
                        }
                    }
                }
            val dao = db.dao()
            dao.upsertFeed(FeedRow("feed-1", "Feed One", "https://feed1.example/rss.xml"))
            dao.upsertFeed(FeedRow("feed-2", "Feed Two", "https://feed2.example/rss.xml"))

            val vm = createViewModel(repo, settings)
            val feedsJob = collectInBackground(vm.feedsState)
            val inboxJob = collectInBackground(vm.inboxState)

            assertTrue(vm.tryAcquireSyncLock())
            assertTrue(vm.currentTransientState().isSyncing)

            vm.dispatch(MainAction.RefreshFeed("feed-1"))
            feedStarted.await()
            vm.dispatch(MainAction.RefreshFeed("feed-1"))

            vm.dispatch(MainAction.RefreshFeed("feed-2"))
            secondFeedStarted.await()

            val inFlightFeeds =
                vm.feedsState.first { setOf("feed-1", "feed-2") == it.refreshingFeedIds }
            assertEquals(setOf("feed-1", "feed-2"), inFlightFeeds.refreshingFeedIds)
            assertEquals(
                setOf("feed-1", "feed-2"),
                vm.inboxState
                    .first { it.refreshingFeedIds.containsAll(setOf("feed-1", "feed-2")) }
                    .refreshingFeedIds,
            )

            releaseFeed.complete(Unit)
            releaseSecondFeed.complete(Unit)
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }

            assertEquals(1, feed1Calls.get())
            assertEquals(1, feed2Calls.get())
            assertTrue(vm.currentTransientState().isSyncing)

            feedsJob.cancel()
            inboxJob.cancel()
        }

    @Test
    fun `RefreshFeed cleans up refreshingFeedIds after network error and coroutine cancellation`() =
        runTest {
            val attempt = AtomicInteger(0)
            val errStarted = CompletableDeferred<Unit>()
            val releaseErr = CompletableDeferred<Unit>()
            val cancelStarted = CompletableDeferred<Unit>()
            val releaseCancel = CompletableDeferred<Unit>()
            val (db, settings, repo) =
                createEnvWithTransport("refresh_error_cancel.preferences_pb") { req ->
                    if (req.url == "https://err.example/rss.xml") {
                        if (attempt.incrementAndGet() == 1) {
                            errStarted.complete(Unit)
                            releaseErr.await()
                            throw IOException("connection reset")
                        } else {
                            cancelStarted.complete(Unit)
                            releaseCancel.await()
                            throw CancellationException("cancelled mid-fetch")
                        }
                    } else {
                        HttpResponse(statusCode = 404, body = "")
                    }
                }
            db.dao().upsertFeed(FeedRow("feed-err", "Err Feed", "https://err.example/rss.xml"))

            val vm = createViewModel(repo, settings)
            val feedsJob = collectInBackground(vm.feedsState)
            val shellJob = collectInBackground(vm.shellState)

            vm.dispatch(MainAction.RefreshFeed("feed-err"))
            errStarted.await()
            assertEquals(
                setOf("feed-err"),
                vm.feedsState.first { "feed-err" in it.refreshingFeedIds }.refreshingFeedIds,
            )
            releaseErr.complete(Unit)
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }
            assertTrue(
                vm.shellState
                    .first { it.statusBanner?.startsWith("Refresh failed") == true }
                    .statusBanner
                    ?.contains("connection reset") == true
            )

            // Cancellation must also release refreshingFeedIds via finally without getting stuck.
            vm.dispatch(MainAction.RefreshFeed("feed-err"))
            cancelStarted.await()
            assertTrue(
                "feed-err" in
                    vm.feedsState.first { "feed-err" in it.refreshingFeedIds }.refreshingFeedIds
            )
            releaseCancel.complete(Unit)
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }
            assertFalse("feed-err" in vm.currentTransientState().refreshingFeedIds)

            feedsJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `RefreshFeed on a paused feed shows clear resume message without fetching or recording poll error`() =
        runTest {
            val networkCalls = AtomicInteger(0)
            val (db, settings, repo) =
                createEnvWithTransport("refresh_paused.preferences_pb") {
                    networkCalls.incrementAndGet()
                    HttpResponse(statusCode = 500, body = "should not fetch")
                }
            db.dao()
                .upsertFeed(
                    FeedRow(
                        id = "feed-paused",
                        title = "Paused Journal",
                        url = "https://paused.example/rss.xml",
                        isActive = false,
                    )
                )

            val vm = createViewModel(repo, settings)
            val shellJob = collectInBackground(vm.shellState)
            val feedsJob = collectInBackground(vm.feedsState)

            vm.dispatch(MainAction.RefreshFeed("feed-paused"))
            val settled = vm.shellState.first { it.statusBanner == PAUSED_FEED_REFRESH_MESSAGE }
            assertEquals(PAUSED_FEED_REFRESH_MESSAGE, settled.statusBanner)
            assertTrue(
                vm.feedsState.first { it.refreshingFeedIds.isEmpty() }.refreshingFeedIds.isEmpty()
            )
            assertEquals(0, networkCalls.get())
            assertNull(db.dao().getFeedById("feed-paused")?.lastError)

            shellJob.cancel()
            feedsJob.cancel()
        }

    @Test
    fun `RefreshFeed aborted by mid-flight pause discards fetched items and poll errors and reports paused message`() =
        runTest {
            val okStarted = CompletableDeferred<Unit>()
            val releaseOk = CompletableDeferred<Unit>()
            val errStarted = CompletableDeferred<Unit>()
            val releaseErr = CompletableDeferred<Unit>()
            val (db, settings, repo) =
                createEnvWithTransport("refresh_midflight_pause.preferences_pb") { req ->
                    when (req.url) {
                        "https://pause-ok.example/rss.xml" -> {
                            okStarted.complete(Unit)
                            releaseOk.await()
                            HttpResponse(statusCode = 200, body = MINIMAL_RSS_FEED_1)
                        }
                        "https://pause-err.example/rss.xml" -> {
                            errStarted.complete(Unit)
                            releaseErr.await()
                            HttpResponse(statusCode = 503, body = "upstream error")
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "")
                        }
                    }
                }
            val dao = db.dao()
            dao.upsertFeed(FeedRow("feed-ok", "Race Ok", "https://pause-ok.example/rss.xml"))
            dao.upsertFeed(FeedRow("feed-fail", "Race Fail", "https://pause-err.example/rss.xml"))

            val vm = createViewModel(repo, settings)
            val feedsJob = collectInBackground(vm.feedsState)
            val shellJob = collectInBackground(vm.shellState)

            // 1. Mid-flight pause during successful fetch -> discards items & shows paused message.
            vm.dispatch(MainAction.RefreshFeed("feed-ok"))
            okStarted.await()
            dao.updateFeedActiveGraph("feed-ok", isActive = false, markDirty = true, nodeId = "t")
            releaseOk.complete(Unit)
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }
            assertEquals(
                PAUSED_FEED_REFRESH_MESSAGE,
                vm.shellState.first { it.statusBanner == PAUSED_FEED_REFRESH_MESSAGE }.statusBanner,
            )
            assertTrue(dao.loadAllPreviewItemsForTest().isEmpty())
            assertNull(dao.getFeedById("feed-ok")?.lastPolled)

            // 2. Mid-flight pause during failing fetch -> writes NO poll error & shows paused msg.
            vm.dispatch(MainAction.DismissMessages)
            vm.shellState.first { it.statusBanner == null }
            vm.dispatch(MainAction.RefreshFeed("feed-fail"))
            errStarted.await()
            dao.updateFeedActiveGraph("feed-fail", isActive = false, markDirty = true, nodeId = "t")
            releaseErr.complete(Unit)
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }
            assertEquals(
                PAUSED_FEED_REFRESH_MESSAGE,
                vm.shellState.first { it.statusBanner == PAUSED_FEED_REFRESH_MESSAGE }.statusBanner,
            )
            assertNull(dao.getFeedById("feed-fail")?.lastError)

            feedsJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `RefreshFeed aborted by mid-flight unsubscribe or URL edit writes nothing and emits no phantom banner`() =
        runTest {
            val delStarted = CompletableDeferred<Unit>()
            val releaseDel = CompletableDeferred<Unit>()
            val editStarted = CompletableDeferred<Unit>()
            val releaseEdit = CompletableDeferred<Unit>()
            val (db, settings, repo) =
                createEnvWithTransport("refresh_midflight_del_url.preferences_pb") { req ->
                    when (req.url) {
                        "https://delete-race.example/rss.xml" -> {
                            delStarted.complete(Unit)
                            releaseDel.await()
                            HttpResponse(statusCode = 200, body = MINIMAL_RSS_FEED_1)
                        }
                        "https://old-url.example/rss.xml" -> {
                            editStarted.complete(Unit)
                            releaseEdit.await()
                            HttpResponse(statusCode = 502, body = "bad gateway")
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "")
                        }
                    }
                }
            val dao = db.dao()
            dao.upsertFeed(FeedRow("feed-del", "Delete Me", "https://delete-race.example/rss.xml"))
            dao.upsertFeed(FeedRow("feed-edit", "Editable", "https://old-url.example/rss.xml"))

            val vm = createViewModel(repo, settings)
            val feedsJob = collectInBackground(vm.feedsState)
            val shellJob = collectInBackground(vm.shellState)

            // 1. Mid-flight unsubscribe while HTTP 200 fetch is in flight.
            vm.dispatch(MainAction.RefreshFeed("feed-del"))
            delStarted.await()
            vm.dispatch(MainAction.DeleteFeed("feed-del"))
            val unsubBanner =
                vm.shellState.first { it.statusBanner?.startsWith("Unsubscribed") == true }
            releaseDel.complete(Unit)
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }

            assertNull(dao.getFeedById("feed-del"))
            assertTrue(dao.loadAllPreviewItemsForTest().isEmpty())
            assertEquals(unsubBanner.statusBanner, vm.shellState.value.statusBanner)

            // 2. Mid-flight URL edit while old URL fetch is failing with HTTP 502.
            vm.dispatch(MainAction.RefreshFeed("feed-edit"))
            editStarted.await()
            dao.upsertFeed(
                checkNotNull(dao.getFeedById("feed-edit"))
                    .copy(url = "https://new-url.example/rss.xml")
            )
            releaseEdit.complete(Unit)
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }

            val updatedFeed = checkNotNull(dao.getFeedById("feed-edit"))
            assertEquals("https://new-url.example/rss.xml", updatedFeed.url)
            assertNull(updatedFeed.lastError)
            // Must not overwrite previous banner with "Refresh failed" or "Refreshed".
            assertEquals(unsubBanner.statusBanner, vm.shellState.value.statusBanner)

            feedsJob.cancel()
            shellJob.cancel()
        }

    @Test
    fun `RefreshFeed server fallback runs peer-state-only sync and never masks persistent lastError as success`() =
        runTest {
            val peerSyncCalls = AtomicInteger(0)
            val otherFeedPollCalls = AtomicInteger(0)
            val (db, settings, repo) =
                createEnvWithTransport("refresh_server_fallback.preferences_pb") { req ->
                    when (req.url) {
                        "https://broken.example/rss.xml" -> {
                            HttpResponse(statusCode = 502, body = "bad gateway")
                        }
                        "https://other-due.example/rss.xml" -> {
                            otherFeedPollCalls.incrementAndGet()
                            HttpResponse(statusCode = 200, body = MINIMAL_RSS_FEED_2)
                        }
                        "https://100.64.0.12:8080/api/v1/sync/peer" -> {
                            peerSyncCalls.incrementAndGet()
                            HttpResponse(statusCode = 200, body = EMPTY_PEER_SYNC_RESPONSE)
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "")
                        }
                    }
                }
            settings.update {
                it.copy(
                    peerId = "android-peer-1",
                    serverUrl = "https://100.64.0.12:8080",
                    bearerToken = "paired-token",
                )
            }
            val dao = db.dao()
            dao.upsertFeed(FeedRow("feed-broken", "Broken Feed", "https://broken.example/rss.xml"))
            dao.upsertFeed(FeedRow("feed-other", "Other Due", "https://other-due.example/rss.xml"))

            val vm = createViewModel(repo, settings)
            val feedsJob = collectInBackground(vm.feedsState)
            val shellJob = collectInBackground(vm.shellState)

            vm.dispatch(MainAction.RefreshFeed("feed-broken"))
            val banner = vm.shellState.first { it.statusBanner != null }.statusBanner.orEmpty()
            vm.feedsState.first { it.refreshingFeedIds.isEmpty() }

            // Server fallback attempted peer-state-only sync WITHOUT polling unrelated due feeds.
            assertEquals(1, peerSyncCalls.get())
            assertEquals(0, otherFeedPollCalls.get())
            // Because lastError is still present after sync, user sees failure — NOT "Refreshed".
            val brokenFeed = checkNotNull(dao.getFeedById("feed-broken"))
            assertNotNull(brokenFeed.lastError)
            assertTrue(
                banner.startsWith("Refresh failed"),
                "Expected Refresh failed banner, got: $banner",
            )

            feedsJob.cancel()
            shellJob.cancel()
        }

    private fun createViewModel(
        repo: RocheRepository,
        settings: SettingsRepository,
    ): MainViewModel =
        MainViewModel(
                repository = repo,
                settingsRepository = settings,
                savedStateHandle = SavedStateHandle(),
            )
            .also { viewModels.add(it) }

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

    private companion object {
        private val MINIMAL_RSS_FEED_1 = minimalRssXml("Feed One", "feed1.example", "Post One", "1")
        private val MINIMAL_RSS_FEED_2 = minimalRssXml("Feed Two", "feed2.example", "Post Two", "2")
        private const val EMPTY_PEER_SYNC_RESPONSE =
            """{"server_peer_id":"server","sync_seq":1,"server_hlc":"001780000001000-0000-server","sync_timestamp":"2026-06-01T12:00:00Z","active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""

        private fun minimalRssXml(
            feedTitle: String,
            host: String,
            itemTitle: String,
            slug: String,
        ): String =
            """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel>""" +
                "<title>$feedTitle</title><link>https://$host/</link>" +
                "<item><title>$itemTitle</title><link>https://$host/post-$slug</link>" +
                "<pubDate>Mon, 01 Jun 2026 12:00:00 GMT</pubDate></item>" +
                "</channel></rss>"
    }
}
