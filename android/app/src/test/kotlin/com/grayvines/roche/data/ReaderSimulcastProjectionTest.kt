package com.grayvines.roche.data

import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ReaderSimulcastProjectionTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `loadReaderSimulcastBundle resolves audio, video, static video flag, prose fallback, and group progress from both sides`() =
        runTest {
            val env = TestRocheEnv(tempDir, "reader_simulcast_bundle.preferences_pb")
            try {
                val dao = env.database.dao()
                seedUnifiedReaderFixtures(dao)
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_YT)

                // Without static_video_feed_id: full video card + podcast audio from BOTH sides.
                val fromPod = env.repository.simulcast.loadReaderSimulcastBundle(ENTRY_POD)
                assertNotNull(fromPod)
                assertTrue(fromPod!!.hasLinkedSiblings)
                assertEquals(2, fromPod.linkedSources.size)
                assertEquals(ENTRY_POD, fromPod.audioEntry?.id)
                assertEquals(FEED_POD, fromPod.audioEntry?.feedId)
                assertEquals(AUDIO_URL, fromPod.audioEntry?.audioUrl)
                assertEquals(ENTRY_YT, fromPod.videoEntry?.id)
                assertEquals(VIDEO_URL, fromPod.videoEntry?.url)
                assertEquals(THUMB_URL, fromPod.videoEntry?.thumbnailUrl)
                assertFalse(fromPod.isStaticVideo)
                // Podcast already has full show notes HTML -> no sibling override needed.
                assertNull(fromPod.richerProseHtml)
                // Latest interaction progress across siblings wins (0.65 on podcast > 0.25 on YT).
                assertEquals(0.65, fromPod.groupProgress, 1e-6)

                val fromYt = env.repository.simulcast.loadReaderSimulcastBundle(ENTRY_YT)
                assertNotNull(fromYt)
                assertTrue(fromYt!!.hasLinkedSiblings)
                assertEquals(ENTRY_POD, fromYt.audioEntry?.id)
                assertEquals(FEED_POD, fromYt.audioEntry?.feedId)
                assertEquals(ENTRY_YT, fromYt.videoEntry?.id)
                assertEquals(VIDEO_URL, fromYt.videoEntry?.url)
                assertFalse(fromYt.isStaticVideo)
                // YouTube has blank HTML -> falls back to podcast show notes HTML!
                assertEquals(PODCAST_HTML, fromYt.richerProseHtml)
                assertEquals(ENTRY_POD, fromYt.richerProseEntryId)
                assertEquals(0.65, fromYt.groupProgress, 1e-6)

                // Mark YouTube feed as static_video_feed_id -> isStaticVideo flips to true!
                env.repository.simulcast.linkFeeds(
                    feedAId = FEED_POD,
                    feedBId = FEED_YT,
                    staticVideoFeedId = FEED_YT,
                )
                val staticFromPod = env.repository.simulcast.loadReaderSimulcastBundle(ENTRY_POD)
                assertTrue(staticFromPod!!.isStaticVideo)
                val staticFromYt = env.repository.simulcast.loadReaderSimulcastBundle(ENTRY_YT)
                assertTrue(staticFromYt!!.isStaticVideo)

                // Clearing static_video_feed_id restores isStaticVideo = false.
                env.repository.simulcast.updateFeedLink(
                    feedAId = FEED_POD,
                    feedBId = FEED_YT,
                    staticVideoFeedId = null,
                )
                assertFalse(
                    env.repository.simulcast.loadReaderSimulcastBundle(ENTRY_POD)!!.isStaticVideo
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `N2 sibling plain text fallback renders safe HTML paragraphs when contentHtml is absent`() =
        runTest {
            val env = TestRocheEnv(tempDir, "reader_simulcast_plain_prose.preferences_pb")
            try {
                val dao = env.database.dao()
                seedUnifiedReaderFixtures(
                    dao,
                    podcastHtml = null,
                    podcastText = "Line 1 & <tag>\n\nParagraph 2",
                )
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_YT)

                val fromYt = env.repository.simulcast.loadReaderSimulcastBundle(ENTRY_YT)!!
                assertEquals(
                    "<p>Line 1 &amp; &lt;tag&gt;</p><p>Paragraph 2</p>",
                    fromYt.richerProseHtml,
                )
                assertEquals(ENTRY_POD, fromYt.richerProseEntryId)
            } finally {
                env.close()
            }
        }

    @Test
    fun `DomainStreams reader stream populates simulcastBundlesByEntryId and sibling audio feed metadata`() =
        runTest {
            val env = TestRocheEnv(tempDir, "reader_simulcast_stream.preferences_pb")
            try {
                val dao = env.database.dao()
                seedUnifiedReaderFixtures(dao)
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_YT)

                val readerData =
                    env.repository.domainStreams
                        .readerStamped(
                            targetSpecFlow =
                                MutableStateFlow(ReaderTargetSpec(readerEntryId = ENTRY_YT)),
                            selectedFeedIdFlow = MutableStateFlow(null),
                        )
                        .first { ENTRY_YT in it.first.simulcastBundlesByEntryId }
                        .first

                val bundle = readerData.simulcastBundlesByEntryId[ENTRY_YT]
                assertNotNull(bundle)
                assertEquals(ENTRY_POD, bundle!!.audioEntry?.id)
                assertEquals(ENTRY_YT, bundle.videoEntry?.id)
                // Both entries and podcast feed must be loaded in ReaderDomainData for player!
                assertTrue(ENTRY_POD in readerData.entryById)
                assertTrue(readerData.feeds.any { it.id == FEED_POD })
            } finally {
                env.close()
            }
        }

    private suspend fun seedUnifiedReaderFixtures(
        dao: RocheDao,
        podcastHtml: String? = PODCAST_HTML,
        podcastText: String? = null,
    ) {
        dao.upsertFeed(
            FeedRow(
                id = FEED_POD,
                title = "Deep Dive Podcast",
                url = "https://deepdive.example.com/rss.xml",
                feedType = "podcast",
            ),
            markDirty = false,
        )
        dao.upsertFeed(
            FeedRow(
                id = FEED_YT,
                title = "Deep Dive YouTube",
                url = "https://www.youtube.com/feeds/videos.xml?channel_id=UC_DEEPDIVE",
                feedType = "youtube",
            ),
            markDirty = false,
        )
        dao.upsertItem(
            testSimulcastItemRow(
                id = ENTRY_POD,
                feedId = FEED_POD,
                feedTitle = "Deep Dive Podcast",
                title = "Episode 99: Distributed Clocks",
                url = "https://deepdive.example.com/ep-99",
                audioUrl = AUDIO_URL,
                duration = "1:04:10",
                contentHtml = podcastHtml,
                contentText = podcastText,
                contentType = "audio",
                entryKind = "podcast_episode",
                publishedAt = "2026-12-01T10:00:00Z",
                readProgress = 0.65,
                interactionUpdatedAt = "2026-12-02T14:00:00Z",
            ),
            markDirty = false,
        )
        dao.upsertItem(
            testSimulcastItemRow(
                id = ENTRY_YT,
                feedId = FEED_YT,
                feedTitle = "Deep Dive YouTube",
                title = "Episode 99: Distributed Clocks (Video)",
                url = VIDEO_URL,
                thumbnailUrl = THUMB_URL,
                duration = "1:04:10",
                contentHtml = null,
                contentType = "video",
                entryKind = "video",
                publishedAt = "2026-12-01T10:05:00Z",
                readProgress = 0.25,
                interactionUpdatedAt = "2026-12-02T10:00:00Z",
            ),
            markDirty = false,
        )
    }

    private companion object {
        const val FEED_POD = "feed-pod-reader"
        const val FEED_YT = "feed-yt-reader"
        const val ENTRY_POD = "entry-pod-reader"
        const val ENTRY_YT = "entry-yt-reader"
        const val AUDIO_URL = "https://cdn.deepdive.example.com/ep-99.mp3"
        const val VIDEO_URL = "https://www.youtube.com/watch?v=xYz98765432"
        const val THUMB_URL = "https://i.ytimg.com/vi/xYz98765432/hqdefault.jpg"
        const val PODCAST_HTML =
            "<p>Detailed show notes covering hybrid logical clocks, causal ordering, and " +
                "non-destructive cross-feed simulcast linking across Android and Rust.</p>"
    }
}
