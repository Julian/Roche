@file:Suppress("StringLiteralDuplication", "MagicNumber")

package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.isPlaceholderFeedTitle
import com.grayvines.roche.core.isUrlPlaceholderFeedTitle
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.ParsedOpmlOutline
import com.grayvines.roche.data.feeds.extractYoutubeChannelTitle
import com.grayvines.roche.data.feeds.importOpmlOutlinesInDao
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.FeedType
import java.io.File
import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class YoutubeFeedTitleHealingTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `placeholder feed title helpers match server semantics`() {
        assertTrue(isUrlPlaceholderFeedTitle("", YT_FEED_URL))
        assertTrue(isUrlPlaceholderFeedTitle(YT_FEED_URL, YT_FEED_URL))
        assertTrue(
            isUrlPlaceholderFeedTitle("https://www.youtube.com/channel/$CHAN_ID", YT_FEED_URL)
        )
        assertTrue(isUrlPlaceholderFeedTitle(CHAN_ID, YT_FEED_URL))
        assertTrue(isUrlPlaceholderFeedTitle("YouTube Channel", YT_FEED_URL))
        assertTrue(isUrlPlaceholderFeedTitle("YouTube Playlist", PL_FEED_URL))
        assertTrue(
            isUrlPlaceholderFeedTitle(
                "https://www.youtube.com/playlist?list=$PLAYLIST_ID",
                PL_FEED_URL,
            )
        )

        assertFalse(isUrlPlaceholderFeedTitle("youtube.com", YT_FEED_URL))
        assertTrue(isPlaceholderFeedTitle("youtube.com", YT_FEED_URL))
        assertTrue(isPlaceholderFeedTitle("www.youtube.com", YT_FEED_URL))
        assertTrue(isPlaceholderFeedTitle(YT_FEED_URL, YT_FEED_URL))
        assertFalse(isPlaceholderFeedTitle("3Blue1Brown", YT_FEED_URL))
    }

    @Test
    fun `local poll failure does not poison feedTitle and subsequent poll heals URL title`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_poll_heal.preferences_pb")
            val feedId = deterministicFeedId(YT_FEED_URL)
            try {
                val dao = env.database.dao()
                seedServerSyncedUntitledFeed(dao, feedId)

                val failFetcher =
                    PublicWebFetcher(
                        transport = HttpTransport { HttpResponse(500, "Upstream error") }
                    )
                val failed =
                    LocalFeedPoller.pollFeed(
                        dao = dao,
                        publicWebFetcher = failFetcher,
                        feed = dao.getFeedById(feedId)!!,
                        localPeerId = "phone-1",
                        writeLock = env.database.writeLock,
                    )
                assertTrue(failed.isFailure)
                assertNull(
                    dao.getFeedSourceById(feedId)!!.feedTitle,
                    "failed poll must not copy placeholder URL into feed_sources.feedTitle",
                )

                val okFetcher =
                    PublicWebFetcher(
                        transport =
                            HttpTransport {
                                HttpResponse(
                                    200,
                                    SAMPLE_YT_ATOM,
                                    mapOf("Content-Type" to "application/atom+xml"),
                                )
                            }
                    )
                val succeeded =
                    LocalFeedPoller.pollFeed(
                        dao = dao,
                        publicWebFetcher = okFetcher,
                        feed = dao.getFeedById(feedId)!!,
                        localPeerId = "phone-1",
                        writeLock = env.database.writeLock,
                    )
                assertTrue(succeeded.isSuccess)
                assertEquals("3Blue1Brown", dao.getFeedById(feedId)!!.title)
                assertEquals("3Blue1Brown", dao.getFeedSourceById(feedId)!!.feedTitle)
                assertEquals("3Blue1Brown", dao.getEntryById(feedId)!!.title)
                assertTrue(dao.getFeedSourceById(feedId)!!.isLocalDirty)
            } finally {
                env.close()
            }
        }

    @Test
    fun `local poll heals legacy poisoned feedTitle and preserves custom titles`() = runTest {
        val env = TestRocheEnv(tempDir, "yt_poll_poison.preferences_pb")
        val feedId = deterministicFeedId(YT_FEED_URL)
        try {
            val dao = env.database.dao()
            seedServerSyncedUntitledFeed(dao, feedId)
            // Simulate legacy poisoned local DB row where feedTitle was set to the raw URL
            dao.upsertFeedSource(dao.getFeedSourceById(feedId)!!.copy(feedTitle = YT_FEED_URL))

            val fetcher =
                PublicWebFetcher(transport = HttpTransport { HttpResponse(200, SAMPLE_YT_ATOM) })
            assertTrue(
                LocalFeedPoller.pollFeed(
                        dao = dao,
                        publicWebFetcher = fetcher,
                        feed = dao.getFeedById(feedId)!!,
                        localPeerId = "phone-1",
                        writeLock = env.database.writeLock,
                    )
                    .isSuccess
            )
            assertEquals("3Blue1Brown", dao.getFeedById(feedId)!!.title)
            assertEquals("3Blue1Brown", dao.getFeedSourceById(feedId)!!.feedTitle)

            // Subsequent poll with different upstream title preserves existing real title
            val renamedFetcher =
                PublicWebFetcher(
                    transport =
                        HttpTransport {
                            HttpResponse(200, SAMPLE_YT_ATOM.replace("3Blue1Brown", "Other Name"))
                        }
                )
            assertTrue(
                LocalFeedPoller.pollFeed(
                        dao = dao,
                        publicWebFetcher = renamedFetcher,
                        feed = dao.getFeedById(feedId)!!,
                        localPeerId = "phone-1",
                        writeLock = env.database.writeLock,
                    )
                    .isSuccess
            )
            assertEquals("3Blue1Brown", dao.getFeedById(feedId)!!.title)
        } finally {
            env.close()
        }
    }

    @Test
    fun `peer sync strips URL placeholder feedTitle and heals mismatched YouTube entry title`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_sync_heal.preferences_pb")
            val feedId = deterministicFeedId(YT_FEED_URL)
            try {
                val dao = env.database.dao()
                val highHlc = HlcTimestamp.create(1_780_000_200_000L, 1, "phone-1").encode()
                val lowHlc = HlcTimestamp.create(1_780_000_050_000L, 1, "server").encode()

                // Local DB has server-created YouTube entry (title = feedUrl, url = /channel/UC...)
                // with a higher HLC than the incoming server update.
                seedServerSyncedUntitledFeed(dao, feedId, hlc = highHlc)
                dao.upsertFeedSource(
                    dao.getFeedSourceById(feedId)!!.copy(feedTitle = YT_FEED_URL, hlc = highHlc)
                )

                val realFromServer = makeSyncFeedResponse(2L, feedId, "3Blue1Brown", lowHlc)
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    response = realFromServer,
                )
                assertEquals("3Blue1Brown", dao.getFeedById(feedId)!!.title)
                assertEquals("3Blue1Brown", dao.getEntryById(feedId)!!.title)
                assertEquals("3Blue1Brown", dao.getFeedSourceById(feedId)!!.feedTitle)

                // A newer HLC carrying a URL placeholder MUST NOT overwrite the real title
                val newerHlc = HlcTimestamp.create(1_780_000_500_000L, 1, "legacy-peer").encode()
                val poisonedFromPeer = makeSyncFeedResponse(3L, feedId, YT_FEED_URL, newerHlc)
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    response = poisonedFromPeer,
                )
                assertEquals("3Blue1Brown", dao.getFeedById(feedId)!!.title)
                assertEquals("3Blue1Brown", dao.getFeedSourceById(feedId)!!.feedTitle)
            } finally {
                env.close()
            }
        }

    @Test
    fun `youtube backfill heals URL placeholder feed title and uses real channel author`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_backfill_title.preferences_pb")
            val feedId = deterministicFeedId(YT_FEED_URL)
            try {
                val dao = env.database.dao()
                seedServerSyncedUntitledFeed(dao, feedId)
                val transport = HttpTransport { req ->
                    assertEquals("https://www.youtube.com/channel/$CHAN_ID/videos", req.url)
                    HttpResponse(200, SAMPLE_BROWSE_HTML)
                }
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = transport,
                    )
                val result = repo.backfillYoutubeFeed(feedId)
                assertEquals(1, result.inserted)
                assertEquals("3Blue1Brown", dao.getFeedById(feedId)!!.title)
                assertEquals("3Blue1Brown", dao.getFeedSourceById(feedId)!!.feedTitle)
                val item = dao.getItemsForFeed(feedId, YT_FEED_URL).single()
                assertEquals("3Blue1Brown", item.author)
                assertEquals("3Blue1Brown", item.feedTitle)
            } finally {
                env.close()
            }
        }

    @Test
    fun `extractYoutubeChannelTitle differentiates channel and video pages and OPML strips URL title`() =
        runTest {
            val chanUrl = "https://www.youtube.com/@3Blue1Brown"
            val chanHtml =
                """<html><head><link rel="canonical" href="https://www.youtube.com/channel/$CHAN_ID">""" +
                    """<meta property="og:title" content="3Blue1Brown - YouTube"></head></html>"""
            assertEquals(
                "3Blue1Brown",
                extractYoutubeChannelTitle(Jsoup.parse(chanHtml, chanUrl), chanHtml, chanUrl),
            )

            val watchUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
            val watchHtml =
                """<html><head><meta property="og:title" content="Video Title Not Channel">""" +
                    """<script>var p = {"videoDetails":{"author":"Rick Astley","channelId":"$CHAN_ID"}};</script>""" +
                    """</head></html>"""
            assertEquals(
                "Rick Astley",
                extractYoutubeChannelTitle(Jsoup.parse(watchHtml, watchUrl), watchHtml, watchUrl),
            )

            val env = TestRocheEnv(tempDir, "yt_opml_url_title.preferences_pb")
            try {
                val dao = env.database.dao()
                val imported =
                    env.database.inWriteTx {
                        importOpmlOutlinesInDao(
                            dao = dao,
                            outlines =
                                listOf(
                                    ParsedOpmlOutline(
                                        feedType = FeedType.YOUTUBE,
                                        xmlUrl = YT_FEED_URL,
                                        title = YT_FEED_URL,
                                    )
                                ),
                            nodeId = "phone-1",
                        )
                    }
                assertEquals(1, imported)
                val feedId = deterministicFeedId(YT_FEED_URL)
                assertNull(dao.getFeedSourceById(feedId)!!.feedTitle)
            } finally {
                env.close()
            }
        }

    private fun makeSyncFeedResponse(
        syncSeq: Long,
        feedId: String,
        title: String,
        hlc: String,
    ): PeerSyncResponseDto =
        PeerSyncResponseDto(
            syncSeq = syncSeq,
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = feedId,
                        kind = "channel",
                        title = title,
                        url = "https://www.youtube.com/channel/$CHAN_ID",
                        hlc = hlc,
                        feedSource =
                            SyncFeedSourceDto(
                                feedUrl = YT_FEED_URL,
                                sourceType = "youtube",
                                feedTitle = title,
                                hlc = hlc,
                            ),
                    )
                ),
        )

    private suspend fun seedServerSyncedUntitledFeed(
        dao: com.grayvines.roche.data.local.RocheDao,
        feedId: String,
        hlc: String = HlcTimestamp.create(1_780_000_000_000L, 1, "server").encode(),
    ) {
        dao.upsertFeed(
            FeedRow(
                id = feedId,
                title = YT_FEED_URL,
                url = YT_FEED_URL,
                siteUrl = "https://www.youtube.com/channel/$CHAN_ID",
                feedType = "youtube",
                hlc = hlc,
            ),
            markDirty = false,
            hlcOverride = hlc,
        )
    }
}

