package com.grayvines.roche.data

import com.grayvines.roche.core.buildYoutubePlaylistFeedUrl
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.updateFeedThumbnailIfMissingInTx
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.FeedItem
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class YoutubeChannelAvatarTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `FeedItem faviconUrl prefers safe HTTPS thumbnailUrl with origin fallback`() {
        val withAvatar =
            sampleFeedItem(thumbnailUrl = "  https://yt3.googleusercontent.com/chan=s900  ")
        assertEquals("https://yt3.googleusercontent.com/chan=s900", withAvatar.faviconUrl)
        assertEquals("https://www.youtube.com/favicon.ico", withAvatar.fallbackFaviconUrl)
        assertEquals(
            listOf(
                "https://yt3.googleusercontent.com/chan=s900",
                "https://www.youtube.com/favicon.ico",
                "https://www.youtube.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/youtube.com.ico",
            ),
            withAvatar.faviconCandidates,
        )

        val upperScheme = sampleFeedItem(thumbnailUrl = "HTTPS://yt3.googleusercontent.com/cap")
        assertEquals("https://yt3.googleusercontent.com/cap", upperScheme.faviconUrl)
        assertEquals("https://www.youtube.com/favicon.ico", upperScheme.fallbackFaviconUrl)

        for (unsafe in
            listOf(null, "", "   ", "http://yt3.googleusercontent.com/a", "javascript:1")) {
            val feed = sampleFeedItem(thumbnailUrl = unsafe)
            assertEquals("https://www.youtube.com/favicon.ico", feed.faviconUrl)
            assertEquals("https://www.youtube.com/apple-touch-icon.png", feed.fallbackFaviconUrl)
            assertEquals(
                listOf(
                    "https://www.youtube.com/favicon.ico",
                    "https://www.youtube.com/apple-touch-icon.png",
                    "https://icons.duckduckgo.com/ip3/youtube.com.ico",
                ),
                feed.faviconCandidates,
            )
        }
    }

    @Test
    fun `InboxEntry faviconUrl prefers safe HTTPS feedThumbnailUrl with origin fallback`() {
        val withAvatar =
            sampleInboxEntry(feedThumbnailUrl = "https://yt3.googleusercontent.com/chan=s900")
        assertEquals("https://yt3.googleusercontent.com/chan=s900", withAvatar.faviconUrl)
        assertEquals("https://www.youtube.com/favicon.ico", withAvatar.fallbackFaviconUrl)

        for (unsafe in
            listOf(null, "", "  ", "http://yt3.googleusercontent.com/a", "data:image/png")) {
            val entry = sampleInboxEntry(feedThumbnailUrl = unsafe)
            assertEquals("https://www.youtube.com/favicon.ico", entry.faviconUrl)
            assertEquals("https://www.youtube.com/apple-touch-icon.png", entry.fallbackFaviconUrl)
            assertEquals(
                listOf(
                    "https://www.youtube.com/favicon.ico",
                    "https://www.youtube.com/apple-touch-icon.png",
                    "https://icons.duckduckgo.com/ip3/youtube.com.ico",
                ),
                entry.faviconCandidates,
            )
        }
    }

    @Test
    fun `EntityMappers maps FeedRow thumbnailUrl and InboxItemRow feedThumbnailUrl`() {
        val feedRow =
            FeedRow(
                id = "feed-1",
                title = "3Blue1Brown",
                url = YT_CHANNEL_FEED_URL,
                siteUrl = "https://www.youtube.com/channel/$TEST_CHANNEL_ID",
                feedType = "youtube",
                thumbnailUrl = SAMPLE_AVATAR_URL,
            )
        val itemRow =
            sampleInboxRow(id = "vid-1", feedId = "feed-1", feedThumbnailUrl = SAMPLE_AVATAR_URL)

        val snapshot =
            buildSnapshot(
                items = listOf(itemRow),
                feeds = listOf(feedRow),
                tags = emptyList(),
                itemTags = emptyList(),
            )
        val mappedFeed = snapshot.feeds.single()
        val mappedEntry = snapshot.entries.single()

        assertEquals(SAMPLE_AVATAR_URL, mappedFeed.thumbnailUrl)
        assertEquals(SAMPLE_AVATAR_URL, mappedFeed.faviconUrl)
        assertEquals(SAMPLE_AVATAR_URL, mappedEntry.feedThumbnailUrl)
        assertEquals(SAMPLE_AVATAR_URL, mappedEntry.faviconUrl)
    }

    @Test
    fun `updateFeedThumbnailIfMissingInTx ticks HLC, marks dirty, and preserves existing`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_avatar_dao.preferences_pb")
            val feedId = deterministicFeedId(YT_CHANNEL_FEED_URL)
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(feedId, "Main Channel", YT_CHANNEL_FEED_URL, null, "youtube"),
                    markDirty = false,
                )
                val initialEntry = dao.getEntryById(feedId)!!
                assertNull(initialEntry.thumbnailUrl)
                assertFalse(initialEntry.isLocalDirty)

                val updated =
                    env.database.inWriteTx {
                        dao.updateFeedThumbnailIfMissingInTx(
                            feedId = feedId,
                            thumbnailUrl = "  $SAMPLE_AVATAR_URL  ",
                            nowIso = "2026-06-01T12:00:00Z",
                            nodeId = "android-test",
                        )
                    }
                assertTrue(updated)

                val afterFill = dao.getEntryById(feedId)!!
                assertEquals(SAMPLE_AVATAR_URL, afterFill.thumbnailUrl)
                assertEquals("2026-06-01T12:00:00Z", afterFill.updatedAt)
                assertTrue(afterFill.isLocalDirty)
                assertNotEquals(initialEntry.hlc, afterFill.hlc)

                val overwritten =
                    env.database.inWriteTx {
                        dao.updateFeedThumbnailIfMissingInTx(
                            feedId = feedId,
                            thumbnailUrl = OTHER_AVATAR_URL,
                            nowIso = "2026-06-02T00:00:00Z",
                            nodeId = "android-test",
                        )
                    }
                assertFalse(overwritten)
                val afterNoop = dao.getEntryById(feedId)!!
                assertEquals(SAMPLE_AVATAR_URL, afterNoop.thumbnailUrl)
                assertEquals(afterFill.hlc, afterNoop.hlc)
            } finally {
                env.close()
            }
        }

    @Test
    fun `updateFeedThumbnailIfMissingInTx rejects non-HTTPS, loopback, credentialed, and missing feeds`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_avatar_dao_reject.preferences_pb")
            val feedId = deterministicFeedId(YT_CHANNEL_FEED_URL)
            try {
                val dao = env.database.dao()
                dao.upsertFeed(
                    FeedRow(feedId, "Main Channel", YT_CHANNEL_FEED_URL, null, "youtube"),
                    markDirty = false,
                )
                val rejectedUrls =
                    listOf(
                        "http://yt3.googleusercontent.com/insecure.jpg",
                        "https://127.0.0.1/avatar.jpg",
                        "https://user:pass@yt3.googleusercontent.com/a.jpg",
                        "   ",
                    )
                val anyUpdated =
                    env.database.inWriteTx {
                        rejectedUrls.any { bad ->
                            dao.updateFeedThumbnailIfMissingInTx(
                                feedId = feedId,
                                thumbnailUrl = bad,
                                nowIso = "2026-06-01T12:00:00Z",
                                nodeId = "android-test",
                            )
                        } ||
                            dao.updateFeedThumbnailIfMissingInTx(
                                feedId = "missing-feed-id",
                                thumbnailUrl = SAMPLE_AVATAR_URL,
                                nowIso = "2026-06-01T12:00:00Z",
                                nodeId = "android-test",
                            )
                    }
                assertFalse(anyUpdated)
                val entry = dao.getEntryById(feedId)!!
                assertNull(entry.thumbnailUrl)
                assertFalse(entry.isLocalDirty)
            } finally {
                env.close()
            }
        }

    @Test
    fun `channel backfill auto-fills missing avatar and projects it onto FeedItem and InboxEntry`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_avatar_backfill_fill.preferences_pb")
            val feedId = deterministicFeedId(YT_CHANNEL_FEED_URL)
            val transport = HttpTransport { req ->
                if (req.url == YT_CHANNEL_VIDEOS_URL) {
                    HttpResponse(200, CHANNEL_HTML_WITH_AVATAR)
                } else {
                    HttpResponse(404, "not found")
                }
            }
            try {
                val dao = env.database.dao()
                val repo = mockRepository(env.database, env.settings, transport = transport)
                dao.upsertFeed(
                    FeedRow(feedId, "Main Channel", YT_CHANNEL_FEED_URL, null, "youtube"),
                    markDirty = false,
                )

                val result = repo.feeds.backfillYoutubeFeed(feedId = feedId, maxPages = 1)
                assertEquals(1, result.inserted)

                val feedEntry = dao.getEntryById(feedId)!!
                assertEquals(SAMPLE_AVATAR_URL, feedEntry.thumbnailUrl)
                assertTrue(feedEntry.isLocalDirty)

                val previewItem = dao.loadAllPreviewItemsForTest().single()
                assertEquals(SAMPLE_AVATAR_URL, previewItem.feedThumbnailUrl)

                val snapshot =
                    buildSnapshot(
                        items = dao.loadAllPreviewItemsForTest(),
                        feeds = dao.getAllFeeds(),
                        tags = emptyList(),
                        itemTags = emptyList(),
                    )
                assertEquals(SAMPLE_AVATAR_URL, snapshot.feeds.single().faviconUrl)
                assertEquals(SAMPLE_AVATAR_URL, snapshot.entries.single().faviconUrl)
            } finally {
                env.close()
            }
        }

    @Test
    fun `channel backfill preserves existing avatar and playlist backfill never sets video og image`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_avatar_backfill_guards.preferences_pb")
            val chanFeedId = deterministicFeedId(YT_CHANNEL_FEED_URL)
            val plFeedUrl = buildYoutubePlaylistFeedUrl(TEST_PLAYLIST_ID)
            val plFeedId = deterministicFeedId(plFeedUrl)
            val transport = HttpTransport { req ->
                when (req.url) {
                    YT_CHANNEL_VIDEOS_URL -> HttpResponse(200, CHANNEL_HTML_WITH_AVATAR)
                    "https://www.youtube.com/playlist?list=$TEST_PLAYLIST_ID" ->
                        HttpResponse(200, PLAYLIST_HTML_WITH_VIDEO_OG_IMAGE)
                    else -> HttpResponse(404, "not found")
                }
            }
            try {
                val dao = env.database.dao()
                val repo = mockRepository(env.database, env.settings, transport = transport)
                dao.upsertFeed(
                    FeedRow(
                        id = chanFeedId,
                        title = "Main Channel",
                        url = YT_CHANNEL_FEED_URL,
                        siteUrl = null,
                        feedType = "youtube",
                        thumbnailUrl = OTHER_AVATAR_URL,
                    ),
                    markDirty = false,
                )
                dao.upsertFeed(
                    FeedRow(plFeedId, "Linear Algebra", plFeedUrl, null, "youtube"),
                    markDirty = false,
                )
                val existingHlc = dao.getEntryById(chanFeedId)!!.hlc

                repo.feeds.backfillYoutubeFeed(feedId = chanFeedId, maxPages = 1)
                val chanAfter = dao.getEntryById(chanFeedId)!!
                assertEquals(OTHER_AVATAR_URL, chanAfter.thumbnailUrl)
                assertEquals(existingHlc, chanAfter.hlc)
                assertFalse(chanAfter.isLocalDirty)

                repo.feeds.backfillYoutubeFeed(feedId = plFeedId, maxPages = 1)
                val plAfter = dao.getEntryById(plFeedId)!!
                assertNull(plAfter.thumbnailUrl)
                assertFalse(plAfter.isLocalDirty)

                val plVideo = dao.getItemsForFeed(plFeedId, plFeedUrl).single()
                assertNull(plVideo.feedThumbnailUrl)
            } finally {
                env.close()
            }
        }

    @Test
    fun `channel backfill still notifies local mutation when all videos exist and only avatar is filled`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_avatar_backfill_only_avatar.preferences_pb")
            val feedId = deterministicFeedId(YT_CHANNEL_FEED_URL)
            val transport = HttpTransport { req ->
                if (req.url == YT_CHANNEL_VIDEOS_URL) {
                    HttpResponse(200, CHANNEL_HTML_WITH_AVATAR)
                } else {
                    HttpResponse(404, "not found")
                }
            }
            try {
                val dao = env.database.dao()
                val repo = mockRepository(env.database, env.settings, transport = transport)
                dao.upsertFeed(
                    FeedRow(feedId, "Main Channel", YT_CHANNEL_FEED_URL, null, "youtube"),
                    markDirty = false,
                )
                dao.upsertItem(
                    sampleInboxRow(
                        id = "known-vid",
                        feedId = feedId,
                        url = "https://www.youtube.com/watch?v=avatarVid01",
                        duration = "10:15",
                    ),
                    markDirty = false,
                )
                val revBefore = dao.getRepositoryStamp().entriesStamp

                val result = repo.feeds.backfillYoutubeFeed(feedId = feedId, maxPages = 1)
                assertEquals(0, result.inserted)
                assertEquals(1, result.existing)
                assertEquals(SAMPLE_AVATAR_URL, dao.getEntryById(feedId)!!.thumbnailUrl)
                assertTrue(dao.getRepositoryStamp().entriesStamp > revBefore)
                assertEquals(SAMPLE_AVATAR_URL, dao.getItemById("known-vid")!!.feedThumbnailUrl)
            } finally {
                env.close()
            }
        }

    private fun sampleFeedItem(thumbnailUrl: String?): FeedItem =
        FeedItem(
            id = "feed-1",
            title = "Main Channel",
            url = YT_CHANNEL_FEED_URL,
            siteUrl = "https://www.youtube.com/channel/$TEST_CHANNEL_ID",
            feedType = FeedType.YOUTUBE,
            unreadCount = 3,
            thumbnailUrl = thumbnailUrl,
        )

    private fun sampleInboxEntry(feedThumbnailUrl: String?): InboxEntry =
        InboxEntry(
            id = "vid-1",
            feedId = "feed-1",
            feedTitle = "Main Channel",
            title = "Sample Video",
            url = "https://www.youtube.com/watch?v=avatarVid01",
            author = "Main Channel",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = ContentType.VIDEO,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T10:00:00Z",
            createdAt = "2026-06-01T10:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "10:15",
            tags = emptyList(),
            feedThumbnailUrl = feedThumbnailUrl,
        )

    private fun sampleInboxRow(
        id: String,
        feedId: String,
        url: String = "https://www.youtube.com/watch?v=avatarVid01",
        duration: String? = "10:15",
        feedThumbnailUrl: String? = null,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = "Main Channel",
            title = "Avatar Test Video",
            url = url,
            author = "Main Channel",
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = "video",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T10:00:00Z",
            createdAt = "2026-06-01T10:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = duration,
            feedUrl = YT_CHANNEL_FEED_URL,
            entryKind = "video",
            feedThumbnailUrl = feedThumbnailUrl,
        )
}

