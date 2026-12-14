package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isSyncPlaceholderFeedTitle
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.discoverFeedFromUrl
import com.grayvines.roche.data.feeds.extractYoutubeChannelTitle
import com.grayvines.roche.data.feeds.parseYoutubeBrowseHtml
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.updateFeedTitleIfPlaceholderInTx
import com.grayvines.roche.data.local.updateFeedUrlGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildPeerSyncRequest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import java.io.File
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class YoutubeFeedTitleEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `realistic youtube watch html with long description and consent guard`() {
        val watchUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        val longDesc = "Watch {more} here. ".repeat(150).trim()
        val watchHtml =
            """<html><head><meta property="og:title" content="Never Gonna Give You Up">""" +
                """<script>var ytInitialPlayerResponse = {"videoDetails":{""" +
                """"videoId":"dQw4w9WgXcQ","channelId":"$CHAN_OLD",""" +
                """"shortDescription":"$longDesc",""" +
                """"thumbnail":{"thumbnails":[{"url":"https://i.ytimg.com/vi/x/0.jpg"}]},""" +
                """"author":"Rick \u0026 Friends"}};</script></head></html>"""
        assertEquals("Rick & Friends", extractYoutubeChannelTitle(watchHtml, watchUrl))

        val chanUrl = "https://www.youtube.com/@SomeChannel"
        val consentHtml =
            """<html><head><title>Before you continue to YouTube</title>""" +
                """<meta property="og:title" content="Before you continue to YouTube">""" +
                """</head><body></body></html>"""
        assertNull(extractYoutubeChannelTitle(consentHtml, chanUrl))

        val entityHtml =
            """<html><head><link rel="canonical" href="https://www.youtube.com/channel/$CHAN_OLD">""" +
                """<meta itemprop="name" content="YouTube">""" +
                """<meta itemprop="name" content="Q&amp;A - YouTube"></head></html>"""
        assertEquals("Q&A", extractYoutubeChannelTitle(entityHtml, chanUrl))
    }

    @Test
    fun `discoverFeedFromUrl on youtube watch page without channel author never leaks video og title`() =
        runTest {
            val watchUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
            val watchHtmlNoAuthor =
                """<html><head><meta property="og:title" content="Some Video Title">""" +
                    """<script>var ytInitialPlayerResponse = {"videoDetails":{""" +
                    """"videoId":"dQw4w9WgXcQ","channelId":"$CHAN_OLD"}};</script></head></html>"""
            val blankTitleAtom =
                """<?xml version="1.0" encoding="UTF-8"?>""" +
                    """<feed xmlns="http://www.w3.org/2005/Atom"><title></title></feed>"""
            val fetcher =
                PublicWebFetcher(
                    transport =
                        HttpTransport { req ->
                            if (req.url.contains("/feeds/videos.xml")) {
                                HttpResponse(200, blankTitleAtom)
                            } else {
                                HttpResponse(200, watchHtmlNoAuthor)
                            }
                        }
                )
            val discovered = discoverFeedFromUrl(fetcher, watchUrl).getOrThrow()
            assertEquals(YT_OLD_URL, discovered.feedUrl)
            assertNull(discovered.siteTitle)
        }

    @Test
    fun `browse page title cleaning and playlist preference`() {
        val now = Instant.parse("2026-12-01T00:00:00Z")
        val suffixHtml =
            """<html><body><script>var ytInitialData = {""" +
                """"metadata":{"channelMetadataRenderer":{"title":"3Blue1Brown - YouTube"}},""" +
                """"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[""" +
                """{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[]}}}}""" +
                """]}}};</script></body></html>"""
        assertEquals("3Blue1Brown", parseYoutubeBrowseHtml(suffixHtml, now).channelTitle)

        val genericHtml =
            """<html><body><script>var ytInitialData = {""" +
                """"metadata":{"channelMetadataRenderer":{"title":"YouTube"}},""" +
                """"header":{"pageHeaderRenderer":{"pageTitle":"YouTube Channel"}},""" +
                """"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[""" +
                """{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[]}}}}""" +
                """]}}};</script></body></html>"""
        assertNull(parseYoutubeBrowseHtml(genericHtml, now).channelTitle)

        val playlistHtml =
            """<html><body><script>var ytInitialData = {""" +
                """"metadata":{"channelMetadataRenderer":{"title":"Channel Name"},""" +
                """"playlistMetadataRenderer":{"title":"Linear Algebra Series"}},""" +
                """"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[""" +
                """{"tabRenderer":{"selected":true,"content":{"sectionListRenderer":{"contents":[]}}}}""" +
                """]}}};</script></body></html>"""
        assertEquals(
            "Linear Algebra Series",
            parseYoutubeBrowseHtml(playlistHtml, now, isPlaylist = true).channelTitle,
        )
    }

    @Test
    fun `multipage youtube backfill propagates healed channel author to continuation pages`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_backfill_p2.preferences_pb")
            val feedId = deterministicFeedId(YT_OLD_URL)
            try {
                val dao = env.database.dao()
                seedUntitledYoutubeFeed(dao, feedId, YT_OLD_URL, CHAN_OLD)
                val transport = HttpTransport { req ->
                    if (req.url.contains("/youtubei/v1/browse")) {
                        HttpResponse(200, PAGE_TWO_CONTINUATION_JSON)
                    } else {
                        HttpResponse(200, PAGE_ONE_WITH_CONT_HTML)
                    }
                }
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = transport,
                    )
                val result = repo.feeds.backfillYoutubeFeed(feedId, maxPages = 2)
                assertEquals(2, result.pagesFetched)
                assertEquals(2, result.inserted)
                val items = dao.getItemsForFeed(feedId, YT_OLD_URL).associateBy { it.title }
                assertEquals("3Blue1Brown", items["Page One Video"]?.author)
                assertEquals("3Blue1Brown", items["Page Two Video"]?.author)
            } finally {
                env.close()
            }
        }

    @Test
    fun `placeholder title healer preserves custom entry title and poll failure preserves real source title`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_preserve_real.preferences_pb")
            val feedId = deterministicFeedId(YT_OLD_URL)
            try {
                val dao = env.database.dao()
                seedUntitledYoutubeFeed(dao, feedId, YT_OLD_URL, CHAN_OLD)
                dao.upsertEntry(dao.getEntryById(feedId)!!.copy(title = "My Custom Channel"))

                val healed =
                    env.database.inWriteTx {
                        dao.updateFeedTitleIfPlaceholderInTx(
                            feedId = feedId,
                            title = "Upstream Channel",
                            nowIso = "2026-12-01T00:00:00Z",
                            markDirty = true,
                        )
                    }
                assertTrue(healed)
                assertEquals("My Custom Channel", dao.getFeedSourceById(feedId)!!.feedTitle)
                assertEquals("My Custom Channel", dao.getEntryById(feedId)!!.title)

                // If entry.title is poisoned while source.feedTitle is real, poll failure preserves
                // source.feedTitle
                dao.upsertEntry(dao.getEntryById(feedId)!!.copy(title = YT_OLD_URL))
                val failFetcher =
                    PublicWebFetcher(transport = HttpTransport { HttpResponse(503, "Down") })
                assertTrue(
                    LocalFeedPoller.pollFeed(
                            dao = dao,
                            publicWebFetcher = failFetcher,
                            feed = dao.getFeedById(feedId)!!,
                            localPeerId = "phone-1",
                            writeLock = env.database.writeLock,
                        )
                        .isFailure
                )
                assertEquals("My Custom Channel", dao.getFeedSourceById(feedId)!!.feedTitle)
                assertEquals("My Custom Channel", dao.getEntryById(feedId)!!.title)
            } finally {
                env.close()
            }
        }

    @Test
    fun `url change clears old youtube placeholder and forwards discovered handle title`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_url_change.preferences_pb")
            val feedId = deterministicFeedId(YT_OLD_URL)
            try {
                val dao = env.database.dao()
                seedUntitledYoutubeFeed(dao, feedId, YT_OLD_URL, CHAN_OLD)
                dao.upsertFeedSource(dao.getFeedSourceById(feedId)!!.copy(feedTitle = YT_OLD_URL))

                // Direct URL edit clears old poisoned feedTitle instead of stranding UC_OLD
                assertTrue(dao.updateFeedUrlGraph(feedId, YT_NEW_URL, markDirty = true))
                assertNull(dao.getFeedSourceById(feedId)!!.feedTitle)
                assertEquals(
                    "https://www.youtube.com/channel/$CHAN_NEW",
                    dao.getEntryById(feedId)!!.title,
                )

                // Handle-based URL edit forwards discovered channel title
                assertTrue(
                    dao.updateFeedUrlGraph(
                        feedId = feedId,
                        newFeedUrl = YT_OLD_URL,
                        markDirty = true,
                        discoveredTitle = "3Blue1Brown",
                    )
                )
                assertEquals("3Blue1Brown", dao.getFeedSourceById(feedId)!!.feedTitle)
                assertEquals("3Blue1Brown", dao.getEntryById(feedId)!!.title)
            } finally {
                env.close()
            }
        }

    @Test
    fun `sync converges LWW rename over newer entry hlc`() = runTest {
        val env = TestRocheEnv(tempDir, "yt_sync_lww.preferences_pb")
        val ytFeedId = deterministicFeedId(YT_OLD_URL)
        try {
            val dao = env.database.dao()
            val t1 = HlcTimestamp.create(1_780_000_100_000L, 1, "server").encode()
            val t2 = HlcTimestamp.create(1_780_000_200_000L, 1, "server").encode()
            val t3 = HlcTimestamp.create(1_780_000_300_000L, 1, "phone-1").encode()

            dao.upsertFeed(
                FeedRow(
                    id = ytFeedId,
                    title = "3Blue1Brown",
                    url = YT_OLD_URL,
                    siteUrl = "https://www.youtube.com/channel/$CHAN_OLD",
                    feedType = "youtube",
                    hlc = t1,
                ),
                markDirty = false,
                hlcOverride = t1,
            )
            dao.upsertEntry(
                dao.getEntryById(ytFeedId)!!.copy(
                    thumbnailUrl = "https://yt3.googleusercontent.com/a.jpg",
                    hlc = t3,
                )
            )
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response = ytSyncResponse(2L, ytFeedId, "Math Videos", t2, t2),
            )
            assertEquals("Math Videos", dao.getFeedSourceById(ytFeedId)!!.feedTitle)
            assertEquals("Math Videos", dao.getFeedById(ytFeedId)!!.title)

            // When a feed rename HLC is >= entry HLC, entries.title also aligns
            val t4 = HlcTimestamp.create(1_780_000_400_000L, 1, "server").encode()
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response = ytSyncResponse(3L, ytFeedId, "Applied Math", t2, t4),
            )
            assertEquals("Applied Math", dao.getFeedSourceById(ytFeedId)!!.feedTitle)
            assertEquals("Applied Math", dao.getEntryById(ytFeedId)!!.title)
        } finally {
            env.close()
        }
    }

    private fun ytSyncResponse(
        syncSeq: Long,
        feedId: String,
        title: String,
        entryHlc: String,
        fsHlc: String,
    ): PeerSyncResponseDto =
        PeerSyncResponseDto(
            syncSeq = syncSeq,
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = feedId,
                        kind = "channel",
                        title = title,
                        url = "https://www.youtube.com/channel/$CHAN_OLD",
                        hlc = entryHlc,
                        feedSource =
                            SyncFeedSourceDto(
                                feedUrl = YT_OLD_URL,
                                sourceType = "youtube",
                                feedTitle = title,
                                hlc = fsHlc,
                            ),
                    )
                ),
        )

    @Test
    fun `outgoing sync strips legacy poisoned URL from feedTitle`() = runTest {
        val env = TestRocheEnv(tempDir, "yt_sync_out.preferences_pb")
        val ytFeedId = deterministicFeedId(YT_OLD_URL)
        try {
            val dao = env.database.dao()
            seedUntitledYoutubeFeed(dao, ytFeedId, YT_OLD_URL, CHAN_OLD)
            dao.upsertFeedSource(
                dao.getFeedSourceById(ytFeedId)!!.copy(
                    feedTitle = YT_OLD_URL,
                    isLocalDirty = true,
                )
            )
            val outgoing =
                buildPeerSyncRequest(
                    dao = dao,
                    config = PeerSyncRequestConfig(peerId = "phone-1", deviceName = "Pixel"),
                )
            val sentFeed = outgoing.entries.single { it.id == ytFeedId }
            assertNull(sentFeed.feedSource!!.feedTitle)
        } finally {
            env.close()
        }
    }

    @Test
    fun `sync converges explicit LWW rename to domain name and rejects malformed host placeholder`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_sync_domain.preferences_pb")
            val rssUrl = "https://lobste.rs/rss"
            val rssFeedId = deterministicFeedId(rssUrl)
            try {
                assertFalse(isSyncPlaceholderFeedTitle("lobste.rs", rssUrl))
                assertTrue(isPlaceholderFeedTitle("lobste.rs", rssUrl))
                assertTrue(isUrlPlaceholderFeedTitle("http://lobste.rs/rss", rssUrl))
                assertFalse(isPlaceholderFeedTitle("Saved Link", "not-a-valid-url"))

                val dao = env.database.dao()
                val t1 = HlcTimestamp.create(1_780_000_100_000L, 1, "server").encode()
                val t2 = HlcTimestamp.create(1_780_000_200_000L, 1, "server").encode()
                dao.upsertFeed(
                    FeedRow(
                        id = rssFeedId,
                        title = "Lobsters",
                        url = rssUrl,
                        siteUrl = null,
                        feedType = "rss",
                        hlc = t1,
                    ),
                    markDirty = false,
                    hlcOverride = t1,
                )
                val domainRenameResp =
                    PeerSyncResponseDto(
                        syncSeq = 3L,
                        entries =
                            listOf(
                                SyncEntryRecordDto(
                                    id = rssFeedId,
                                    kind = "publication",
                                    title = "lobste.rs",
                                    url = rssUrl,
                                    hlc = t2,
                                    feedSource =
                                        SyncFeedSourceDto(
                                            feedUrl = rssUrl,
                                            sourceType = "rss",
                                            feedTitle = "lobste.rs",
                                            hlc = t2,
                                        ),
                                )
                            ),
                    )
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    response = domainRenameResp,
                )
                assertEquals("lobste.rs", dao.getFeedSourceById(rssFeedId)!!.feedTitle)
                assertEquals("lobste.rs", dao.getEntryById(rssFeedId)!!.title)
            } finally {
                env.close()
            }
        }

    @Test
    fun `synced url change clears old host fallback on both feedSource and entry`() = runTest {
        val env = TestRocheEnv(tempDir, "yt_sync_url_host.preferences_pb")
        val oldUrl = "https://old.example.com/rss"
        val newUrl = "https://new.other.org/rss"
        val feedId = deterministicFeedId(oldUrl)
        try {
            val dao = env.database.dao()
            val t1 = HlcTimestamp.create(1_780_000_100_000L, 1, "server").encode()
            val t2 = HlcTimestamp.create(1_780_000_200_000L, 1, "server").encode()
            dao.upsertFeed(
                FeedRow(
                    id = feedId,
                    title = "old.example.com",
                    url = oldUrl,
                    siteUrl = null,
                    feedType = "rss",
                    hlc = t1,
                ),
                markDirty = false,
                hlcOverride = t1,
            )
            val movedResp =
                PeerSyncResponseDto(
                    syncSeq = 4L,
                    entries =
                        listOf(
                            SyncEntryRecordDto(
                                id = feedId,
                                kind = "publication",
                                title = newUrl,
                                url = newUrl,
                                hlc = t2,
                                feedSource =
                                    SyncFeedSourceDto(
                                        feedUrl = newUrl,
                                        sourceType = "rss",
                                        feedTitle = null,
                                        hlc = t2,
                                    ),
                            )
                        ),
                )
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                response = movedResp,
            )
            assertNull(dao.getFeedSourceById(feedId)!!.feedTitle)
            assertEquals(newUrl, dao.getEntryById(feedId)!!.title)
            assertEquals(newUrl, dao.getFeedById(feedId)!!.title)
        } finally {
            env.close()
        }
    }

    private suspend fun seedUntitledYoutubeFeed(
        dao: com.grayvines.roche.data.local.RocheDao,
        feedId: String,
        feedUrl: String,
        channelId: String,
    ) {
        val hlc = HlcTimestamp.create(1_780_000_000_000L, 1, "server").encode()
        dao.upsertFeed(
            FeedRow(
                id = feedId,
                title = feedUrl,
                url = feedUrl,
                siteUrl = "https://www.youtube.com/channel/$channelId",
                feedType = "youtube",
                hlc = hlc,
            ),
            markDirty = false,
            hlcOverride = hlc,
        )
    }
}

