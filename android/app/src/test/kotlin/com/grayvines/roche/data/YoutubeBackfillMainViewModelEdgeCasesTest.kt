package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.updateFeedIncludeShortsGraph
import com.grayvines.roche.data.local.updateFeedUrlGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class YoutubeBackfillMainViewModelEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `mid-run PeerSync URL edit aborts cleanly without fake exhausted banner or stale cursor`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                TestRocheEnv(
                    tempDir,
                    "yt_vm_abort_peersync.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            val oldFeedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$VM_CHAN_OLD"
            val newFeedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$VM_CHAN_NEW"
            val feedId = deterministicFeedId(oldFeedUrl)
            val dao = env.database.dao()
            dao.upsertFeed(FeedRow(feedId, "Main", oldFeedUrl, null, "youtube"))
            val enteredTransport = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val transport = HttpTransport { req ->
                if (req.url == "https://www.youtube.com/channel/$VM_CHAN_OLD/videos") {
                    enteredTransport.complete(Unit)
                    gate.await()
                    dao.updateFeedUrlGraph(feedId = feedId, newFeedUrl = newFeedUrl)
                    HttpResponse(200, buildSingleVideoChannelHtml("leakedVid01", "Leaked"))
                } else {
                    HttpResponse(404, "not found")
                }
            }
            val viewModel =
                MainViewModel(
                    mockRepository(
                        env.database,
                        env.settings,
                        transport,
                        dispatchers = testDispatchers(testDispatcher),
                    ),
                    env.settings,
                )
            try {
                val inboxJob = launch(testDispatcher) { viewModel.inboxState.collect {} }
                val shellJob = launch(testDispatcher) { viewModel.shellState.collect {} }
                viewModel.inboxState.first { state -> state.feeds.any { it.id == feedId } }

                viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = false))
                enteredTransport.await()
                viewModel.inboxState.first { it.backfillingFeedId == feedId }
                gate.complete(Unit)
                viewModel.inboxState.first { it.backfillingFeedId == null }

                assertTrue(enteredTransport.isCompleted)
                assertEquals(newFeedUrl, dao.getFeedById(feedId)?.url)
                assertNull(viewModel.shellState.value.statusBanner)
                assertNull(viewModel.inboxState.value.feedBackfillCursors[feedId])
                assertTrue(dao.getItemsForFeed(feedId, newFeedUrl).isEmpty())

                inboxJob.cancel()
                shellJob.cancel()
            } finally {
                gate.complete(Unit)
                viewModel.playerController.releaseController()
                runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `BackfillYoutubeFeed without active inbox collector invalidates exhausted and failed cursors after DB edits`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                TestRocheEnv(
                    tempDir,
                    "yt_vm_no_inbox_collector.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            val oldFeedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$VM_CHAN_OLD"
            val newFeedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$VM_CHAN_NEW"
            val feedId = deterministicFeedId(oldFeedUrl)
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(feedId, "Main", oldFeedUrl, null, "youtube", includeShorts = false)
            )
            val failOldChannel = AtomicBoolean(true)
            val transport = HttpTransport { req ->
                when (req.url) {
                    "https://www.youtube.com/channel/$VM_CHAN_OLD/videos" ->
                        if (failOldChannel.get()) {
                            HttpResponse(400, "bad request")
                        } else {
                            HttpResponse(200, buildSingleVideoChannelHtml("oldChanVid1", "Old 1"))
                        }
                    "https://www.youtube.com/channel/$VM_CHAN_NEW/videos" ->
                        HttpResponse(200, buildSingleVideoChannelHtml("newChanVid2", "New 2"))
                    else -> HttpResponse(404, "not found")
                }
            }
            val viewModel =
                MainViewModel(
                    mockRepository(
                        env.database,
                        env.settings,
                        transport,
                        dispatchers = testDispatchers(testDispatcher),
                    ),
                    env.settings,
                )
            try {
                // Intentionally DO NOT collect inboxState (simulates triggering backfill from Feeds
                // tab)
                val shellJob = launch(testDispatcher) { viewModel.shellState.collect {} }
                assertTrue(viewModel.inboxState.value.feeds.isEmpty())

                // 1. Initial-page failure stores feedUrl & includeShorts fingerprint on failed
                // cursor
                viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = false))
                val firstErr =
                    viewModel.shellState.first {
                        it.statusBanner.orEmpty().startsWith("Could not load older videos")
                    }
                assertTrue(
                    firstErr.statusBanner.orEmpty().startsWith("Could not load older videos")
                )
                awaitTransientCondition(testScheduler) {
                    val t = viewModel.currentTransientState()
                    t.backfillingFeedId == null && t.feedBackfillCursors[feedId]?.lastFailed == true
                }

                // 2. PeerSync toggles includeShorts directly in DB -> stale failed cursor is
                // ignored even on silent=true
                failOldChannel.set(false)
                dao.updateFeedIncludeShortsGraph(
                    feedId = feedId,
                    includeShorts = true,
                    markDirty = false,
                )
                viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = true))
                awaitTransientCondition(testScheduler) {
                    val t = viewModel.currentTransientState()
                    t.backfillingFeedId == null && t.feedBackfillCursors[feedId]?.hasMore == false
                }
                assertEquals(1, dao.getItemsForFeed(feedId, oldFeedUrl).size)
                assertTrue(viewModel.inboxState.value.feeds.isEmpty())

                // 3. PeerSync updates feed URL directly in DB -> exhausted cursor for oldFeedUrl is
                // ignored!
                dao.updateFeedUrlGraph(feedId = feedId, newFeedUrl = newFeedUrl)
                viewModel.dispatch(MainAction.BackfillYoutubeFeed(feedId, silent = false))
                val loadedNew =
                    viewModel.shellState.first { it.statusBanner == "Loaded 1 older video" }
                assertEquals("Loaded 1 older video", loadedNew.statusBanner)
                assertTrue(
                    dao.getItemsForFeed(feedId, newFeedUrl).any {
                        it.url == "https://www.youtube.com/watch?v=newChanVid2"
                    }
                )

                shellJob.cancel()
            } finally {
                viewModel.playerController.releaseController()
                runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                env.close()
                Dispatchers.resetMain()
            }
        }
}

private suspend fun awaitTransientCondition(
    testScheduler: kotlinx.coroutines.test.TestCoroutineScheduler,
    condition: () -> Boolean,
) {
    var attempts = 0
    while (!condition()) {
        check(attempts++ < MAX_WAIT_ATTEMPTS) {
            "Timed out waiting for backfill transient state transition"
        }
        withContext(Dispatchers.IO) { delay(WAIT_STEP_MS) }
        testScheduler.advanceUntilIdle()
    }
}

private const val MAX_WAIT_ATTEMPTS = 500
private const val WAIT_STEP_MS = 10L
private const val VM_CHAN_OLD = "UC_VM_OLD_CHANNEL_000001"
private const val VM_CHAN_NEW = "UC_VM_NEW_CHANNEL_000002"

private fun buildSingleVideoChannelHtml(videoId: String, title: String): String =
    """<html><head><script>ytcfg.set({"INNERTUBE_API_KEY":"VM_API_KEY","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[{"richItemRenderer":{"content":{"videoRenderer":{"videoId":"$videoId","title":{"simpleText":"$title"},"publishedTimeText":{"simpleText":"2 days ago"}}}}}]}}}}]}}};</script></head></html>"""
