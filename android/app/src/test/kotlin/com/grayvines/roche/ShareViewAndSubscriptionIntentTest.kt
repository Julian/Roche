package com.grayvines.roche

import android.content.ClipData
import android.content.Intent
import android.net.StubUri
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.grayvines.roche.data.FeedSubscribeOutcome
import com.grayvines.roche.data.formatFeedSubscribeSuccessMessage
import com.grayvines.roche.model.FeedType
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ShareViewAndSubscriptionIntentTest {

    @Test
    fun `ACTION_VIEW unwraps subscribeonandroid and custom podcast or feed schemes with podcast hints`() {
        val cases =
            listOf(
                Triple(
                    "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                    "https://oxfordacademic.blubrry.net/feed/podcast/",
                    FeedType.PODCAST,
                ),
                Triple(
                    "http://www.subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/?format=xml",
                    "https://oxfordacademic.blubrry.net/feed/podcast/?format=xml",
                    FeedType.PODCAST,
                ),
                Triple(
                    "https://oxfordacademic.blubrry.net/feed/podcast/",
                    "https://oxfordacademic.blubrry.net/feed/podcast/",
                    null,
                ),
                Triple(
                    "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
                    "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
                    null,
                ),
                Triple(
                    "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8",
                    "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
                    FeedType.PODCAST,
                ),
                Triple(
                    "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8%3D/?sa=X&ved=1",
                    "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
                    FeedType.PODCAST,
                ),
                Triple(
                    "https://podcasts.apple.com/us/podcast/the-very-short-introductions-podcast/id1535255752",
                    "https://podcasts.apple.com/us/podcast/the-very-short-introductions-podcast/id1535255752",
                    FeedType.PODCAST,
                ),
                Triple(
                    "https://podcasts.apple.com/us/podcast/the-very-short-introductions-podcast/id1535255752?i=1000654321",
                    "https://podcasts.apple.com/us/podcast/the-very-short-introductions-podcast/id1535255752?i=1000654321",
                    FeedType.PODCAST,
                ),
                Triple(
                    "https://itunes.apple.com/us/podcast/the-oxford-comment/id1455375847",
                    "https://itunes.apple.com/us/podcast/the-oxford-comment/id1455375847",
                    FeedType.PODCAST,
                ),
                Triple(
                    "https://open.spotify.com/show/4rOoJ6Egrf8K2IrywzwOMk",
                    "https://open.spotify.com/show/4rOoJ6Egrf8K2IrywzwOMk",
                    null,
                ),
                Triple(
                    "https://overcast.fm/itunes1535255752",
                    "https://overcast.fm/itunes1535255752",
                    FeedType.PODCAST,
                ),
                Triple(
                    "https://overcast.fm/+ABC",
                    "https://overcast.fm/+ABC",
                    FeedType.PODCAST,
                ),
                Triple(
                    "https://pca.st/abc123",
                    "https://pca.st/abc123",
                    FeedType.PODCAST,
                ),
                Triple(
                    "https://pocketcasts.com/podcast/show/abc",
                    "https://pocketcasts.com/podcast/show/abc",
                    FeedType.PODCAST,
                ),
                Triple(
                    "pcast://oxfordacademic.blubrry.net/feed/podcast/",
                    "https://oxfordacademic.blubrry.net/feed/podcast/",
                    FeedType.PODCAST,
                ),
                Triple(
                    "pcast://example.com/show.xml",
                    "https://example.com/show.xml",
                    FeedType.PODCAST,
                ),
                Triple(
                    "itpc://feeds.megaphone.fm/vergecast",
                    "https://feeds.megaphone.fm/vergecast",
                    FeedType.PODCAST,
                ),
                Triple(
                    "feed://blog.example.com/rss.xml",
                    "https://blog.example.com/rss.xml",
                    null,
                ),
                Triple(
                    "feed:https://blog.example.com/rss.xml",
                    "https://blog.example.com/rss.xml",
                    null,
                ),
                Triple(
                    "feed:http://blog.example.com/rss.xml",
                    "http://blog.example.com/rss.xml",
                    null,
                ),
                Triple(
                    "podcast://example.com/pod.xml",
                    "https://example.com/pod.xml",
                    FeedType.PODCAST,
                ),
                Triple(
                    "podcasts://example.com/pod.xml",
                    "https://example.com/pod.xml",
                    FeedType.PODCAST,
                ),
                Triple("rss://blog.example.com/feed", "https://blog.example.com/feed", null),
            )
        for ((rawUri, expectedUrl, expectedHint) in cases) {
            val payload =
                extractSharedContent(
                    action = Intent.ACTION_VIEW,
                    mimeType = null,
                    dataUri = rawUri,
                )
            assertEquals(
                SharedContentPayload(
                    url = expectedUrl,
                    title = null,
                    hintedFeedType = expectedHint,
                ),
                payload,
                rawUri,
            )
        }

        // ACTION_VIEW with feed XML MIME type also parses dataUri cleanly
        val withMime =
            extractSharedContent(
                action = Intent.ACTION_VIEW,
                mimeType = "application/rss+xml",
                dataUri = "https://oxfordacademic.blubrry.net/feed/podcast/",
            )
        assertEquals(
            SharedContentPayload(url = "https://oxfordacademic.blubrry.net/feed/podcast/"),
            withMime,
        )
    }

    @Test
    fun `ACTION_SEND unwraps subscription URLs, preserves podcast hints, and strips placeholder titles`() {
        val chromeBlubrryShare =
            extractSharedContent(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText =
                    "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                extraSubject = "Share link",
                requirePublicFeedUrl = true,
            )
        assertEquals(
            SharedContentPayload(
                url = "https://oxfordacademic.blubrry.net/feed/podcast/",
                title = null,
                hintedFeedType = FeedType.PODCAST,
            ),
            chromeBlubrryShare,
        )

        val subscribeOnAndroidSubject =
            extractSharedContent(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "Subscribe on Android — pcast://example.com/show.xml",
                extraSubject = "Subscribe on Android",
                requirePublicFeedUrl = true,
            )
        assertEquals(
            SharedContentPayload(
                url = "https://example.com/show.xml",
                title = null,
                hintedFeedType = FeedType.PODCAST,
            ),
            subscribeOnAndroidSubject,
        )

        val customFeedSchemeFallbackTitle =
            extractSharedContent(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "Very Short Introductions Podcast — feed:https://example.com/vsi.xml",
                extraSubject = "Share link",
                extraTitle = "Untitled",
                requirePublicFeedUrl = true,
            )
        assertEquals(
            SharedContentPayload(
                url = "https://example.com/vsi.xml",
                title = "Very Short Introductions Podcast",
                hintedFeedType = null,
            ),
            customFeedSchemeFallbackTitle,
        )

        val itpcInClipUri =
            extractSharedContent(
                action = Intent.ACTION_SEND,
                mimeType = "text/uri-list",
                clipUri = "itpc://feeds.megaphone.fm/vergecast",
                extraSubject = "Copy link",
                requirePublicFeedUrl = true,
            )
        assertEquals(
            SharedContentPayload(
                url = "https://feeds.megaphone.fm/vergecast",
                title = null,
                hintedFeedType = FeedType.PODCAST,
            ),
            itpcInClipUri,
        )

        val googlePodcastsShare =
            extractSharedContent(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText =
                    "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8",
                extraSubject = "Google Podcasts",
                extraTitle = "podcasts.google.com",
                requirePublicFeedUrl = true,
            )
        assertEquals(
            SharedContentPayload(
                url =
                    "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
                title = null,
                hintedFeedType = FeedType.PODCAST,
            ),
            googlePodcastsShare,
        )
    }

    @Test
    fun `ACTION_VIEW and ACTION_SEND strictly block SSRF, credentialed, and bare subscribeonandroid URLs`() {
        val blockedFeedUris =
            listOf(
                "https://subscribeonandroid.com/",
                "https://subscribeonandroid.com/about",
                "https://subscribeonandroid.com/127.0.0.1/feed.xml",
                "https://subscribeonandroid.com/http://127.0.0.1/feed.xml",
                "https://subscribeonandroid.com/localhost/feed.xml",
                "https://subscribeonandroid.com/169.254.169.254/feed.xml",
                "https://subscribeonandroid.com/100.64.0.1/feed.xml",
                "https://subscribeonandroid.com/[::1]/feed.xml",
                "https://subscribeonandroid.com/user:pass@example.com/feed.xml",
                "https://podcasts.google.com/feed",
                "https://podcasts.google.com/feed/",
                "https://podcasts.google.com/feed/not-base64",
                "https://podcasts.google.com/feed/!!!",
                "https://podcasts.google.com/feed/aGVsbG8=",
                "https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9mZWVkLnhtbA",
                "https://podcasts.google.com/feed/aHR0cHM6Ly91c2VyOnBhc3NAZXhhbXBsZS5jb20vZmVlZC54bWw=",
                "pcast://127.0.0.1/feed.xml",
                "pcast://localhost/feed.xml",
                "pcast://nas.tail123.ts.net/feed.xml",
                "pcast://user:pass@example.com/feed.xml",
                "feed:http://127.0.0.1/rss.xml",
                "feed:https://user:pass@example.com/rss.xml",
                "http://127.0.0.1/feed.xml",
                "http://192.168.1.50/feed.xml",
                "https://user:pass@example.com/feed.xml",
                "file:///etc/passwd",
                "content://downloads/feed.xml",
                "javascript:alert(1)",
            )
        for (rawUri in blockedFeedUris) {
            assertNull(
                extractSharedContent(
                    action = Intent.ACTION_VIEW,
                    mimeType = null,
                    dataUri = rawUri,
                ),
                "ACTION_VIEW must reject $rawUri",
            )
        }

        val blockedSendTexts =
            listOf(
                "https://subscribeonandroid.com/127.0.0.1/feed.xml",
                "https://subscribeonandroid.com/user:pass@example.com/feed.xml",
                "https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9mZWVkLnhtbA",
                "https://podcasts.google.com/feed/aHR0cHM6Ly91c2VyOnBhc3NAZXhhbXBsZS5jb20vZmVlZC54bWw=",
                "pcast://127.0.0.1/feed.xml",
                "pcast://user:pass@example.com/feed.xml",
                "feed:http://127.0.0.1/rss.xml",
                "feed:https://subscribeonandroid.com/127.0.0.1/feed.xml",
                "https://user:pass@example.com/article",
            )
        for (rawText in blockedSendTexts) {
            assertNull(
                extractSharedContent(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = rawText,
                ),
                "ACTION_SEND must reject $rawText",
            )
        }
    }

    @Test
    fun `ACTION_SEND with requirePublicFeedUrl rejects private or bare wrapper URLs and skips to public URL`() {
        val blockedPublicFeedSends =
            listOf(
                "http://127.0.0.1/feed.xml",
                "http://192.168.1.50/feed.xml",
                "https://localhost/rss.xml",
                "https://subscribeonandroid.com/",
                "https://subscribeonandroid.com/about",
                "https://podcasts.google.com/feed/",
                "https://podcasts.google.com/feed/not-base64",
                "https://podcasts.google.com/feed/aGVsbG8=",
            )
        for (rawText in blockedPublicFeedSends) {
            assertNull(
                extractSharedContent(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = rawText,
                    requirePublicFeedUrl = true,
                ),
                "requirePublicFeedUrl=true must reject $rawText",
            )
        }

        // Skips leading private URL and extracts subsequent valid public feed URL
        val skippedPrivate =
            extractSharedContent(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText = "Local http://127.0.0.1/a.xml public https://example.com/feed.xml",
                requirePublicFeedUrl = true,
            )
        assertEquals("https://example.com/feed.xml", skippedPrivate?.url)
        assertNull(skippedPrivate?.hintedFeedType)

        // Skips leading bare subscribeonandroid link and picks subsequent valid podcast URL
        val skippedBareWrapper =
            extractSharedContent(
                action = Intent.ACTION_SEND,
                mimeType = "text/plain",
                extraText =
                    "About https://subscribeonandroid.com/about feed pcast://example.com/show.xml",
                requirePublicFeedUrl = true,
            )
        assertEquals("https://example.com/show.xml", skippedBareWrapper?.url)
        assertEquals(FeedType.PODCAST, skippedBareWrapper?.hintedFeedType)
    }

    @Test
    fun `ACTION_SEND never matches unrelated custom schemes mid-token`() {
        val unrelatedSchemes =
            listOf(
                "applepodcasts://example.com/show",
                "newsfeed://example.com/rss",
                "x-pcast://example.com/show",
                "myrss://example.com/feed",
                "customhttp://example.com/article",
                "open+feed:https://example.com/rss.xml",
            )
        for (rawText in unrelatedSchemes) {
            assertNull(
                extractSharedContent(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = rawText,
                ),
                "Must not match mid-token scheme in $rawText",
            )
            assertNull(
                extractSharedContent(
                    action = Intent.ACTION_SEND,
                    mimeType = "text/plain",
                    extraText = rawText,
                    requirePublicFeedUrl = true,
                ),
                "Must not match mid-token scheme with requirePublicFeedUrl in $rawText",
            )
        }
    }

    @Test
    fun `resolveShareTarget, missing payload messages, and subscribe outcome copy behave cleanly`() {
        assertEquals(
            ShareTarget.SUBSCRIBE_FEED,
            resolveShareTarget(Intent.ACTION_VIEW, "com.grayvines.roche.ViewSubscribeFeedAlias"),
        )
        assertEquals(
            ShareTarget.SUBSCRIBE_FEED,
            resolveShareTarget(Intent.ACTION_VIEW, "com.grayvines.roche.ShareReceiveActivity"),
        )
        assertEquals(
            ShareTarget.SUBSCRIBE_FEED,
            resolveShareTarget(Intent.ACTION_SEND, "com.grayvines.roche.ShareSubscribeFeedAlias"),
        )
        assertEquals(
            ShareTarget.CATALOG_QUEUE,
            resolveShareTarget(Intent.ACTION_SEND, "com.grayvines.roche.ShareCatalogQueueAlias"),
        )
        assertEquals(
            ShareTarget.WANT_TO_READ,
            resolveShareTarget(Intent.ACTION_SEND, "com.grayvines.roche.ShareWantToReadAlias"),
        )

        assertEquals(
            "Invalid or unsupported feed URL",
            resolveMissingSharePayloadMessage(
                action = Intent.ACTION_VIEW,
                dataUri = "pcast://127.0.0.1/feed.xml",
                isSubscribeFeedTarget = true,
            ),
        )
        assertEquals(
            "No valid public feed URL found",
            resolveMissingSharePayloadMessage(
                action = Intent.ACTION_SEND,
                dataUri = null,
                isSubscribeFeedTarget = true,
            ),
        )
        assertEquals(
            "No shareable URL, EPUB, or PDF found",
            resolveMissingSharePayloadMessage(
                action = Intent.ACTION_SEND,
                dataUri = null,
                isSubscribeFeedTarget = false,
            ),
        )

        assertEquals(
            "Subscribed to \"Very Short Introductions\"",
            formatFeedSubscribeSuccessMessage(
                "Very Short Introductions",
                FeedSubscribeOutcome.SUBSCRIBED,
            ),
        )
        assertEquals(
            "Resumed \"Very Short Introductions\"",
            formatFeedSubscribeSuccessMessage(
                "Very Short Introductions",
                FeedSubscribeOutcome.RESUMED,
            ),
        )
        assertEquals(
            "Already subscribed to \"Very Short Introductions\"",
            formatFeedSubscribeSuccessMessage(
                "Very Short Introductions",
                FeedSubscribeOutcome.ALREADY_SUBSCRIBED,
            ),
        )
    }

    @Test
    fun `consumeOpenFeedIntentExtras reads feedId and message once then clears extras`() {
        val extras =
            mutableMapOf(
                MainActivity.EXTRA_OPEN_FEED_ID to "  feed-vsi-123  ",
                MainActivity.EXTRA_OPEN_FEED_STATUS_MESSAGE to "Subscribed to \"VSI Podcast\"",
            )
        val first = consumeOpenFeedIntentExtras(extras::get, extras::remove)
        assertEquals(
            OpenFeedIntentCommand(
                feedId = "feed-vsi-123",
                statusMessage = "Subscribed to \"VSI Podcast\"",
            ),
            first,
        )
        assertNull(extras[MainActivity.EXTRA_OPEN_FEED_ID])
        assertNull(extras[MainActivity.EXTRA_OPEN_FEED_STATUS_MESSAGE])

        // Second call (e.g. after config change / recreation) does not re-trigger navigation
        assertNull(consumeOpenFeedIntentExtras(extras::get, extras::remove))
    }

    @Test
    fun `extractLocalDocumentImportRequest rejects non-ACTION_VIEW intents and ignores EXTRA_STREAM on ViewImportDocumentAlias`() {
        val docUri = StubUri("content://downloads/documents/handbook.epub")
        assertEquals(
            ShareTarget.IMPORT_DOCUMENT,
            resolveShareTarget(Intent.ACTION_SEND, "com.grayvines.roche.ViewImportDocumentAlias"),
        )
        assertNull(extractLocalDocumentImportRequest(null))
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_MAIN, null)) {
            assertNull(
                extractLocalDocumentImportRequest(
                    StubDocumentIntent(
                        intentAction = action,
                        intentData = docUri,
                        intentType = "application/epub+zip",
                        streamExtraUri = docUri,
                    )
                ),
                "Must reject non-ACTION_VIEW action=$action",
            )
        }

        // ACTION_VIEW with only EXTRA_STREAM (no data / clipData) is ignored.
        assertNull(
            extractLocalDocumentImportRequest(
                StubDocumentIntent(
                    intentAction = Intent.ACTION_VIEW,
                    intentData = null,
                    intentClipData = null,
                    intentType = "application/epub+zip",
                    streamExtraUri = docUri,
                )
            )
        )

        val resolved =
            checkNotNull(
                extractLocalDocumentImportRequest(
                    intent =
                        StubDocumentIntent(
                            intentAction = Intent.ACTION_VIEW,
                            intentData = docUri,
                            intentType = "application/epub+zip",
                        ),
                    displayNameResolver = { "Systems Handbook.epub" },
                )
            )
        assertEquals(
            LocalDocumentImportRequest(
                uri = docUri,
                displayName = "Systems Handbook.epub",
                mimeType = "application/epub+zip",
            ),
            resolved,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `ShareConfirmActivityViewModel guards double confirm and invokes cleared fallback on Main`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val factory =
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T =
                        ShareConfirmActivityViewModel() as T
                }
            try {
                // 1. Double-confirm while busy or completed is ignored
                val store1 = ViewModelStore()
                val vm1 =
                    ViewModelProvider(store1, factory)[ShareConfirmActivityViewModel::class.java]
                val gate1 = CompletableDeferred<Unit>()
                val calls1 = AtomicInteger(0)
                val fallback1 = mutableListOf<ShareConfirmOutcome>()
                val expected1 = ShareConfirmOutcome.OpenFeed("feed-1", "Subscribed to \"Show\"")
                vm1.submit(
                    scope = this,
                    workerDispatcher = testDispatcher,
                    execute = {
                        calls1.incrementAndGet()
                        gate1.await()
                        expected1
                    },
                    onClearedOutcome = fallback1::add,
                )
                assertTrue(vm1.uiState.value.isBusy)
                // Second confirm while busy is ignored
                vm1.submit(
                    scope = this,
                    workerDispatcher = testDispatcher,
                    execute = {
                        calls1.incrementAndGet()
                        expected1
                    },
                    onClearedOutcome = fallback1::add,
                )
                assertEquals(1, calls1.get())
                gate1.complete(Unit)
                assertFalse(vm1.uiState.value.isBusy)
                assertEquals(expected1, vm1.uiState.value.outcome)
                assertTrue(fallback1.isEmpty())
                // Confirm after outcome is already set is also ignored
                vm1.submit(
                    scope = this,
                    workerDispatcher = testDispatcher,
                    execute = {
                        calls1.incrementAndGet()
                        expected1
                    },
                    onClearedOutcome = fallback1::add,
                )
                assertEquals(1, calls1.get())
                store1.clear()

                // 2. Clearing the ViewModel mid-flight routes completion to cleared fallback
                val store2 = ViewModelStore()
                val vm2 =
                    ViewModelProvider(store2, factory)[ShareConfirmActivityViewModel::class.java]
                val gate2 = CompletableDeferred<Unit>()
                val fallback2 = mutableListOf<ShareConfirmOutcome>()
                val expected2 = ShareConfirmOutcome.OpenFeed("feed-2", "Subscribed to \"VSI\"")
                vm2.submit(
                    scope = this,
                    workerDispatcher = testDispatcher,
                    execute = {
                        gate2.await()
                        expected2
                    },
                    onClearedOutcome = fallback2::add,
                )
                store2.clear()
                gate2.complete(Unit)
                assertEquals(listOf(expected2), fallback2)
                assertNull(vm2.uiState.value.outcome)
            } finally {
                Dispatchers.resetMain()
            }
        }
}

private class StubDocumentIntent(
    private val intentAction: String?,
    private val intentData: Uri? = null,
    private val intentClipData: ClipData? = null,
    private val intentType: String? = null,
    private val streamExtraUri: Uri? = null,
) : Intent() {
    override fun getAction(): String? = intentAction

    override fun getData(): Uri? = intentData

    override fun getClipData(): ClipData? = intentClipData

    override fun getType(): String? = intentType

    override fun <T> getParcelableExtra(name: String?, clazz: Class<T>): T? =
        if (
            name == Intent.EXTRA_STREAM &&
                streamExtraUri != null &&
                clazz.isInstance(streamExtraUri)
        ) {
            clazz.cast(streamExtraUri)
        } else {
            null
        }
}