private const val TEST_CHANNEL_ID = "UC_x5XG1OV2P6uZZ5FSM9Ttw"
private const val TEST_PLAYLIST_ID = "PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab"
private const val YT_CHANNEL_FEED_URL =
    "https://www.youtube.com/feeds/videos.xml?channel_id=$TEST_CHANNEL_ID"
private const val YT_CHANNEL_VIDEOS_URL = "https://www.youtube.com/channel/$TEST_CHANNEL_ID/videos"
private const val SAMPLE_AVATAR_URL = "https://yt3.googleusercontent.com/avatar_abc123=s900-c-k"
private const val OTHER_AVATAR_URL = "https://yt3.googleusercontent.com/existing_avatar=s900"

private val CHANNEL_HTML_WITH_AVATAR =
    listOf(
            """<html><head>""",
            """<meta property="og:image" content="$SAMPLE_AVATAR_URL"/>""",
            """<script>""",
            """var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"richGridRenderer":{"contents":[""",
            """{"richItemRenderer":{"content":{"lockupViewModel":{""",
            """"contentId":"avatarVid01","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",""",
            """"metadata":{"lockupMetadataViewModel":{"title":{"content":"Avatar Test Video"},""",
            """"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"2 days ago"}}]}]}}}},""",
            """"contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"10:15"}}]}}]}},""",
            """"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"commandMetadata":{"webCommandMetadata":{"url":"/watch?v=avatarVid01"}}}}}}""",
            """}}}}""",
            """]}}}}]}}};""",
            """</script></head></html>""",
        )
        .joinToString("\n")

private val PLAYLIST_HTML_WITH_VIDEO_OG_IMAGE =
    listOf(
            """<html><head>""",
            """<meta property="og:image" content="https://i.ytimg.com/vi/plVid000001/hqdefault.jpg"/>""",
            """<script>""",
            """var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"selected":true,"content":{"sectionListRenderer":{"contents":[{"itemSectionRenderer":{"contents":[{"playlistVideoListRenderer":{"contents":[""",
            """{"lockupViewModel":{""",
            """"contentId":"plVid000001","contentType":"LOCKUP_CONTENT_TYPE_VIDEO",""",
            """"metadata":{"lockupMetadataViewModel":{"title":{"content":"Essence of Linear Algebra"},""",
            """"image":{"decoratedAvatarViewModel":{"a11yLabel":"Go to channel 3Blue1Brown"}},""",
            """"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"4 days ago"}}]}]}}}},""",
            """"contentImage":{"thumbnailViewModel":{"image":{"sources":[]},""",
            """"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"1:02:05"}}]}}]}}""",
            """}}""",
            """]}}]}}]}}}}]}}};""",
            """</script></head></html>""",
        )
        .joinToString("\n")
