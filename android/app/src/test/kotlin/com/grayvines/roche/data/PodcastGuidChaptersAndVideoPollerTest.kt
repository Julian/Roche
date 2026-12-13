@file:Suppress("StringLiteralDuplication", "MagicNumber")

package com.grayvines.roche.data

import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.externalIdentifierUrl
import com.grayvines.roche.core.feedGuidIdentifierValue
import com.grayvines.roche.core.parseMetadataJsonObject
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.feeds.repairPodcastDataInTx
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.setItemReadProgress
import com.grayvines.roche.data.local.setItemStatusAndReadAt
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.playback.PODCAST_META_KEY_CHAPTER_URL
import com.grayvines.roche.playback.PODCAST_META_KEY_ENCLOSURE_FILE_SIZE
import com.grayvines.roche.playback.PODCAST_META_KEY_ENCLOSURE_MIME_TYPE
import com.grayvines.roche.playback.PODCAST_META_KEY_TRANSCRIPT_TYPE
import com.grayvines.roche.playback.PODCAST_META_KEY_TRANSCRIPT_URL
import com.grayvines.roche.playback.PODCAST_META_KEY_VIDEO_URL
import com.grayvines.roche.playback.parseMetadataJsonChapters
import java.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PodcastGuidChaptersAndVideoPollerTest {
    @Test
    fun `feedGuidIdentifierValue trims preserves case validates length and is not an external link`() {
        assertEquals("feed-1:Ep-ABC-123", feedGuidIdentifierValue(" feed-1 ", "  Ep-ABC-123  "))
        assertNull(feedGuidIdentifierValue("", "guid"))
        assertNull(feedGuidIdentifierValue("feed-1", "   "))
        assertNull(feedGuidIdentifierValue("feed-1", null))
        assertNull(feedGuidIdentifierValue("feed-1", "a".repeat(513)))
        assertEquals(
            "feed-1:${"a".repeat(512)}",
            feedGuidIdentifierValue("feed-1", "a".repeat(512)),
        )
        assertNull(externalIdentifierUrl(SCHEME_FEED_GUID, "feed-1:https://example.com/ep1"))
    }

    @Test
    fun `parseFeedXml parses RSS guid Podlove chapters podcasting 2_0 tags and enclosure metadata`() {
        val batch =
            LocalFeedPoller.parseFeedXml(
                xml = PODCAST_20_RSS_XML,
                feedUrl = "https://pod.example.com/feed.xml",
                feedType = "podcast",
            )
        val ep = batch.items.single()
        assertEquals("EpGuid-CaseSensitive-42", ep.guid)
        assertEquals("https://cdn.example.com/ep42.mp3", ep.audioUrl)
        assertEquals("audio", ep.contentType)
        val meta = ep.podcastMetadata!!
        val chapters = checkNotNull(meta.chapters)
        assertEquals(2, chapters.size)
        assertEquals("Intro", chapters[0].title)
        assertEquals(0L, chapters[0].startMs)
        assertEquals("https://pod.example.com/intro", chapters[0].link)
        assertEquals("https://pod.example.com/intro.jpg", chapters[0].imageUrl)
        assertEquals("Main Topic", chapters[1].title)
        assertEquals(330_500L, chapters[1].startMs)
        assertEquals("https://pod.example.com/ep42.chapters.json", meta.podcastIndexChapterUrl)
        assertEquals("https://pod.example.com/ep42.vtt", meta.podcastIndexTranscriptUrl)
        assertEquals("text/vtt", meta.podcastIndexTranscriptType)
        assertEquals("audio/mpeg", meta.enclosureMimeType)
        assertEquals(54_321_000L, meta.enclosureFileSize)
    }

    @Test
    fun `parseFeedXml parses Atom id and video enclosure on podcast feed`() {
        val batch =
            LocalFeedPoller.parseFeedXml(
                xml = VIDEO_PODCAST_ATOM_XML,
                feedUrl = "https://vpod.example.com/atom.xml",
                feedType = "podcast",
            )
        val ep = batch.items.single()
        assertEquals("urn:uuid:video-ep-99", ep.guid)
        assertNull(ep.audioUrl)
        assertEquals("https://cdn.vpod.example.com/ep99.mp4", ep.videoUrl)
        assertEquals("video", ep.contentType)
        assertEquals("video/mp4", ep.podcastMetadata?.enclosureMimeType)
        assertEquals(123_456_789L, ep.podcastMetadata?.enclosureFileSize)
        assertEquals("https://cdn.vpod.example.com/ep99.mp4", ep.podcastMetadata?.videoUrl)
    }

    @Test
    fun `LocalFeedPollerUpsert deduplicates DAI enclosure rotation by feed_guid preserving state`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val feed =
                    FeedRow(
                        id = "pod-dai",
                        title = "DAI Show",
                        url = "https://dai.example.com/feed.xml",
                        feedType = "podcast",
                    )
                dao.upsertFeed(feed)

                pollSingleXml(managed, feed, buildDaiRssXml("https://ads1.example.com/ep1.mp3"))
                val initial = dao.getItemsForFeed(feed.id, feed.url).single()
                assertEquals("https://ads1.example.com/ep1.mp3", initial.audioUrl)
                assertEquals("https://ads1.example.com/ep1.mp3", initial.url)
                assertEquals(
                    initial.id,
                    dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, "pod-dai:ep-guid-001"),
                )

                dao.setItemReadProgress(initial.id, 0.42, explicitReadAt = "2026-08-01T10:00:00Z")
                dao.setItemStatusAndReadAt(initial.id, "archived", "2026-08-01T10:05:00Z")
                val entryBefore = dao.getEntryById(initial.id)!!
                dao.upsertEntry(
                    entryBefore.copy(
                        metadataJson =
                            """{"discussions":[{"source":"hacker_news","url":"https://news.ycombinator.com/item?id=999"}]}"""
                    )
                )

                pollSingleXml(managed, feed, buildDaiRssXml("https://ads2.example.com/ep1.mp3"))
                val itemsAfter = dao.getItemsForFeed(feed.id, feed.url)
                assertEquals(1, itemsAfter.size)
                val updated = itemsAfter.single()
                assertEquals(initial.id, updated.id)
                assertEquals("https://ads2.example.com/ep1.mp3", updated.audioUrl)
                assertEquals("https://ads2.example.com/ep1.mp3", updated.url)
                assertEquals("dismissed", updated.inboxState)
                assertEquals(0.42, updated.readProgress)
                assertEquals("2026-08-01T10:05:00Z", updated.readAt)
                assertNotNull(parseMetadataJsonObject(updated.metadataJson)!!["discussions"])
                assertEquals(1, parseMetadataJsonChapters(updated.metadataJson).size)
            }
        }

    @Test
    fun `polling video podcast stores podcast_episode kind and PodcastRepair preserves it`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val feed =
                    FeedRow(
                        id = "pod-video",
                        title = "Video Podcast",
                        url = "https://vpod.example.com/feed.xml",
                        feedType = "podcast",
                    )
                dao.upsertFeed(feed)

                pollSingleXml(managed, feed, VIDEO_PODCAST_RSS_XML)
                val ep = dao.getItemsForFeed(feed.id, feed.url).single()
                assertVideoPodcastEpisodePersisted(ep)

                managed.database.inWriteTx {
                    repairPodcastDataInTx(dao, "2026-08-02T00:00:00Z", "android-test")
                }
                assertVideoPodcastPreservedAfterRepair(managed, feed.id, ep.id)

                dao.upsertEntryContent(
                    EntryContentEntity(
                        entryId = ep.id,
                        contentType = "audio",
                        audioUrl = ep.url,
                        videoUrl = "https://cdn.vpod.example.com/ep1.mp4",
                    )
                )
                managed.database.inWriteTx {
                    repairPodcastDataInTx(dao, "2026-08-03T00:00:00Z", "android-test")
                }
                assertVideoPodcastPreservedAfterRepair(managed, feed.id, ep.id)
            }
        }

    private fun assertVideoPodcastEpisodePersisted(ep: InboxItemRow) {
        assertEquals("video", ep.contentType)
        assertEquals("podcast_episode", ep.entryKind)
        assertNull(ep.audioUrl)
        assertEquals("https://cdn.vpod.example.com/ep1.mp4", ep.videoUrl)
        val meta = parseMetadataJsonObject(ep.metadataJson)!!
        assertEquals(
            "https://cdn.vpod.example.com/ep1.mp4",
            meta[PODCAST_META_KEY_VIDEO_URL]?.jsonPrimitive?.contentOrNull,
        )
        assertEquals(
            "video/mp4",
            meta[PODCAST_META_KEY_ENCLOSURE_MIME_TYPE]?.jsonPrimitive?.contentOrNull,
        )
        assertEquals(
            98_765_432L,
            meta[PODCAST_META_KEY_ENCLOSURE_FILE_SIZE]?.jsonPrimitive?.longOrNull,
        )
        assertEquals(
            "https://vpod.example.com/ep1.chapters.json",
            meta[PODCAST_META_KEY_CHAPTER_URL]?.jsonPrimitive?.contentOrNull,
        )
        assertEquals(
            "https://vpod.example.com/ep1.srt",
            meta[PODCAST_META_KEY_TRANSCRIPT_URL]?.jsonPrimitive?.contentOrNull,
        )
        assertEquals(
            "application/srt",
            meta[PODCAST_META_KEY_TRANSCRIPT_TYPE]?.jsonPrimitive?.contentOrNull,
        )
    }

    @Test
    fun `poller backfills feed_guid dirty flag and preserves non-podcast RSS video enclosures`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val rssFeed =
                    FeedRow(
                        id = "rss-vid-1",
                        title = "Blog With Video",
                        url = "https://blog.example.com/rss.xml",
                        feedType = "rss",
                    )
                dao.upsertFeed(rssFeed, markDirty = false)
                pollSingleXml(managed, rssFeed, VIDEO_PODCAST_RSS_XML)
                val item = dao.getItemsForFeed(rssFeed.id, rssFeed.url).single()
                assertEquals("article", dao.getEntryById(item.id)?.kind)
                assertEquals("https://cdn.vpod.example.com/ep1.mp4", item.videoUrl)

                // Pre-existing podcast episode without feed_guid gets backfilled & marked dirty
                val podFeed =
                    FeedRow(
                        id = "pod-backfill",
                        title = "DAI Show",
                        url = "https://dai.example.com/backfill.xml",
                        feedType = "podcast",
                    )
                dao.upsertFeed(podFeed, markDirty = false)
                val epUrl = "https://cdn-1.example.com/ep1.mp3"
                dao.upsertItem(buildExistingDaiItem(podFeed, epUrl), markDirty = false)
                val beforeHlc = dao.getEntryById("ep-existing")!!.hlc
                assertEquals(false, dao.getEntryById("ep-existing")!!.isLocalDirty)

                pollSingleXml(managed, podFeed, buildDaiRssXml(epUrl))
                val after = dao.getEntryById("ep-existing")!!
                assertTrue(after.isLocalDirty)
                assertTrue(after.hlc > beforeHlc)
                assertEquals(
                    "ep-existing",
                    dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, "pod-backfill:ep-guid-001"),
                )
            }
        }

    internal fun buildExistingDaiItem(feed: FeedRow, epUrl: String): InboxItemRow =
        InboxItemRow(
            id = "ep-existing",
            feedId = feed.id,
            feedUrl = feed.url,
            feedTitle = feed.title,
            title = "Episode One",
            url = epUrl,
            author = null,
            summary = "Episode One",
            contentText = null,
            contentHtml = null,
            contentType = "audio",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-08-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            audioUrl = epUrl,
            metadataJson =
                """{"chapters":[{"title":"Opening","start_ms":0}],"enclosure_mime_type":"audio/mpeg","enclosure_file_size":1234567}""",
        )

    internal suspend fun assertVideoPodcastPreservedAfterRepair(
        managed: ManagedTestDatabase,
        feedId: String,
        epId: String,
    ) {
        val dao = managed.database.dao()
        assertEquals("podcast", dao.getFeedSourceById(feedId)?.sourceType)
        assertEquals("podcast", dao.getEntryById(feedId)?.kind)
        assertEquals("podcast_episode", dao.getEntryById(epId)?.kind)
        assertEquals("video", dao.getEntryContentById(epId)?.contentType)
        assertNull(dao.getEntryContentById(epId)?.audioUrl)
        assertEquals(
            "https://cdn.vpod.example.com/ep1.mp4",
            dao.getEntryContentById(epId)?.videoUrl,
        )
    }

    private suspend fun pollSingleXml(
        managed: ManagedTestDatabase,
        feed: FeedRow,
        xml: String,
    ) {
        val fetcher = PublicWebFetcher { HttpResponse(200, xml) }
        val result =
            LocalFeedPoller.pollFeed(
                dao = managed.database.dao(),
                publicWebFetcher = fetcher,
                feed = feed,
                localPeerId = "android-test",
                writeLock = managed.database.writeLock,
                nowInstant = Instant.parse("2026-08-01T00:00:00Z"),
            )
        assertTrue(result.isSuccess)
    }

    private fun buildDaiRssXml(enclosureUrl: String): String =
        """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<rss version="2.0" xmlns:psc="http://podlove.org/simple-chapters">
            |  <channel>
            |    <title>DAI Show</title>
            |    <item>
            |      <guid isPermaLink="false">ep-guid-001</guid>
            |      <title>Episode One</title>
            |      <enclosure url="$enclosureUrl" type="audio/mpeg" length="1234567" />
            |      <psc:chapters version="1.2">
            |        <psc:chapter start="00:00:00" title="Opening" />
            |      </psc:chapters>
            |    </item>
            |  </channel>
            |</rss>
        """
            .trimMargin()

    private companion object {
        val PODCAST_20_RSS_XML =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"""",
                    """     xmlns:psc="http://podlove.org/simple-chapters"""",
                    """     xmlns:podcast="https://podcastindex.org/namespace/1.0">""",
                    """  <channel><title>Podcast 2.0 Show</title><item>""",
                    """    <guid isPermaLink="false">EpGuid-CaseSensitive-42</guid>""",
                    """    <title>Episode 42</title>""",
                    """    <link>https://pod.example.com/episodes/42</link>""",
                    """    <itunes:duration>45:00</itunes:duration>""",
                    """    <enclosure url="https://cdn.example.com/ep42.mp3" type="audio/mpeg" length="54321000" />""",
                    """    <psc:chapters version="1.2">""",
                    """      <psc:chapter start="00:05:30.500" title="Main Topic" />""",
                    """      <psc:chapter start="00:00:00.000" title="Intro" href="https://pod.example.com/intro" image="https://pod.example.com/intro.jpg" />""",
                    """    </psc:chapters>""",
                    """    <podcast:chapters url="https://pod.example.com/ep42.chapters.json" type="application/json+chapters" />""",
                    """    <podcast:transcript url="https://pod.example.com/ep42.txt" type="text/plain" />""",
                    """    <podcast:transcript url="https://pod.example.com/ep42.vtt" type="text/vtt" />""",
                    """  </item></channel></rss>""",
                )
                .joinToString("\n")

        val VIDEO_PODCAST_ATOM_XML =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<feed xmlns="http://www.w3.org/2005/Atom">""",
                    """  <title>Video Atom Pod</title><entry>""",
                    """    <id>urn:uuid:video-ep-99</id>""",
                    """    <title>Video Episode 99</title>""",
                    """    <link rel="alternate" href="https://vpod.example.com/ep99" />""",
                    """    <link rel="enclosure" href="https://cdn.vpod.example.com/ep99.mp4" type="video/mp4" length="123456789" />""",
                    """  </entry></feed>""",
                )
                .joinToString("\n")

        val VIDEO_PODCAST_RSS_XML =
            listOf(
                    """<?xml version="1.0" encoding="UTF-8"?>""",
                    """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"""",
                    """     xmlns:podcast="https://podcastindex.org/namespace/1.0">""",
                    """  <channel><title>Video Podcast</title><item>""",
                    """    <guid isPermaLink="false">vid-guid-1</guid>""",
                    """    <title>Video Episode 1</title>""",
                    """    <link>https://vpod.example.com/ep1</link>""",
                    """    <itunes:duration>1:12:00</itunes:duration>""",
                    """    <enclosure url="https://cdn.vpod.example.com/ep1.mp4" type="video/mp4" length="98765432" />""",
                    """    <podcast:chapters url="https://vpod.example.com/ep1.chapters.json" type="application/json+chapters" />""",
                    """    <podcast:transcript url="https://vpod.example.com/ep1.srt" type="application/srt" />""",
                    """  </item></channel></rss>""",
                )
                .joinToString("\n")
    }
}