private const val CHAN_OLD = "UCYO_jab_esuFRV4b17AJtAw"
private const val CHAN_NEW = "UCuAXFkgsw1L7xaCfnd5JJOw"
private const val YT_OLD_URL = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_OLD"
private const val YT_NEW_URL = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_NEW"

private const val PAGE_ONE_WITH_CONT_HTML =
    """<html><head><script>ytcfg.set({"INNERTUBE_API_KEY":"AIzaTestKey123","INNERTUBE_CLIENT_VERSION":"2.20260415.01.00"});</script></head><body><script>var ytInitialData = {
        "metadata":{"channelMetadataRenderer":{"title":"3Blue1Brown"}},
        "contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[
            {"richItemRenderer":{"content":{"videoRenderer":{"videoId":"pageOne0001","title":{"simpleText":"Page One Video"},"publishedTimeText":{"simpleText":"1 week ago"},"lengthText":{"simpleText":"10:00"}}}}},
            {"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"NEXT_PAGE_TOKEN_1"}}}}
        ]}}}}]}}
    };</script></body></html>"""

private const val PAGE_TWO_CONTINUATION_JSON =
    """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[
        {"richItemRenderer":{"content":{"videoRenderer":{"videoId":"pageTwo0002","title":{"simpleText":"Page Two Video"},"publishedTimeText":{"simpleText":"2 weeks ago"},"lengthText":{"simpleText":"12:00"}}}}}
    ]}}]}"""
