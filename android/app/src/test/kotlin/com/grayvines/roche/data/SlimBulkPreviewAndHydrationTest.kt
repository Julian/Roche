package com.grayvines.roche.data

import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.playback.parseMetadataJsonChapters
import com.grayvines.roche.ui.reader.mergeReaderContent
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SlimBulkPreviewAndHydrationTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "slim_bulk_preview.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `slim bulk preview strips chapters and non-essential content while preserving discussions and full hydration`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedSlimPreviewMatrix(dao)

            val snap = env.repository.prewarm()
            val byId = snap.entries.associateBy { it.id }

            // 1. Podcast episode with 200 chapters, long show notes, and 1,200-char summary:
            // bulk snapshot strips chapters/html/text and bounds summary (320 unread, 160
            // dismissed).
            val podUnread = requireNotNull(byId["pod-chapters-unread"])
            assertEquals("{}", podUnread.metadataJson)
            assertNull(podUnread.contentHtml)
            assertNull(podUnread.contentText)
            assertEquals(320, podUnread.summary?.length)

            val podDismissed = requireNotNull(byId["pod-chapters-dismissed"])
            assertEquals("{}", podDismissed.metadataJson)
            assertNull(podDismissed.contentHtml)
            assertNull(podDismissed.contentText)
            assertEquals(160, podDismissed.summary?.length)

            // Full chapters, show notes, and summary hydrate via loadInboxEntry &
            // hydrateItemContentIfNeeded.
            val fullPod = requireNotNull(env.repository.inbox.loadInboxEntry("pod-chapters-unread"))
            assertEquals(200, parseMetadataJsonChapters(fullPod.metadataJson).size)
            assertEquals(1_200, fullPod.summary?.length)
            assertTrue(fullPod.contentHtml.orEmpty().contains("Full podcast show notes marker"))
            assertTrue(fullPod.contentText.orEmpty().contains("Plain podcast show notes marker"))

            var localLoadedPod: ReaderItemContent? = null
            val hydratedPod =
                requireNotNull(
                    env.repository.inbox.hydrateItemContentIfNeeded("pod-chapters-unread") {
                        localLoadedPod = it
                    }
                )
            assertEquals(1_200, localLoadedPod?.summary?.length)
            assertEquals(1_200, hydratedPod.summary?.length)
            val mergedPod = podUnread.mergeReaderContent(hydratedPod)
            assertEquals(1_200, mergedPod.summary?.length)
            assertTrue(mergedPod.contentHtml.orEmpty().contains("Full podcast show notes marker"))
            assertTrue(mergedPod.contentText.orEmpty().contains("Plain podcast show notes marker"))

            // 2. Discussions (plain & unicode-escaped \u0064iscussions) remain intact in bulk
            // preview.
            val artDisc = requireNotNull(byId["art-discussions"])
            assertEquals(1, artDisc.discussions.size)
            assertEquals("lobsters", artDisc.discussions.single().source)

            val artUnicodeDisc = requireNotNull(byId["art-unicode-discussions"])
            assertEquals(1, artUnicodeDisc.discussions.size)
            assertEquals("lobsters", artUnicodeDisc.discussions.single().source)

            // 3. Unread article missing both duration & thumbnailUrl keeps bounded text/html
            // (2048).
            val artNeedsBoth = requireNotNull(byId["art-unread-needs-both"])
            assertEquals(2_048, artNeedsBoth.contentText?.length)
            assertEquals(2_048, artNeedsBoth.contentHtml?.length)
            assertEquals(320, artNeedsBoth.summary?.length)
            assertEquals("https://example.com/inline-hero.jpg", artNeedsBoth.effectiveThumbnailUrl)
            assertTrue(artNeedsBoth.readEstimateLabel.endsWith("m"))

            // 4. Unread article with persisted duration but no thumbnailUrl drops contentText,
            // keeps contentHtml.
            val artHasDuration = requireNotNull(byId["art-unread-has-duration"])
            assertNull(artHasDuration.contentText)
            assertEquals(2_048, artHasDuration.contentHtml?.length)
            assertEquals("7m", artHasDuration.readEstimateLabel)

            // 5. Unread article with BOTH duration & thumbnailUrl drops both text & html.
            val artComplete = requireNotNull(byId["art-unread-complete"])
            assertNull(artComplete.contentText)
            assertNull(artComplete.contentHtml)
            assertEquals(
                "https://example.com/explicit-thumb.jpg",
                artComplete.effectiveThumbnailUrl,
            )
            assertEquals("8m", artComplete.readEstimateLabel)

            // Full article summary/body hydrates cleanly via hydrateItemContentIfNeeded +
            // mergeReaderContent.
            val hydratedArt =
                requireNotNull(
                    env.repository.inbox.hydrateItemContentIfNeeded("art-unread-complete")
                )
            assertEquals(1_200, hydratedArt.summary?.length)
            val mergedArt = artComplete.mergeReaderContent(hydratedArt)
            assertEquals(1_200, mergedArt.summary?.length)
            assertTrue(mergedArt.contentHtml.orEmpty().contains("Complete article tail"))
            assertTrue(mergedArt.contentText.orEmpty().contains("Complete article plain tail"))

            // 6. Dismissed article, unread video, and unread paper always drop
            // contentHtml/contentText.
            val artDismissed = requireNotNull(byId["art-dismissed"])
            assertNull(artDismissed.contentText)
            assertNull(artDismissed.contentHtml)
            assertEquals(160, artDismissed.summary?.length)

            val vidUnread = requireNotNull(byId["vid-unread"])
            assertNull(vidUnread.contentText)
            assertNull(vidUnread.contentHtml)
            assertEquals(320, vidUnread.summary?.length)

            val paperUnread = requireNotNull(byId["paper-unread"])
            assertNull(paperUnread.contentText)
            assertNull(paperUnread.contentHtml)
            assertEquals(320, paperUnread.summary?.length)
        }

    @Test
    fun `bulk loader interns repeated strings and InboxEntryCache preserves identity without holding rows`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedSlimPreviewMatrix(dao)

            val feeds = dao.getAllFeeds()
            val rows = loadBulkPreviewItems(dao, feeds)
            val pod1 = rows.single { it.id == "pod-chapters-unread" }
            val pod2 = rows.single { it.id == "pod-chapters-dismissed" }
            assertSame(pod1.feedId, pod2.feedId)
            assertSame(pod1.author, pod2.author)
            assertSame(pod1.contentType, pod2.contentType)
            assertSame(pod1.entryKind, pod2.entryKind)
            assertSame(pod1.metadataJson, pod2.metadataJson)

            val cache = InboxEntryCache()
            val firstMapped = cache.mapEntries(rows, emptyMap())
            val secondMapped = cache.mapEntries(rows, emptyMap())
            for (i in firstMapped.indices) {
                assertSame(firstMapped[i], secondMapped[i])
            }

            val modifiedRows = rows.map { row ->
                if (row.id == "pod-chapters-unread") row.copy(isFavorite = true) else row
            }
            val thirdMapped = cache.mapEntries(modifiedRows, emptyMap())
            for (i in firstMapped.indices) {
                if (firstMapped[i].id == "pod-chapters-unread") {
                    assertNotSame(firstMapped[i], thirdMapped[i])
                    assertTrue(thirdMapped[i].isFavorite)
                } else {
                    assertSame(firstMapped[i], thirdMapped[i])
                }
            }
        }

    @Test
    fun `unified snapshot loads 5000 realistic mixed entries with chapters and html cleanly`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedLargeMixedLibrary(dao, feedCount = 25, entriesPerFeed = 200)

            val snap = env.repository.prewarm()
            assertEquals(5_000, snap.entries.size)
            assertEquals(25, snap.feeds.size)

            var unreadArticlesNeedingHtml = 0
            for (entry in snap.entries) {
                if (assertMixedSnapshotEntryBounds(entry)) {
                    unreadArticlesNeedingHtml += 1
                }
            }
            assertTrue(unreadArticlesNeedingHtml > 0)

            // On-demand load recovers full chapters and full summary for a podcast episode.
            val fullEpisode = requireNotNull(env.repository.inbox.loadInboxEntry("mix-1-1"))
            assertEquals(20, parseMetadataJsonChapters(fullEpisode.metadataJson).size)
            assertEquals(1_000, fullEpisode.summary?.length)
            assertFalse(fullEpisode.contentHtml.isNullOrBlank())
        }

    private fun assertMixedSnapshotEntryBounds(entry: InboxEntry): Boolean {
        assertEquals("{}", entry.metadataJson)
        val summaryLen = entry.summary?.length ?: 0
        return when {
            entry.isArchived || entry.isFinished -> {
                assertTrue(summaryLen <= 160)
                assertNull(entry.contentHtml)
                assertNull(entry.contentText)
                false
            }
            entry.entryKind == EntryKind.PODCAST_EPISODE || entry.thumbnailUrl != null -> {
                assertTrue(summaryLen <= 320)
                assertNull(entry.contentHtml)
                assertNull(entry.contentText)
                false
            }
            else -> {
                assertTrue(summaryLen <= 320)
                assertNotNull(entry.contentHtml)
                true
            }
        }
    }

    private suspend fun seedSlimPreviewMatrix(dao: RocheDao) {
        val ts = "2026-06-01T10:00:00Z"
        dao.upsertFeeds(
            listOf(
                FeedRow("feed-pod", "Tech Pod", "https://pod.example/rss", feedType = "podcast"),
                FeedRow("feed-art", "Tech Blog", "https://blog.example/rss", feedType = "rss"),
            )
        )
        val chapters200 = buildChaptersMetadataJson(200)
        val longSummary = "S".repeat(1_200)
        val longText = "word ".repeat(800) + "Complete article plain tail"
        val longHtml =
            """<p><img src="https://example.com/inline-hero.jpg"/>""" +
                "a".repeat(3_000) +
                "</p><p>Complete article tail</p>"

        val entries =
            listOf(
                EntryEntity(
                    id = "pod-chapters-unread",
                    kind = "podcast_episode",
                    title = "Unread Podcast With 200 Chapters",
                    creatorsJson = """["Shared Host"]""",
                    url = "https://pod.example/ep-1",
                    summary = longSummary,
                    metadataJson = chapters200,
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "pod-chapters-dismissed",
                    kind = "podcast_episode",
                    title = "Dismissed Podcast With 200 Chapters",
                    creatorsJson = """["Shared Host"]""",
                    url = "https://pod.example/ep-2",
                    summary = longSummary,
                    metadataJson = chapters200,
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-discussions",
                    kind = "article",
                    title = "Article With Discussions",
                    url = "https://blog.example/disc",
                    metadataJson =
                        """{"discussions":[{"source":"lobsters","url":"https://lobste.rs/s/1"}]}""",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-unicode-discussions",
                    kind = "article",
                    title = "Article With Escaped Discussions",
                    url = "https://blog.example/udisc",
                    metadataJson =
                        """{"\u0064iscussions":[{"source":"lobsters","url":"https://lobste.rs/s/2"}]}""",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-unread-needs-both",
                    kind = "article",
                    title = "Unread Article Without Duration Or Thumb",
                    url = "https://blog.example/needs-both",
                    summary = longSummary,
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-unread-has-duration",
                    kind = "article",
                    title = "Unread Article With Duration Only",
                    url = "https://blog.example/has-dur",
                    summary = longSummary,
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-unread-complete",
                    kind = "article",
                    title = "Unread Article With Duration And Thumb",
                    url = "https://blog.example/complete",
                    summary = longSummary,
                    thumbnailUrl = "https://example.com/explicit-thumb.jpg",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-dismissed",
                    kind = "article",
                    title = "Dismissed Article",
                    url = "https://blog.example/dismissed",
                    summary = longSummary,
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "vid-unread",
                    kind = "video",
                    title = "Unread Video",
                    url = "https://video.example/v1",
                    summary = longSummary,
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "paper-unread",
                    kind = "paper",
                    title = "Unread Paper",
                    url = "https://arxiv.org/abs/2606.00001",
                    summary = longSummary,
                    createdAt = ts,
                    updatedAt = ts,
                ),
            )
        val contents =
            listOf(
                EntryContentEntity(
                    entryId = "pod-chapters-unread",
                    contentType = "audio",
                    contentHtml = "<p>Full podcast show notes marker</p>" + "h".repeat(3_000),
                    contentText = "Plain podcast show notes marker " + "t".repeat(3_000),
                    audioUrl = "https://pod.example/ep-1.mp3",
                    duration = "60:00",
                ),
                EntryContentEntity(
                    entryId = "pod-chapters-dismissed",
                    contentType = "audio",
                    contentHtml = "<p>Old show notes</p>",
                    contentText = "Old show notes",
                    audioUrl = "https://pod.example/ep-2.mp3",
                    duration = "45:00",
                ),
                EntryContentEntity(
                    entryId = "art-unread-needs-both",
                    contentType = "article",
                    contentHtml = longHtml,
                    contentText = longText,
                ),
                EntryContentEntity(
                    entryId = "art-unread-has-duration",
                    contentType = "article",
                    contentHtml = longHtml,
                    contentText = longText,
                    duration = "7m",
                ),
                EntryContentEntity(
                    entryId = "art-unread-complete",
                    contentType = "article",
                    contentHtml = longHtml,
                    contentText = longText,
                    duration = "8m",
                ),
                EntryContentEntity(
                    entryId = "art-dismissed",
                    contentType = "article",
                    contentHtml = longHtml,
                    contentText = longText,
                ),
                EntryContentEntity(
                    entryId = "vid-unread",
                    contentType = "video",
                    contentHtml = longHtml,
                    contentText = longText,
                ),
                EntryContentEntity(
                    entryId = "paper-unread",
                    contentType = "pdf",
                    contentHtml = longHtml,
                    contentText = longText,
                ),
            )
        val states = entries.map { entry ->
            EntryStateEntity(
                entryId = entry.id,
                inboxState = if (entry.id.endsWith("dismissed")) "dismissed" else "unread",
                updatedAt = ts,
            )
        }
        val links = entries.map { entry ->
            val feedId = if (entry.kind == "podcast_episode") "feed-pod" else "feed-art"
            CollectionEntryEntity(feedId, entry.id, addedAt = ts)
        }

        dao.executeInTransaction {
            dao.upsertEntries(entries)
            dao.insertEntryContentsIgnore(contents)
            dao.insertEntryStatesIgnore(states)
            dao.upsertCollectionEntries(links)
        }
    }

    private suspend fun seedLargeMixedLibrary(
        dao: RocheDao,
        feedCount: Int,
        entriesPerFeed: Int,
    ) {
        val feeds =
            (1..feedCount).map { f ->
                val isPod = f % 2 == 1
                FeedRow(
                    id = "mix-feed-$f",
                    title = if (isPod) "Podcast $f" else "Blog $f",
                    url = "https://mix$f.example/feed.xml",
                    feedType = if (isPod) "podcast" else "rss",
                    showInInbox = true,
                )
            }
        dao.upsertFeeds(feeds)

        val batch = MixedLibraryBatch(total = feedCount * entriesPerFeed)
        val chapters20 = buildChaptersMetadataJson(20)
        val summary1k = "X".repeat(1_000)
        val html4k = "<p><img src=\"https://mix.example/img.jpg\"/>" + "b".repeat(4_000) + "</p>"
        val baseTs = "2026-01-01T00:00:00Z"

        for (f in 1..feedCount) {
            val isPod = f % 2 == 1
            for (i in 1..entriesPerFeed) {
                batch.addItem(
                    feedIndex = f,
                    itemIndex = i,
                    isPod = isPod,
                    chaptersJson = chapters20,
                    summary = summary1k,
                    html = html4k,
                    baseTs = baseTs,
                )
            }
        }
        dao.executeInTransaction {
            dao.upsertEntries(batch.entries)
            dao.insertEntryContentsIgnore(batch.contents)
            dao.insertEntryStatesIgnore(batch.states)
            dao.upsertCollectionEntries(batch.links)
            dao.insertConsumptionLogsIgnore(batch.logs)
        }
    }

    private class MixedLibraryBatch(total: Int) {
        val entries = ArrayList<EntryEntity>(total)
        val contents = ArrayList<EntryContentEntity>(total)
        val states = ArrayList<EntryStateEntity>(total)
        val links = ArrayList<CollectionEntryEntity>(total)
        val logs = ArrayList<ConsumptionLogEntity>(total / 5)

        fun addItem(
            feedIndex: Int,
            itemIndex: Int,
            isPod: Boolean,
            chaptersJson: String,
            summary: String,
            html: String,
            baseTs: String,
        ) {
            val id = "mix-$feedIndex-$itemIndex"
            val day = (itemIndex - 1) % 28 + 1
            val pub = "2026-05-%02dT%02d:%02d:00Z".format(day, feedIndex % 24, itemIndex % 60)
            val dismissed = itemIndex > 40
            val hasThumb = !isPod && itemIndex % 2 == 0
            entries.add(
                EntryEntity(
                    id = id,
                    kind = if (isPod) "podcast_episode" else "article",
                    title = "Mixed Item $feedIndex.$itemIndex",
                    creatorsJson = """["Creator $feedIndex"]""",
                    url = "https://mix$feedIndex.example/item/$itemIndex",
                    publishedAt = pub,
                    summary = summary,
                    thumbnailUrl =
                        if (hasThumb) "https://mix$feedIndex.example/t/$itemIndex.jpg" else null,
                    metadataJson = if (isPod) chaptersJson else "{}",
                    createdAt = pub,
                    updatedAt = pub,
                )
            )
            contents.add(buildContentRow(id, feedIndex, itemIndex, isPod, hasThumb, html))
            states.add(
                EntryStateEntity(
                    entryId = id,
                    inboxState = if (dismissed) "dismissed" else "unread",
                    updatedAt = baseTs,
                )
            )
            links.add(CollectionEntryEntity("mix-feed-$feedIndex", id, addedAt = pub))
            if (dismissed && itemIndex % 5 == 0) {
                logs.add(
                    ConsumptionLogEntity(
                        id = "log-$id",
                        entryId = id,
                        ts = pub,
                        status = "consumed",
                        createdAt = pub,
                    )
                )
            }
        }

        private fun buildContentRow(
            id: String,
            feedIndex: Int,
            itemIndex: Int,
            isPod: Boolean,
            hasThumb: Boolean,
            html: String,
        ): EntryContentEntity {
            val duration =
                when {
                    isPod -> "40:00"
                    hasThumb -> "6m"
                    else -> null
                }
            return EntryContentEntity(
                entryId = id,
                contentType = if (isPod) "audio" else "article",
                contentHtml = html,
                contentText = "Body text $itemIndex ".repeat(200),
                audioUrl =
                    if (isPod) "https://mix$feedIndex.example/audio/$itemIndex.mp3" else null,
                duration = duration,
            )
        }
    }

    private fun buildChaptersMetadataJson(count: Int): String = buildString {
        append("""{"chapters":[""")
        for (idx in 0 until count) {
            if (idx > 0) append(',')
            append("""{"start_ms":${idx * 60_000L},"title":"Chapter ${idx + 1}"}""")
        }
        append("]}")
    }
}
