package com.grayvines.roche.data

import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.data.feeds.FeedMigrationLoopGuard
import com.grayvines.roche.data.feeds.ItunesLookupOutcome
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.PodcastDirectoryUrl
import com.grayvines.roche.data.feeds.classifyPodcastDirectoryUrl
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.extractOvercastItunesIdFromHtml
import com.grayvines.roche.data.feeds.isValidArxivMigrationPath
import com.grayvines.roche.data.feeds.parseItunesLookupResponse
import com.grayvines.roche.data.feeds.validateEditedFeedUrl
import com.grayvines.roche.data.feeds.validateFeedMigrationTargetUrl
import com.grayvines.roche.data.feeds.verifyItunesNewFeedUrl
import com.grayvines.roche.data.local.FeedPollMigrationResult
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.migrateFeedUrlForPollInTx
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.INTERNAL_PERMANENT_REDIRECT_HEADER
import com.grayvines.roche.data.remote.PinnedPublicHttpTransport
import com.grayvines.roche.data.remote.PublicUrlRedirectInterceptor
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.model.FeedType
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FeedsMigrationAndDirectoryDiscoveryTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `Accept header advertises JSON Feed, discovery parses JSON Feed, and error copy lists JSON`() =
        runTest {
            val capturedAccepts = CopyOnWriteArrayList<String>()
            val jsonFeedUrl = "https://blog.example.com/feed.json"
            val emptyHtmlUrl = "https://empty.example.com/"
            val fetcher =
                PublicWebFetcher(
                    transport =
                        HttpTransport { req ->
                            req.headers["Accept"]?.let(capturedAccepts::add)
                            when (req.url) {
                                jsonFeedUrl ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body = VALID_JSON_FEED,
                                        headers = mapOf("Content-Type" to "application/feed+json"),
                                    )
                                emptyHtmlUrl ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            "<html><head><title>Plain</title></head><body>Hi</body></html>",
                                        headers = mapOf("Content-Type" to "text/html"),
                                    )
                                else -> HttpResponse(statusCode = 404, body = "not found")
                            }
                        }
                )

            val discovered = discoverFeedFromUrl(fetcher, jsonFeedUrl).getOrThrow()
            assertEquals(jsonFeedUrl, discovered.feedUrl)
            assertEquals("JSON Notes", discovered.prefetchedBatch?.title)
            assertTrue(capturedAccepts.any { it.contains("application/feed+json") })

            val failed = discoverFeedFromUrl(fetcher, emptyHtmlUrl)
            assertTrue(failed.isFailure)
            assertTrue(
                failed.exceptionOrNull()?.message?.contains("No RSS, Atom, or JSON feed found") ==
                    true
            )
        }

    @Test
    fun `PublicUrlRedirectInterceptor tracks exclusive 301 or 308 chains, strips conditional headers, ignores spoofed header, and blocks SSRF hops`() =
        runTest {
            val observedHeaders = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()

            // 1. Exclusive 301 -> 308 -> 200 tracks final URL AND strips conditional headers on
            // hops
            val permTransport =
                buildRedirectTransport(observedHeaders) { req ->
                    when (req.url.toString()) {
                        "https://a.example.com/feed.xml" ->
                            mockOkResponse(req, 301, location = "https://b.example.com/feed.xml")
                        "https://b.example.com/feed.xml" ->
                            mockOkResponse(req, 308, location = "https://c.example.com/feed.xml")
                        else -> mockOkResponse(req, 200)
                    }
                }
            val permResp =
                permTransport.execute(
                    HttpRequest(
                        method = "GET",
                        url = "https://a.example.com/feed.xml",
                        headers =
                            mapOf(
                                "If-None-Match" to "\"v1\"",
                                "If-Modified-Since" to "Mon, 01 Jun 2026 00:00:00 GMT",
                            ),
                        requirePublicIp = true,
                    )
                )
            assertEquals("https://c.example.com/feed.xml", permResp.permanentRedirectUrl)
            assertEquals(3, observedHeaders.size)
            assertEquals("\"v1\"", observedHeaders[0].second["If-None-Match"])
            assertTrue(observedHeaders[1].second.isEmpty())
            assertTrue(observedHeaders[2].second.isEmpty())

            // 2. Mixed 301 -> 302 -> 200 must NOT report permanentRedirectUrl
            val mixedTransport =
                buildRedirectTransport(observedHeaders) { req ->
                    when (req.url.toString()) {
                        "https://a.example.com/mixed" ->
                            mockOkResponse(req, 301, location = "https://b.example.com/mixed")
                        "https://b.example.com/mixed" ->
                            mockOkResponse(req, 302, location = "https://c.example.com/mixed")
                        else -> mockOkResponse(req, 200)
                    }
                }
            val mixedResp =
                mixedTransport.execute(
                    HttpRequest(
                        method = "GET",
                        url = "https://a.example.com/mixed",
                        requirePublicIp = true,
                    )
                )
            assertNull(mixedResp.permanentRedirectUrl)

            // 3. 301 -> 304 must NOT blindly migrate
            val notModifiedTransport =
                buildRedirectTransport(observedHeaders) { req ->
                    if (req.url.toString() == "https://a.example.com/nm") {
                        mockOkResponse(req, 301, location = "https://b.example.com/nm")
                    } else {
                        mockOkResponse(req, 304)
                    }
                }
            val nmResp =
                notModifiedTransport.execute(
                    HttpRequest(
                        method = "GET",
                        url = "https://a.example.com/nm",
                        requirePublicIp = true,
                    )
                )
            assertNull(nmResp.permanentRedirectUrl)

            // 4. Spoofed internal header on direct 200 is stripped
            val spoofTransport =
                buildRedirectTransport(observedHeaders) { req ->
                    mockOkResponse(
                        req,
                        200,
                        extraHeader =
                            INTERNAL_PERMANENT_REDIRECT_HEADER to
                                "https://evil.example.com/rss.xml",
                    )
                }
            val spoofResp =
                spoofTransport.execute(
                    HttpRequest(
                        method = "GET",
                        url = "https://legit.example.com/rss.xml",
                        requirePublicIp = true,
                    )
                )
            assertNull(spoofResp.permanentRedirectUrl)

            // 5. SSRF redirect hop to private IP is rejected
            val ssrfTransport =
                buildRedirectTransport(observedHeaders) { req ->
                    mockOkResponse(req, 301, location = "http://127.0.0.1/internal.xml")
                }
            assertThrows(IOException::class.java) {
                kotlinx.coroutines.runBlocking {
                    ssrfTransport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "https://pub.example.com/rss.xml",
                            requirePublicIp = true,
                        )
                    )
                }
            }
        }

    @Test
    fun `LocalFeedPoller verifies itunes new-feed-url, rejects cycles, falls back to 301, skips conflicts, and enforces type rules and loop guard`() =
        runTest {
            // Validation & loop guard unit invariants
            val ytFeed =
                FeedRow(
                    id = "yt-1",
                    title = "Channel",
                    url =
                        "https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890123456789012",
                    feedType = "youtube",
                )
            assertNull(validateFeedMigrationTargetUrl(ytFeed, "https://other.example.com/feed.xml"))

            val arxivFeed =
                FeedRow(
                    id = "arxiv-1",
                    title = "arXiv",
                    url = "https://rss.arxiv.org/rss/cs.AI",
                    feedType = "arxiv",
                )
            assertNotNull(
                validateFeedMigrationTargetUrl(arxivFeed, "https://rss.arxiv.org/rss/cs.DS")
            )
            assertNull(
                validateFeedMigrationTargetUrl(arxivFeed, "https://arxiv.org/abs/2401.12345")
            )
            assertFalse(isValidArxivMigrationPath("https://arxiv.org/pdf/2401.12345.pdf"))
            assertNull(validateFeedMigrationTargetUrl(arxivFeed, "http://127.0.0.1/rss/cs.DS"))

            val clock = AtomicLong(1_000L)
            val guard = FeedMigrationLoopGuard(clockMs = { clock.get() }, ttlMs = 10_000L)
            guard.recordMigratedFrom("f1", feedNaturalKey("https://old.example.com/rss.xml"))
            assertTrue(guard.wouldLoop("f1", feedNaturalKey("https://old.example.com/rss.xml")))
            assertFalse(
                guard.wouldLoop("f1", feedNaturalKey("https://brand-new.example.com/rss.xml"))
            )
            clock.set(12_000L)
            assertFalse(guard.wouldLoop("f1", feedNaturalKey("https://old.example.com/rss.xml")))

            // End-to-end poll migration scenarios
            val env = TestRocheEnv(tempDir, "poll_migrations.preferences_pb")
            try {
                val dao = env.database.dao()
                val oldUrl = "https://pod-old.example.com/rss.xml"
                val newUrl = "https://pod-new.example.com/rss.xml"
                val cycleUrl = "https://pod-cycle.example.com/rss.xml"
                val redirectUrl = "https://pod-redirect.example.com/rss.xml"
                val conflictUrl = "https://pod-taken.example.com/rss.xml"

                val fetcher =
                    PublicWebFetcher(
                        transport =
                            HttpTransport { req ->
                                when (req.url) {
                                    oldUrl ->
                                        HttpResponse(
                                            statusCode = 200,
                                            body = podcastXmlWithNewFeedUrl("Old Pod", newUrl),
                                        )
                                    newUrl ->
                                        HttpResponse(
                                            statusCode = 200,
                                            body = podcastXmlWithNewFeedUrl("New Pod", null),
                                        )
                                    "https://cycle-src.example.com/rss.xml" ->
                                        HttpResponse(
                                            statusCode = 200,
                                            body = podcastXmlWithNewFeedUrl("Cycle", cycleUrl),
                                            permanentRedirectUrl = redirectUrl,
                                        )
                                    cycleUrl ->
                                        HttpResponse(
                                            statusCode = 200,
                                            body =
                                                podcastXmlWithNewFeedUrl(
                                                    "Cycle Back",
                                                    "https://cycle-src.example.com/rss.xml",
                                                ),
                                        )
                                    "https://conflict-src.example.com/rss.xml" ->
                                        HttpResponse(
                                            statusCode = 200,
                                            body = podcastXmlWithNewFeedUrl("Src", null),
                                            permanentRedirectUrl = conflictUrl,
                                        )
                                    else -> HttpResponse(statusCode = 404, body = "not found")
                                }
                            }
                    )

                // 1. Verified <itunes:new-feed-url> migrates feed URL cleanly
                val feed1Id = deterministicFeedId(oldUrl)
                dao.upsertFeed(
                    FeedRow(id = feed1Id, title = "Old Pod", url = oldUrl, feedType = "podcast")
                )
                val pollGuard = FeedMigrationLoopGuard()
                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = dao.getFeedById(feed1Id)!!,
                            localPeerId = "phone-1",
                            writeLock = env.database.writeLock,
                            migrationLoopGuard = pollGuard,
                        )
                        .isSuccess
                )
                assertEquals(newUrl, dao.getFeedById(feed1Id)?.url)
                assertTrue(pollGuard.wouldLoop(feed1Id, feedNaturalKey(oldUrl)))

                // 2. Back-pointing <itunes:new-feed-url> is rejected -> falls back to verified 301
                val cycleSrcUrl = "https://cycle-src.example.com/rss.xml"
                val feed2Id = deterministicFeedId(cycleSrcUrl)
                dao.upsertFeed(
                    FeedRow(id = feed2Id, title = "Cycle", url = cycleSrcUrl, feedType = "podcast")
                )
                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = dao.getFeedById(feed2Id)!!,
                            localPeerId = "phone-1",
                            writeLock = env.database.writeLock,
                            migrationLoopGuard = pollGuard,
                        )
                        .isSuccess
                )
                assertEquals(redirectUrl, dao.getFeedById(feed2Id)?.url)

                // 3. Conflict with another subscription's feed URL skips silently without error
                val takenId = deterministicFeedId(conflictUrl)
                val conflictSrcUrl = "https://conflict-src.example.com/rss.xml"
                val conflictSrcId = deterministicFeedId(conflictSrcUrl)
                dao.upsertFeed(
                    FeedRow(id = takenId, title = "Taken", url = conflictUrl, feedType = "podcast")
                )
                dao.upsertFeed(
                    FeedRow(
                        id = conflictSrcId,
                        title = "Src",
                        url = conflictSrcUrl,
                        feedType = "podcast",
                    )
                )
                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = fetcher,
                            feed = dao.getFeedById(conflictSrcId)!!,
                            localPeerId = "phone-1",
                            writeLock = env.database.writeLock,
                            migrationLoopGuard = pollGuard,
                        )
                        .isSuccess
                )
                assertEquals(conflictSrcUrl, dao.getFeedById(conflictSrcId)?.url)
            } finally {
                env.close()
            }
        }

    @Test
    fun `podcast directory discovery resolves Apple Podcasts, Overcast, Pocket Casts and rejects Spotify or SSRF targets`() =
        runTest {
            assertEquals(
                PodcastDirectoryUrl.ApplePodcasts("123456789"),
                classifyPodcastDirectoryUrl(
                    "https://podcasts.apple.com/us/podcast/systems-show/id123456789"
                ),
            )
            assertEquals(
                PodcastDirectoryUrl.OvercastItunes("123456789"),
                classifyPodcastDirectoryUrl("https://overcast.fm/itunes123456789/systems-show"),
            )
            assertEquals(
                PodcastDirectoryUrl.OvercastShare,
                classifyPodcastDirectoryUrl("https://overcast.fm/+AbCdEfGh"),
            )
            assertEquals(
                PodcastDirectoryUrl.PocketCasts,
                classifyPodcastDirectoryUrl("https://pca.st/abc123"),
            )
            assertEquals(
                PodcastDirectoryUrl.Spotify,
                classifyPodcastDirectoryUrl("https://open.spotify.com/intl-de/show/4rOoJ6Egrf8K2I"),
            )
            assertEquals(
                "123456789",
                extractOvercastItunesIdFromHtml(
                    """<html><body><a href="/itunes123456789/show">Show</a></body></html>""",
                    "https://overcast.fm/+AbCdEfGh",
                ),
            )

            // iTunes Lookup response filtering: skips non-podcast kind & blocks private feedUrl
            assertEquals(
                ItunesLookupOutcome.NotFound,
                parseItunesLookupResponse(
                    """{"results":[{"kind":"audiobook","collectionId":123,"feedUrl":"https://pub.example.com/rss.xml"}]}""",
                    expectedAppleId = "123",
                ),
            )
            assertTrue(
                parseItunesLookupResponse(
                    """{"results":[{"kind":"podcast","collectionId":123,"feedUrl":"http://127.0.0.1/private.xml"}]}""",
                    expectedAppleId = "123",
                )
                    is ItunesLookupOutcome.SsrfBlocked
            )

            val realFeedUrl = "https://feeds.example.com/systems.xml"
            val fetcher =
                PublicWebFetcher(
                    transport =
                        HttpTransport { req ->
                            when (req.url) {
                                "https://itunes.apple.com/lookup?id=123456789&entity=podcast" ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            """{"resultCount":1,"results":[{"kind":"podcast","collectionId":123456789,"collectionName":"Systems Show","feedUrl":"$realFeedUrl"}]}""",
                                    )
                                "https://overcast.fm/+AbCdEfGh" ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            """<html><body><a href="/itunes123456789">Open Show</a></body></html>""",
                                    )
                                "https://pca.st/abc123" ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            """<html><head><link rel="alternate" type="application/rss+xml" href="$realFeedUrl"/></head><body>Pocket Casts</body></html>""",
                                    )
                                realFeedUrl ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body = podcastXmlWithNewFeedUrl("Systems Show", null),
                                    )
                                else -> HttpResponse(statusCode = 404, body = "not found")
                            }
                        }
                )

            // 1. Apple Podcasts URL -> resolves real RSS feed
            val appleDiscovered =
                discoverFeedFromUrl(
                        fetcher,
                        "https://podcasts.apple.com/us/podcast/systems-show/id123456789",
                    )
                    .getOrThrow()
            assertEquals(realFeedUrl, appleDiscovered.feedUrl)
            assertEquals(FeedType.PODCAST, appleDiscovered.resolvedFeedType)

            // 2. Overcast share URL -> resolves real RSS feed & never leaks overcast.fm as siteUrl
            val overcastDiscovered =
                discoverFeedFromUrl(fetcher, "https://overcast.fm/+AbCdEfGh").getOrThrow()
            assertEquals(realFeedUrl, overcastDiscovered.feedUrl)
            assertFalse(overcastDiscovered.siteUrl?.contains("overcast.fm") == true)

            // 3. Pocket Casts short URL -> resolves real RSS feed & never leaks pca.st as siteUrl
            val pocketDiscovered =
                discoverFeedFromUrl(fetcher, "https://pca.st/abc123").getOrThrow()
            assertEquals(realFeedUrl, pocketDiscovered.feedUrl)
            assertFalse(pocketDiscovered.siteUrl?.contains("pca.st") == true)

            // 4. Spotify -> clear actionable error message
            val spotifyResult =
                discoverFeedFromUrl(fetcher, "https://open.spotify.com/show/4rOoJ6Egrf8K2I")
            assertTrue(spotifyResult.isFailure)
            assertTrue(
                spotifyResult.exceptionOrNull()?.message?.contains("Spotify does not expose") ==
                    true
            )

            // 5. Apple Podcasts ?mt=2 & trailing reverse id<digits>
            assertEquals(
                PodcastDirectoryUrl.ApplePodcasts("987654"),
                classifyPodcastDirectoryUrl("https://itunes.apple.com/us/app/id987654?mt=2"),
            )
            assertEquals(
                PodcastDirectoryUrl.ApplePodcasts("222333"),
                classifyPodcastDirectoryUrl("https://podcasts.apple.com/us/podcast/id111/id222333"),
            )

            // 6. Overcast HTML5 DOM scraper ignores <script> `<`, comments, data-href, and handles
            // quoted `>` and unquoted href
            val trickyOvercastHtml =
                """<html><head><script>if (a < b) { x = "/itunes111111"; }</script></head><body>""" +
                    """<!-- <a href="/itunes222222">commented</a> -->""" +
                    """<a data-href="/itunes999999" href="/about">nope</a>""" +
                    """<a title="1 > 0" href="/itunes123456">Show</a></body></html>"""
            assertEquals(
                "123456",
                extractOvercastItunesIdFromHtml(trickyOvercastHtml, "https://overcast.fm/+AbCd"),
            )
            assertEquals(
                "789012",
                extractOvercastItunesIdFromHtml(
                    """<html><body><a href=/itunes789012>Unquoted</a></body></html>""",
                    "https://overcast.fm/+AbCd",
                ),
            )

            // 7. Directory-host candidate filtering: pca.st / overcast.fm with no external <link>
            //    NEVER probes https://pca.st/feed.xml or https://overcast.fm/feed.xml
            val probedUrls = CopyOnWriteArrayList<String>()
            val directoryOnlyFetcher =
                PublicWebFetcher(
                    transport =
                        HttpTransport { req ->
                            probedUrls.add(req.url)
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    "<html><head><title>Directory Page</title></head><body>No feed</body></html>",
                            )
                        }
                )
            assertTrue(
                discoverFeedFromUrl(directoryOnlyFetcher, "https://pca.st/empty123").isFailure
            )
            assertTrue(
                discoverFeedFromUrl(directoryOnlyFetcher, "https://overcast.fm/+EmptyShare")
                    .isFailure
            )
            assertFalse(probedUrls.any { it.endsWith("/feed.xml") || it.endsWith("/rss.xml") })
        }

    @Test
    fun `Google Podcasts base64 links unwrap or reject cleanly and Firefox podcast directory intents resolve end to end`() =
        runTest {
            val vsiFeedUrl =
                "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
            val vsiGoogleUrl =
                "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8?sa=X&ved=1"
            val vsiAppleUrl =
                "https://podcasts.apple.com/us/podcast/the-very-short-introductions-podcast/id1535255752"
            val vsiOvercastItunesUrl = "https://overcast.fm/itunes1535255752"
            val vsiOvercastShareUrl = "https://overcast.fm/+ABC"
            val vsiPocketCastsWebUrl = "https://pocketcasts.com/podcast/show/abc"
            val vsiPocketCastsShortUrl = "https://pca.st/abc123"

            assertNull(classifyPodcastDirectoryUrl("https://pocketcasts.com/podcast/"))
            assertNull(classifyPodcastDirectoryUrl("https://pocketcasts.com/podcasts"))
            assertNull(
                classifyPodcastDirectoryUrl("ftp://podcasts.apple.com/us/podcast/show/id1535255752")
            )
            assertEquals(
                PodcastDirectoryUrl.PocketCasts,
                classifyPodcastDirectoryUrl(vsiPocketCastsWebUrl),
            )

            val fetcher =
                PublicWebFetcher(
                    transport =
                        HttpTransport { req ->
                            when (req.url) {
                                vsiFeedUrl ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            podcastXmlWithNewFeedUrl(
                                                "Very Short Introductions",
                                                null,
                                            ),
                                    )
                                "https://itunes.apple.com/lookup?id=1535255752&entity=podcast" ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            """{"resultCount":1,"results":[{"kind":"podcast","collectionId":1535255752,"collectionName":"Very Short Introductions","feedUrl":"$vsiFeedUrl"}]}""",
                                    )
                                vsiOvercastShareUrl ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            """<html><body><a href="/itunes1535255752">Show</a></body></html>""",
                                    )
                                vsiPocketCastsWebUrl,
                                vsiPocketCastsShortUrl ->
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            """<html><head><link rel="alternate" type="application/rss+xml" href="$vsiFeedUrl"/></head><body>Pocket Casts</body></html>""",
                                    )
                                else -> HttpResponse(statusCode = 404, body = "not found")
                            }
                        }
                )

            // 1. Valid Google Podcasts base64 URL unwraps to Blubrry feed and auto-detects PODCAST
            val gpodDiscovered =
                discoverFeedFromUrl(fetcher, vsiGoogleUrl, hintedFeedType = FeedType.PODCAST)
                    .getOrThrow()
            assertEquals(vsiFeedUrl, gpodDiscovered.feedUrl)
            assertEquals(FeedType.PODCAST, gpodDiscovered.resolvedFeedType)
            assertEquals(vsiFeedUrl, validateEditedFeedUrl(vsiGoogleUrl, FeedType.PODCAST))

            // 2. Malformed, bare, and SSRF Google Podcasts URLs are rejected in discovery, edit,
            //    migration, and iTunes lookup validation
            val podRow =
                FeedRow(id = "pod-vsi", title = "VSI", url = vsiFeedUrl, feedType = "podcast")
            for (badGpod in
                listOf(
                    "https://podcasts.google.com/feed",
                    "https://podcasts.google.com/feed/",
                    "https://podcasts.google.com/feed/not-base64",
                    "https://podcasts.google.com/feed/!!!",
                    "https://podcasts.google.com/feed/aGVsbG8=",
                    "https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9mZWVkLnhtbA",
                )) {
                assertTrue(
                    discoverFeedFromUrl(fetcher, badGpod).isFailure,
                    "discoverFeedFromUrl must reject $badGpod",
                )
                assertThrows(IllegalArgumentException::class.java) {
                    validateEditedFeedUrl(badGpod, FeedType.PODCAST)
                }
                assertNull(validateFeedMigrationTargetUrl(podRow, badGpod))
            }
            assertNull(validateFeedMigrationTargetUrl(podRow, vsiGoogleUrl))
            assertEquals(
                ItunesLookupOutcome.NotFound,
                parseItunesLookupResponse(
                    """{"results":[{"kind":"podcast","collectionId":1535255752,"feedUrl":"$vsiGoogleUrl"}]}""",
                    expectedAppleId = "1535255752",
                ),
            )

            // 3. Direct Blubrry VSI RSS and Firefox-intercepted podcast directory links resolve
            //    cleanly to PODCAST both with hintedFeedType=PODCAST and with hintedFeedType=null
            val directBlubrryNoHint =
                discoverFeedFromUrl(fetcher, vsiFeedUrl, hintedFeedType = null).getOrThrow()
            assertEquals(vsiFeedUrl, directBlubrryNoHint.feedUrl)
            assertEquals(FeedType.PODCAST, directBlubrryNoHint.resolvedFeedType)

            for (directoryUrl in
                listOf(
                    vsiAppleUrl,
                    vsiOvercastItunesUrl,
                    vsiOvercastShareUrl,
                    vsiPocketCastsWebUrl,
                    vsiPocketCastsShortUrl,
                )) {
                val resolvedWithHint =
                    discoverFeedFromUrl(fetcher, directoryUrl, hintedFeedType = FeedType.PODCAST)
                        .getOrThrow()
                assertEquals(vsiFeedUrl, resolvedWithHint.feedUrl, directoryUrl)
                assertEquals(FeedType.PODCAST, resolvedWithHint.resolvedFeedType, directoryUrl)

                val resolvedNoHint =
                    discoverFeedFromUrl(fetcher, directoryUrl, hintedFeedType = null).getOrThrow()
                assertEquals(vsiFeedUrl, resolvedNoHint.feedUrl, directoryUrl)
                assertEquals(FeedType.PODCAST, resolvedNoHint.resolvedFeedType, directoryUrl)
            }
        }

    @Test
    fun `refreshFeed succeeds across 301 and itunes new-feed-url migrations, rejects HTTP redirect cycle, and preserves metadata in migrateFeedUrlForPollInTx`() =
        runTest {
            val env = TestRocheEnv(tempDir, "refresh_feed_migration.preferences_pb")
            try {
                val dao = env.database.dao()
                val old301 = "https://redir-old.example.com/feed.xml"
                val new301 = "https://redir-new.example.com/feed.xml"
                val oldItunes = "https://itunes-old.example.com/feed.xml"
                val newItunes = "https://itunes-new.example.com/feed.xml"
                val httpCycleTarget = "https://cycle-http.example.com/feed.xml"

                val transport = HttpTransport { req ->
                    when (req.url) {
                        old301 ->
                            HttpResponse(
                                statusCode = 200,
                                body = podcastXmlWithNewFeedUrl("Moved 301 Pod", null),
                                finalUrl = new301,
                                permanentRedirectUrl = new301,
                            )
                        oldItunes ->
                            HttpResponse(
                                statusCode = 200,
                                body = podcastXmlWithNewFeedUrl("Moved iTunes Pod", newItunes),
                            )
                        newItunes ->
                            HttpResponse(
                                statusCode = 200,
                                body = podcastXmlWithNewFeedUrl("Moved iTunes Pod", null),
                                finalUrl = newItunes,
                            )
                        httpCycleTarget ->
                            HttpResponse(
                                statusCode = 200,
                                body = podcastXmlWithNewFeedUrl("Bounce", null),
                                finalUrl = oldItunes,
                                permanentRedirectUrl = oldItunes,
                            )
                        else -> HttpResponse(statusCode = 404, body = "not found")
                    }
                }
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = transport,
                    )

                // 1. FeedRepository.refreshFeed succeeds cleanly on 301 migration (no URL_CHANGED
                // abort)
                val id301 = deterministicFeedId(old301)
                dao.upsertFeed(
                    FeedRow(id = id301, title = "Moved 301 Pod", url = old301, feedType = "podcast")
                )
                assertTrue(repo.feeds.refreshFeed(id301).isSuccess)
                assertEquals(new301, dao.getFeedById(id301)?.url)

                // 2. FeedRepository.refreshFeed succeeds cleanly on <itunes:new-feed-url> migration
                val idItunes = deterministicFeedId(oldItunes)
                dao.upsertFeed(
                    FeedRow(
                        id = idItunes,
                        title = "Moved iTunes Pod",
                        url = oldItunes,
                        feedType = "podcast",
                    )
                )
                assertTrue(repo.feeds.refreshFeed(idItunes).isSuccess)
                assertEquals(newItunes, dao.getFeedById(idItunes)?.url)

                // 3. A -> B -> HTTP 301 A redirect-back-to-origin cycle is rejected
                val originFeed =
                    FeedRow(
                        id = "cyc-http",
                        title = "Origin",
                        url = oldItunes,
                        feedType = "podcast",
                    )
                assertFalse(
                    verifyItunesNewFeedUrl(
                        feed = originFeed,
                        targetUrl = httpCycleTarget,
                        publicWebFetcher = PublicWebFetcher(transport = transport),
                    )
                )

                // 4. migrateFeedUrlForPollInTx preserves lastPolled/thumbnailUrl/siteUrl, heals
                // placeholder title, updates entry_identifiers, detects legacy URL conflict, and
                // skips paused/merged feeds
                val metaOldUrl = "https://meta-old.example.com/rss.xml"
                val metaNewUrl = "https://meta-new.example.com/rss.xml"
                val metaId = deterministicFeedId(metaOldUrl)
                dao.upsertFeed(
                    FeedRow(
                        id = metaId,
                        title = metaOldUrl,
                        url = metaOldUrl,
                        siteUrl = "https://meta-site.example.com",
                        feedType = "podcast",
                        lastPolled = "2026-06-01T12:00:00Z",
                        thumbnailUrl = "https://cdn.example.com/art.jpg",
                    )
                )
                val migrated =
                    env.database.inWriteTx {
                        dao.migrateFeedUrlForPollInTx(
                            feedId = metaId,
                            expectedCurrentUrl = metaOldUrl,
                            newFeedUrl = metaNewUrl,
                            nowIso = "2026-06-02T00:00:00Z",
                        )
                    }
                assertEquals(FeedPollMigrationResult.MIGRATED, migrated)
                val afterMeta = requireNotNull(dao.getFeedById(metaId))
                assertEquals(metaNewUrl, afterMeta.url)
                assertEquals(metaNewUrl, afterMeta.title)
                assertEquals("2026-06-01T12:00:00Z", afterMeta.lastPolled)
                assertEquals("https://cdn.example.com/art.jpg", afterMeta.thumbnailUrl)
                assertEquals("https://meta-site.example.com", afterMeta.siteUrl)
                assertEquals(
                    listOf(feedNaturalKey(metaNewUrl)),
                    dao.getIdentifiersForEntry(metaId)
                        .filter { it.scheme == "feed_url" }
                        .map { it.value },
                )

                // Legacy non-normalized URL conflict (uppercase scheme/host + default :443 port)
                val otherId = deterministicFeedId("https://other.example.com/rss.xml")
                dao.upsertFeed(
                    FeedRow(
                        id = otherId,
                        title = "Other",
                        url = "https://other.example.com/rss.xml",
                        feedType = "podcast",
                    )
                )
                val legacyConflict =
                    env.database.inWriteTx {
                        dao.migrateFeedUrlForPollInTx(
                            feedId = otherId,
                            expectedCurrentUrl = "https://other.example.com/rss.xml",
                            newFeedUrl = "HTTPS://META-NEW.EXAMPLE.COM:443/rss.xml",
                            nowIso = "2026-06-02T00:00:00Z",
                        )
                    }
                assertEquals(FeedPollMigrationResult.CONFLICT, legacyConflict)

                // Paused (!isActive) and merged (!mergedIntoId.isNullOrEmpty()) feeds return
                // UNCHANGED
                dao.upsertFeedSource(dao.getFeedSourceById(otherId)!!.copy(isActive = false))
                val pausedResult =
                    env.database.inWriteTx {
                        dao.migrateFeedUrlForPollInTx(
                            feedId = otherId,
                            expectedCurrentUrl = "https://other.example.com/rss.xml",
                            newFeedUrl = "https://moved-paused.example.com/rss.xml",
                            nowIso = "2026-06-02T00:00:00Z",
                        )
                    }
                assertEquals(FeedPollMigrationResult.UNCHANGED, pausedResult)

                dao.upsertFeedSource(dao.getFeedSourceById(otherId)!!.copy(isActive = true))
                dao.upsertEntry(dao.getEntryById(otherId)!!.copy(mergedIntoId = metaId))
                val mergedResult =
                    env.database.inWriteTx {
                        dao.migrateFeedUrlForPollInTx(
                            feedId = otherId,
                            expectedCurrentUrl = "https://other.example.com/rss.xml",
                            newFeedUrl = "https://moved-merged.example.com/rss.xml",
                            nowIso = "2026-06-02T00:00:00Z",
                        )
                    }
                assertEquals(FeedPollMigrationResult.UNCHANGED, mergedResult)
            } finally {
                env.close()
            }
        }

    @Test
    fun `PublicUrlRedirectInterceptor rejects blank Location and clears permanentRedirectUrl on 302-to-301 or 301-to-500`() =
        runTest {
            val observedHeaders = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()

            // Blank Location header throws IOException
            val blankLocTransport =
                buildRedirectTransport(observedHeaders) { req ->
                    mockOkResponse(req, 301, location = "   ")
                }
            assertThrows(IOException::class.java) {
                kotlinx.coroutines.runBlocking {
                    blankLocTransport.execute(
                        HttpRequest(
                            method = "GET",
                            url = "https://a.example.com/blank",
                            requirePublicIp = true,
                        )
                    )
                }
            }

            // 302 -> 301 -> 200 is NOT exclusively permanent
            val tempThenPermTransport =
                buildRedirectTransport(observedHeaders) { req ->
                    when (req.url.toString()) {
                        "https://a.example.com/t2p" ->
                            mockOkResponse(req, 302, location = "https://b.example.com/t2p")
                        "https://b.example.com/t2p" ->
                            mockOkResponse(req, 301, location = "https://c.example.com/t2p")
                        else -> mockOkResponse(req, 200)
                    }
                }
            assertNull(
                tempThenPermTransport
                    .execute(
                        HttpRequest(
                            method = "GET",
                            url = "https://a.example.com/t2p",
                            requirePublicIp = true,
                        )
                    )
                    .permanentRedirectUrl
            )

            // 301 -> 500 must NOT report permanentRedirectUrl
            val permTo500Transport =
                buildRedirectTransport(observedHeaders) { req ->
                    if (req.url.toString() == "https://a.example.com/err500") {
                        mockOkResponse(req, 301, location = "https://b.example.com/err500")
                    } else {
                        mockOkResponse(req, 500)
                    }
                }
            assertNull(
                permTo500Transport
                    .execute(
                        HttpRequest(
                            method = "GET",
                            url = "https://a.example.com/err500",
                            requirePublicIp = true,
                        )
                    )
                    .permanentRedirectUrl
            )
        }

    private fun buildRedirectTransport(
        observedHeaders: CopyOnWriteArrayList<Pair<String, Map<String, String>>>,
        handler: (okhttp3.Request) -> Response,
    ): PinnedPublicHttpTransport {
        val client =
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(PublicUrlRedirectInterceptor(isCleartextPermitted = { true }))
                .addInterceptor(
                    Interceptor { chain ->
                        val req = chain.request()
                        val hdrs = buildMap {
                            req.header("If-None-Match")?.let { put("If-None-Match", it) }
                            req.header("If-Modified-Since")?.let { put("If-Modified-Since", it) }
                        }
                        observedHeaders.add(req.url.toString() to hdrs)
                        handler(req)
                    }
                )
                .build()
        return PinnedPublicHttpTransport(client = client)
    }

    private fun mockOkResponse(
        req: okhttp3.Request,
        code: Int,
        location: String? = null,
        extraHeader: Pair<String, String>? = null,
    ): Response {
        val builder =
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .body("body".toResponseBody())
        if (location != null) builder.header("Location", location)
        if (extraHeader != null) builder.header(extraHeader.first, extraHeader.second)
        return builder.build()
    }

    private fun podcastXmlWithNewFeedUrl(title: String, newFeedUrl: String?): String {
        val newFeedTag =
            if (newFeedUrl != null) "<itunes:new-feed-url>$newFeedUrl</itunes:new-feed-url>" else ""
        return """<?xml version="1.0" encoding="UTF-8"?>""" +
            """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">""" +
            """<channel><title>$title</title><link>https://show.example.com</link>""" +
            """$newFeedTag""" +
            """<item><title>Ep 1</title><link>https://show.example.com/ep1</link>""" +
            """<enclosure url="https://cdn.example.com/ep1.mp3" type="audio/mpeg" length="1024"/>""" +
            """</item></channel></rss>"""
    }

    private companion object {
        private const val VALID_JSON_FEED =
            """{"version":"https://jsonfeed.org/version/1.1","title":"JSON Notes","home_page_url":"https://blog.example.com","items":[{"id":"1","url":"https://blog.example.com/1","title":"First JSON Post","content_text":"Hello JSON Feed"}]}"""
    }
}