private const val CHAN_ID = "UCYO_jab_esuFRV4b17AJtAw"
private const val PLAYLIST_ID = "PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab"
private const val YT_FEED_URL = "https://www.youtube.com/feeds/videos.xml?channel_id=$CHAN_ID"
private const val PL_FEED_URL = "https://www.youtube.com/feeds/videos.xml?playlist_id=$PLAYLIST_ID"

private const val SAMPLE_YT_ATOM =
    """<?xml version="1.0" encoding="UTF-8"?>
    <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
      <title>3Blue1Brown</title>
      <entry>
        <yt:videoId>longVid0001</yt:videoId>
        <title>Essence of Linear Algebra</title>
        <link rel="alternate" href="https://www.youtube.com/watch?v=longVid0001"/>
        <published>2026-11-20T12:00:00Z</published>
      </entry>
    </feed>"""

private const val SAMPLE_BROWSE_HTML =
    """<html><body><script>var ytInitialData = {
        "metadata": {"channelMetadataRenderer": {"title": "3Blue1Brown"}},
        "contents": {"twoColumnBrowseResultsRenderer": {"tabs": [{
            "tabRenderer": {"selected": true, "content": {"richGridRenderer": {"contents": [{
                "richItemRenderer": {"content": {"videoRenderer": {
                    "videoId": "backfill001",
                    "title": {"runs": [{"text": "Linear Algebra Backfill"}]},
                    "publishedTimeText": {"simpleText": "2 weeks ago"},
                    "lengthText": {"simpleText": "15:33"}
                }}}
            }]}}}
        }]}}
    };</script></body></html>"""
