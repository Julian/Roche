package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.collectInBackground
import com.grayvines.roche.data.feeds.isLikelyAddFeedInput
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.mockRepository
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.testDispatchers
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.ui.inbox.detectAutoPodcastHint
import com.grayvines.roche.ui.inbox.hasAddUrlSheetUnsavedChanges
import com.grayvines.roche.ui.inbox.resolveAddSheetModeForUrl
import com.grayvines.roche.ui.inbox.resolveSubmittedAddFeedType
import com.grayvines.roche.ui.shell.ActiveModalSheet
import com.grayvines.roche.ui.shell.AddSheetMode
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import com.grayvines.roche.ui.shell.TransientUiState
import com.grayvines.roche.ui.shell.addUrlOrFeed
import com.grayvines.roche.ui.shell.reduceUiAction
import com.grayvines.roche.ui.shell.selectedFeedId
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class AddUrlOrFeedFlowTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `AddUrlOrFeed helpers handle 3-option feed type selector, unsaved changes, and mode switching`() {
        val autoSwitchUrls =
            listOf(
                "https://oxfordacademic.blubrry.net/feed/podcast/",
                "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                "pcast://oxfordacademic.blubrry.net/feed/podcast/",
                "itpc://feeds.megaphone.fm/vergecast",
                "feed://blog.example.com/rss.xml",
                "feed:https://blog.example.com/rss.xml",
                "podcast://example.com/pod.xml",
                "podcasts://example.com/pod.xml",
                "rss://blog.example.com/feed",
                "feeds.megaphone.fm/vergecast",
            )
        for (url in autoSwitchUrls) {
            assertTrue(isLikelyAddFeedInput(url), "Expected feed input for $url")
            assertEquals(
                AddSheetMode.SUBSCRIBE_FEED,
                resolveAddSheetModeForUrl(
                    nextUrl = url,
                    currentMode = AddSheetMode.WANT_TO_READ,
                    initialMode = AddSheetMode.WANT_TO_READ,
                    modeManuallyPicked = false,
                ),
                url,
            )
        }

        // Manual "Queue" tap is respected even when pasting a podcast URL
        assertEquals(
            AddSheetMode.WANT_TO_READ,
            resolveAddSheetModeForUrl(
                nextUrl = "https://oxfordacademic.blubrry.net/feed/podcast/",
                currentMode = AddSheetMode.WANT_TO_READ,
                initialMode = AddSheetMode.WANT_TO_READ,
                modeManuallyPicked = true,
            ),
        )
        // Auto-switched SUBSCRIBE_FEED reverts back to WANT_TO_READ when replaced with an article
        assertEquals(
            AddSheetMode.WANT_TO_READ,
            resolveAddSheetModeForUrl(
                nextUrl = "https://example.com/articles/systems-post",
                currentMode = AddSheetMode.SUBSCRIBE_FEED,
                initialMode = AddSheetMode.WANT_TO_READ,
                modeManuallyPicked = false,
            ),
        )

        assertFalse(isLikelyAddFeedInput("https://example.com/articles/systems-post"))
        assertTrue(detectAutoPodcastHint("https://oxfordacademic.blubrry.net/feed/podcast/"))
        assertTrue(detectAutoPodcastHint("pcast://example.com/show.xml"))
        assertFalse(detectAutoPodcastHint("https://blog.example.com/feed.xml"))

        // 3-option Auto / RSS / Podcast selector
        assertNull(
            resolveSubmittedAddFeedType(
                rawUrl = "https://oxfordacademic.blubrry.net/feed/podcast/",
                feedTypeOverride = null,
            )
        )
        assertEquals(
            FeedType.PODCAST,
            resolveSubmittedAddFeedType(
                rawUrl = "https://example.com/feed.xml",
                feedTypeOverride = FeedType.PODCAST,
            ),
        )
        assertEquals(
            FeedType.RSS,
            resolveSubmittedAddFeedType(
                rawUrl = "https://oxfordacademic.blubrry.net/feed/podcast/",
                feedTypeOverride = FeedType.RSS,
            ),
        )
        assertEquals(
            FeedType.YOUTUBE,
            resolveSubmittedAddFeedType("@3Blue1Brown", feedTypeOverride = FeedType.PODCAST),
        )
        assertEquals(
            FeedType.ARXIV,
            resolveSubmittedAddFeedType(
                "https://rss.arxiv.org/rss/cs.AI",
                feedTypeOverride = FeedType.PODCAST,
            ),
        )

        // Selecting Auto (null) on an empty form is never dirty; selecting Podcast is dirty
        assertFalse(
            hasAddUrlSheetUnsavedChanges(
                url = "",
                title = "",
                tags = "",
                initialUrl = "",
                initialTitle = "",
                mode = AddSheetMode.SUBSCRIBE_FEED,
                initialMode = AddSheetMode.SUBSCRIBE_FEED,
                feedType = null,
                initialFeedType = null,
            )
        )
        assertTrue(
            hasAddUrlSheetUnsavedChanges(
                url = "",
                title = "",
                tags = "",
                initialUrl = "",
                initialTitle = "",
                mode = AddSheetMode.SUBSCRIBE_FEED,
                initialMode = AddSheetMode.SUBSCRIBE_FEED,
                feedType = FeedType.PODCAST,
                initialFeedType = null,
            )
        )
    }

    @Test
    fun `AddUrlOrFeed sheet shows inline error on failure and navigates directly on subscribed, already subscribed, and resumed`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            withAddSheetModel(
                prefsName = "add_sheet_flow.preferences_pb",
                testDispatcher = testDispatcher,
                transport = { req ->
                    when (req.url) {
                        "https://nofeed.example.com" -> {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    "<html><head><title>Plain</title></head><body>Hi</body></html>",
                            )
                        }
                        VSI_FEED_URL -> {
                            gate.await()
                            HttpResponse(
                                statusCode = 200,
                                body = PODCAST_XML,
                                headers = mapOf("Content-Type" to "application/rss+xml"),
                            )
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "")
                        }
                    }
                },
            ) { env, model ->
                val shellJob = collectInBackground(model.shellState)
                val modalJob = collectInBackground(model.modalState)

                // 1. Failed subscribe keeps sheet open with inline error
                model.dispatch(
                    MainAction.OpenAddSheet(
                        prefilledUrl = "https://nofeed.example.com",
                        preferSubscribeFeed = true,
                    )
                )
                model.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url = "https://nofeed.example.com",
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.SUBSCRIBE_FEED,
                    )
                )
                val errored =
                    model.modalState.first {
                        it.activeModal.addUrlOrFeed?.errorMessage != null &&
                            it.activeModal.addUrlOrFeed?.isSubmitting == false
                    }
                assertTrue(
                    errored.activeModal.addUrlOrFeed?.errorMessage?.contains("No RSS") == true
                )
                model.dispatch(MainAction.ClearAddSheetError)
                assertNull(
                    model.modalState
                        .first { it.activeModal.addUrlOrFeed?.errorMessage == null }
                        .activeModal
                        .addUrlOrFeed
                        ?.errorMessage
                )

                // 2. Valid subscribe transitions busy -> closed -> ScopedInbox(feedId)
                model.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url =
                            "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.SUBSCRIBE_FEED,
                        feedType = null,
                    )
                )
                assertNotNull(
                    model.modalState
                        .first { it.activeModal.addUrlOrFeed?.isSubmitting == true }
                        .activeModal
                        .addUrlOrFeed
                )
                gate.complete(Unit)
                assertNull(
                    model.modalState
                        .first { it.activeModal.addUrlOrFeed == null }
                        .activeModal
                        .addUrlOrFeed
                )
                val feed = env.database.dao().getAllFeeds().single()
                assertEquals("podcast", feed.feedType)
                assertEquals(feed.id, model.navBackStack.value.selectedFeedId)
                assertEquals(
                    "Subscribed to \"VSI Podcast\"",
                    model.shellState
                        .first { it.statusBanner == "Subscribed to \"VSI Podcast\"" }
                        .statusBanner,
                )

                // 3. Active re-sub closes sheet, navigates to feed, shows Already subscribed
                model.dispatch(MainAction.NavigateBackFromScope)
                model.dispatch(MainAction.OpenAddSheet(preferSubscribeFeed = true))
                model.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url = VSI_FEED_URL,
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.SUBSCRIBE_FEED,
                    )
                )
                model.modalState.first { it.activeModal.addUrlOrFeed == null }
                assertEquals(feed.id, model.navBackStack.value.selectedFeedId)
                assertEquals(
                    "Already subscribed to \"VSI Podcast\"",
                    model.shellState
                        .first { it.statusBanner == "Already subscribed to \"VSI Podcast\"" }
                        .statusBanner,
                )

                // 4. Paused re-sub closes sheet, navigates to feed, shows Resumed
                env.database
                    .dao()
                    .updateFeedActiveGraph(feed.id, isActive = false, markDirty = true)
                model.dispatch(MainAction.NavigateBackFromScope)
                model.dispatch(MainAction.OpenAddSheet(preferSubscribeFeed = true))
                model.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url = VSI_FEED_URL,
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.SUBSCRIBE_FEED,
                    )
                )
                model.modalState.first { it.activeModal.addUrlOrFeed == null }
                assertEquals(feed.id, model.navBackStack.value.selectedFeedId)
                assertEquals(
                    "Resumed \"VSI Podcast\"",
                    model.shellState
                        .first { it.statusBanner == "Resumed \"VSI Podcast\"" }
                        .statusBanner,
                )
                shellJob.cancel()
                modalJob.cancel()
            }
        }

    @Test
    fun `double-tap SaveUrlOrFeed is ignored while submitting and CloseAddSheet cancels in-flight discovery`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val fetchCalls = AtomicInteger(0)
            val transportEntered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Boolean>()
            val gate = CompletableDeferred<Unit>()
            withAddSheetModel(
                prefsName = "add_sheet_cancel_and_doubletap.preferences_pb",
                testDispatcher = testDispatcher,
                transport = {
                    fetchCalls.incrementAndGet()
                    transportEntered.complete(Unit)
                    try {
                        gate.await()
                        HttpResponse(statusCode = 200, body = PODCAST_XML)
                    } catch (e: CancellationException) {
                        cancelled.complete(true)
                        throw e
                    }
                },
            ) { env, model ->
                val modalJob = collectInBackground(model.modalState)
                model.dispatch(MainAction.OpenAddSheet(preferSubscribeFeed = true))
                val submitAction =
                    MainAction.SaveUrlOrFeed(
                        url = VSI_FEED_URL,
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.SUBSCRIBE_FEED,
                    )
                model.dispatch(submitAction)
                model.modalState.first { it.activeModal.addUrlOrFeed?.isSubmitting == true }
                transportEntered.await()

                // Second tap while submitting must be ignored and must NOT untrack the job
                model.dispatch(submitAction)
                assertEquals(1, fetchCalls.get())

                // Cancel/Back while submitting closes the sheet and cancels discovery
                model.dispatch(MainAction.CloseAddSheet)
                assertNull(
                    model.modalState
                        .first { it.activeModal.addUrlOrFeed == null }
                        .activeModal
                        .addUrlOrFeed
                )
                assertTrue(cancelled.await())
                assertTrue(env.database.dao().getAllFeeds().isEmpty())
                modalJob.cancel()
            }
        }

    @Test
    fun `replacing active modal while submitting prevents stale completion from hijacking UI or navigation`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            val firstGate = CompletableDeferred<Unit>()
            val secondGate = CompletableDeferred<Unit>()
            withAddSheetModel(
                prefsName = "add_sheet_stale_guard.preferences_pb",
                testDispatcher = testDispatcher,
                transport = { req ->
                    when (req.url) {
                        VSI_FEED_URL -> {
                            firstGate.await()
                            HttpResponse(statusCode = 200, body = PODCAST_XML)
                        }
                        "https://fail-slow.example.com/feed.xml" -> {
                            secondGate.await()
                            HttpResponse(statusCode = 404, body = "")
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "")
                        }
                    }
                },
            ) { _, model ->
                val modalJob = collectInBackground(model.modalState)

                // 1. Replace with a second OpenAddSheet (new instanceId): old completion cannot
                //    close the newer sheet or navigate away.
                model.dispatch(MainAction.OpenAddSheet(preferSubscribeFeed = true))
                val firstInstanceId =
                    model.modalState
                        .first { it.activeModal.addUrlOrFeed != null }
                        .activeModal
                        .addUrlOrFeed!!
                        .instanceId
                model.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url = VSI_FEED_URL,
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.SUBSCRIBE_FEED,
                    )
                )
                model.modalState.first { it.activeModal.addUrlOrFeed?.isSubmitting == true }

                model.dispatch(
                    MainAction.OpenAddSheet(
                        prefilledUrl = "https://newer.example.com",
                        preferSubscribeFeed = true,
                    )
                )
                val secondSheet =
                    model.modalState
                        .first {
                            val m = it.activeModal.addUrlOrFeed
                            m != null && m.instanceId != firstInstanceId
                        }
                        .activeModal
                        .addUrlOrFeed!!
                assertNotEquals(firstInstanceId, secondSheet.instanceId)
                firstGate.complete(Unit)
                assertEquals(
                    secondSheet.instanceId,
                    model.modalState.value.activeModal.addUrlOrFeed?.instanceId,
                )
                assertNull(model.navBackStack.value.selectedFeedId)

                // 2. Replace with OpenContextSheet while another submit is in flight: stale
                //    failure must not overwrite or dismiss the active EntryContext modal.
                model.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url = "https://fail-slow.example.com/feed.xml",
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.SUBSCRIBE_FEED,
                    )
                )
                model.modalState.first { it.activeModal.addUrlOrFeed?.isSubmitting == true }
                model.dispatch(MainAction.OpenContextSheet("entry-123"))
                secondGate.complete(Unit)
                assertTrue(
                    model.modalState
                        .first { it.activeModal is ActiveModalSheet.EntryContext }
                        .activeModal is ActiveModalSheet.EntryContext
                )
                assertNull(model.modalState.value.activeModal.addUrlOrFeed)
                assertNull(model.navBackStack.value.selectedFeedId)

                // 3. OpenFullscreenPlayer reducer clears AddUrlOrFeed cleanly
                val reducedAfterFullscreen =
                    reduceUiAction(
                        state =
                            TransientUiState(
                                activeModal =
                                    ActiveModalSheet.AddUrlOrFeed(
                                        isSubmitting = true,
                                        instanceId = 7L,
                                    )
                            ),
                        action = MainAction.OpenFullscreenPlayer,
                    )
                assertNull(reducedAfterFullscreen.activeModal)
                modalJob.cancel()
            }
        }

    @Test
    fun `cold-start FilterByFeed navigates to feed and subscribing while viewing another feed switches scope`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            withAddSheetModel(
                prefsName = "add_sheet_feed_switch.preferences_pb",
                testDispatcher = testDispatcher,
                transport = { req ->
                    if (req.url == VSI_FEED_URL) {
                        HttpResponse(
                            statusCode = 200,
                            body = PODCAST_XML,
                            headers = mapOf("Content-Type" to "application/rss+xml"),
                        )
                    } else {
                        HttpResponse(statusCode = 404, body = "")
                    }
                },
            ) { env, model ->
                val modalJob = collectInBackground(model.modalState)
                val otherFeed =
                    FeedRow(
                        id = "existing-other-feed",
                        title = "Other Blog",
                        url = "https://other.example.com/rss.xml",
                        feedType = "rss",
                    )
                env.database.dao().upsertFeed(otherFeed)

                // Cold-start FilterByFeed opens the target feed cleanly
                model.dispatch(MainAction.FilterByFeed(otherFeed.id))
                assertEquals(otherFeed.id, model.navBackStack.value.selectedFeedId)
                assertNull(model.rankSessionState.value)

                // Subscribing to a new podcast while scoped to otherFeed switches scope to new feed
                model.dispatch(MainAction.OpenAddSheet(preferSubscribeFeed = true))
                model.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url = VSI_FEED_URL,
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.SUBSCRIBE_FEED,
                    )
                )
                model.modalState.first { it.activeModal.addUrlOrFeed == null }
                val subscribed = env.database.dao().getAllFeeds().first { it.url == VSI_FEED_URL }
                assertEquals(subscribed.id, model.navBackStack.value.selectedFeedId)
                modalJob.cancel()
            }
        }

    @Test
    fun `Queue mode shows inline error on invalid credentialed URL without dropping draft`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            withAddSheetModel(
                prefsName = "add_sheet_queue_error.preferences_pb",
                testDispatcher = testDispatcher,
                transport = { HttpResponse(statusCode = 404, body = "") },
            ) { _, model ->
                val modalJob = collectInBackground(model.modalState)
                model.dispatch(
                    MainAction.OpenAddSheet(
                        prefilledUrl = "https://user:pass@example.com/secret",
                        preferSubscribeFeed = false,
                    )
                )
                model.dispatch(
                    MainAction.SaveUrlOrFeed(
                        url = "https://user:pass@example.com/secret",
                        titleOverride = null,
                        tagCsv = "",
                        mode = AddSheetMode.WANT_TO_READ,
                    )
                )
                val errored =
                    model.modalState.first {
                        it.activeModal.addUrlOrFeed?.errorMessage != null &&
                            it.activeModal.addUrlOrFeed?.isSubmitting == false
                    }
                assertEquals(
                    "Enter a valid http:// or https:// URL",
                    errored.activeModal.addUrlOrFeed?.errorMessage,
                )
                assertEquals(
                    "https://user:pass@example.com/secret",
                    errored.activeModal.addUrlOrFeed?.prefilledUrl,
                )
                modalJob.cancel()
            }
        }

    private suspend fun withAddSheetModel(
        prefsName: String,
        testDispatcher: kotlinx.coroutines.test.TestDispatcher,
        transport: HttpTransport,
        block: suspend (TestRocheEnv, MainViewModel) -> Unit,
    ) {
        Dispatchers.setMain(testDispatcher)
        val env =
            TestRocheEnv(
                tempDir,
                prefsName,
                dispatchers = testDispatchers(testDispatcher),
            )
        var vm: MainViewModel? = null
        try {
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = transport,
                    dispatchers = testDispatchers(testDispatcher),
                )
            val model = MainViewModel(repository = repo, settingsRepository = env.settings)
            vm = model
            block(env, model)
        } finally {
            vm?.playerController?.releaseController()
            vm?.let { runBlocking { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
            env.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AddUrlOrFeed auto-detects podcast directory, Blubrry channel, and Google Podcasts URLs while excluding Spotify and invalid inputs`() {
        val vsiGpodB64 =
            "aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8"
        val podcastAutoInputs =
            listOf(
                "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
                "oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
                "https://podcasts.google.com/feed/$vsiGpodB64",
                "podcasts.google.com/feed/$vsiGpodB64",
                "https://podcasts.apple.com/us/podcast/the-very-short-introductions-podcast/id1535255752",
                "podcasts.apple.com/us/podcast/the-very-short-introductions-podcast/id1535255752",
                "https://itunes.apple.com/us/podcast/the-oxford-comment/id1455375847",
                "https://overcast.fm/itunes1535255752",
                "overcast.fm/itunes1535255752",
                "https://overcast.fm/+ABC",
                "https://pca.st/abc123",
                "pca.st/abc123",
                "https://pocketcasts.com/podcast/show/abc",
                "https://play.pocketcasts.com/podcasts/show/abc",
            )
        for (input in podcastAutoInputs) {
            assertTrue(isLikelyAddFeedInput(input), "Expected isLikelyAddFeedInput=true for $input")
            assertTrue(
                detectAutoPodcastHint(input),
                "Expected detectAutoPodcastHint=true for $input",
            )
            assertEquals(
                AddSheetMode.SUBSCRIBE_FEED,
                resolveAddSheetModeForUrl(
                    nextUrl = input,
                    currentMode = AddSheetMode.WANT_TO_READ,
                    initialMode = AddSheetMode.WANT_TO_READ,
                    modeManuallyPicked = false,
                ),
                input,
            )
        }

        val nonAutoInputs =
            listOf(
                "https://open.spotify.com/show/4rOoJ6Egrf8K2IrywzwOMk",
                "https://open.spotify.com/episode/512ojhOuo1ktJprKbVcKyQ",
                "https://pocketcasts.com/podcast/",
                "https://pocketcasts.com/podcasts",
                "https://podcasts.apple.com/us/podcast/",
                "https://overcast.fm/login",
                "ftp://podcasts.apple.com/us/podcast/show/id1535255752",
                "https://podcasts.google.com/feed/",
                "https://podcasts.google.com/feed/!!!",
                "podcasts.google.com/feed/",
                "podcasts.google.com/feed/podcast",
            )
        for (input in nonAutoInputs) {
            assertFalse(
                isLikelyAddFeedInput(input),
                "Expected isLikelyAddFeedInput=false for $input",
            )
            assertFalse(
                detectAutoPodcastHint(input),
                "Expected detectAutoPodcastHint=false for $input",
            )
            assertEquals(
                AddSheetMode.WANT_TO_READ,
                resolveAddSheetModeForUrl(
                    nextUrl = input,
                    currentMode = AddSheetMode.WANT_TO_READ,
                    initialMode = AddSheetMode.WANT_TO_READ,
                    modeManuallyPicked = false,
                ),
                input,
            )
        }
    }

    private companion object {
        private const val VSI_FEED_URL = "https://oxfordacademic.blubrry.net/feed/podcast/"
        private const val PODCAST_XML =
            """<?xml version="1.0" encoding="UTF-8"?>""" +
                """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">""" +
                """<channel><title>VSI Podcast</title><itunes:category text="Education"/>""" +
                """<item><title>Ep 1</title><link>https://oxfordacademic.blubrry.net/ep1</link>""" +
                """<enclosure url="https://media.blubrry.com/vsi/ep1.mp3" type="audio/mpeg" length="10000"/>""" +
                """</item></channel></rss>"""
    }
}
