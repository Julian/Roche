package com.grayvines.roche.data

import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.playback.parseMetadataJsonChapters
import com.grayvines.roche.ui.search.resolveMergedSearchResults
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SlimBulkPreviewEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "slim_bulk_edges.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `json1 metadata projection strips chapters even with unicode escapes or discussions text`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedMetadataEdgeCases(dao)

            val snap = env.repository.loadTestWorkspaceSnapshot()
            val byId = snap.entries.associateBy { it.id }

            // Chapters containing \u2014, \u2019, and literal "discussions" must NOT leak.
            val podUnicodeChapters = requireNotNull(byId["pod-unicode-chapters"])
            assertEquals("{}", podUnicodeChapters.metadataJson)
            val fullPod =
                requireNotNull(env.repository.inbox.loadInboxEntry("pod-unicode-chapters"))
            assertEquals(120, parseMetadataJsonChapters(fullPod.metadataJson).size)

            // Entry with BOTH 120 chapters and real discussions isolates ONLY discussions.
            val podBoth = requireNotNull(byId["pod-chapters-and-discussions"])
            assertFalse(podBoth.metadataJson.contains("chapters"))
            assertEquals(1, podBoth.discussions.size)
            assertEquals("lobsters", podBoth.discussions.single().source)
            val fullPodBoth =
                requireNotNull(env.repository.inbox.loadInboxEntry("pod-chapters-and-discussions"))
            assertEquals(120, parseMetadataJsonChapters(fullPodBoth.metadataJson).size)

            // Escaped \u0064iscussions key alongside 120 chapters keeps discussions, strips
            // chapters.
            val podEscapedBoth = requireNotNull(byId["pod-escaped-discussions-and-chapters"])
            assertFalse(podEscapedBoth.metadataJson.contains("chapters"))
            assertEquals(1, podEscapedBoth.discussions.size)
            assertEquals("https://lobste.rs/s/esc", podEscapedBoth.discussions.single().url)

            // Empty discussions array, non-array discussions, and malformed JSON collapse to "{}".
            assertEquals("{}", requireNotNull(byId["art-empty-discussions"]).metadataJson)
            assertEquals("{}", requireNotNull(byId["art-object-discussions"]).metadataJson)
            assertEquals("{}", requireNotNull(byId["art-malformed-metadata"]).metadataJson)
        }

    @Test
    fun `active want-to-read articles preserve preview parity while text-only and read items slim`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedWantToReadAndHtmlEdgeCases(dao)

            val snap = env.repository.loadTestWorkspaceSnapshot()
            val byId = snap.entries.associateBy { it.id }

            val wtrActive = requireNotNull(byId["wtr-active-img"])
            assertEquals(320, wtrActive.summary?.length)
            assertNotNull(wtrActive.contentText)
            assertNotNull(wtrActive.contentHtml)
            assertEquals("https://example.com/wtr-hero.jpg", wtrActive.effectiveThumbnailUrl)
            assertTrue(wtrActive.readEstimateLabel.endsWith("m"))

            // Text-only unread article with duration and no <img> drops contentHtml.
            val textOnlyUnread = requireNotNull(byId["art-unread-no-img"])
            assertEquals(320, textOnlyUnread.summary?.length)
            assertNull(textOnlyUnread.contentText)
            assertNull(textOnlyUnread.contentHtml)

            // Read non-feed item (inboxState='none', readAt != null) stays slimmed.
            val readSaved = requireNotNull(byId["saved-read"])
            assertEquals(160, readSaved.summary?.length)
            assertNull(readSaved.contentText)
            assertNull(readSaved.contentHtml)

            // Deep search result merge restores full summary beyond 160 chars for snippets.
            val deepMatch = requireNotNull(env.repository.inbox.loadInboxEntry("saved-read"))
            val merged =
                resolveMergedSearchResults(
                    entries = snap.entries,
                    normalizedQuery = "deep-summary-needle",
                    deepSearchQuery = "deep-summary-needle",
                    deepSearchResults = listOf(deepMatch),
                )
            val matched = merged.single { it.id == "saved-read" }
            assertTrue(matched.summary.orEmpty().contains("deep-summary-needle"))
            assertNotNull(extractSearchMatchSnippet(matched, "deep-summary-needle"))
        }

    @Test
    fun `bulk loader tie-breaks equal timestamps deterministically by id descending`() = runTest {
        env.repository.catalog.ensureSystemSeeded()
        val dao = env.database.dao()
        val ts = "2026-06-05T10:00:00Z"
        dao.executeInTransaction {
            dao.upsertEntries(
                listOf(
                    EntryEntity(
                        "tie-a",
                        "article",
                        "Tie A",
                        publishedAt = ts,
                        createdAt = ts,
                        updatedAt = ts,
                    ),
                    EntryEntity(
                        "tie-c",
                        "article",
                        "Tie C",
                        publishedAt = ts,
                        createdAt = ts,
                        updatedAt = ts,
                    ),
                    EntryEntity(
                        "tie-b",
                        "article",
                        "Tie B",
                        publishedAt = ts,
                        createdAt = ts,
                        updatedAt = ts,
                    ),
                )
            )
            dao.insertEntryStatesIgnore(
                listOf(
                    EntryStateEntity("tie-a", inboxState = "unread", updatedAt = ts),
                    EntryStateEntity("tie-c", inboxState = "unread", updatedAt = ts),
                    EntryStateEntity("tie-b", inboxState = "unread", updatedAt = ts),
                )
            )
        }
        val rows = dao.loadAllPreviewItemsForTest()
        assertEquals(listOf("tie-c", "tie-b", "tie-a"), rows.map { it.id })
    }

    private suspend fun seedMetadataEdgeCases(dao: RocheDao) {
        val ts = "2026-06-02T10:00:00Z"
        dao.upsertFeeds(
            listOf(FeedRow("feed-p", "Pod", "https://p.example/rss", feedType = "podcast"))
        )
        val unicodeChaptersArray = buildUnicodeChaptersArray(120)
        val entries =
            listOf(
                EntryEntity(
                    id = "pod-unicode-chapters",
                    kind = "podcast_episode",
                    title = "Unicode Chapters",
                    url = "https://p.example/1",
                    metadataJson = """{"chapters":$unicodeChaptersArray}""",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "pod-chapters-and-discussions",
                    kind = "podcast_episode",
                    title = "Chapters Plus Discussions",
                    url = "https://p.example/2",
                    metadataJson =
                        """{"chapters":$unicodeChaptersArray,""" +
                            """"discussions":[{"source":"lobsters","url":"https://lobste.rs/s/both"}]}""",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "pod-escaped-discussions-and-chapters",
                    kind = "podcast_episode",
                    title = "Escaped Discussions Plus Chapters",
                    url = "https://p.example/3",
                    metadataJson =
                        """{"chapters":$unicodeChaptersArray,""" +
                            """"\u0064iscussions":[{"source":"lobsters","url":"https://lobste.rs/s/esc"}]}""",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-empty-discussions",
                    kind = "article",
                    title = "Empty Discussions",
                    url = "https://b.example/empty",
                    metadataJson = """{"discussions":[]}""",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-object-discussions",
                    kind = "article",
                    title = "Object Discussions",
                    url = "https://b.example/obj",
                    metadataJson = """{"discussions":{"source":"bad"}}""",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-malformed-metadata",
                    kind = "article",
                    title = "Malformed Metadata",
                    url = "https://b.example/bad",
                    metadataJson = """{"discussions":[not-valid""",
                    createdAt = ts,
                    updatedAt = ts,
                ),
            )
        dao.executeInTransaction {
            dao.upsertEntries(entries)
            dao.insertEntryStatesIgnore(
                entries.map { EntryStateEntity(it.id, inboxState = "unread", updatedAt = ts) }
            )
            dao.upsertCollectionEntries(
                entries.map { CollectionEntryEntity("feed-p", it.id, addedAt = ts) }
            )
        }
    }

    private suspend fun seedWantToReadAndHtmlEdgeCases(dao: RocheDao) {
        val ts = "2026-06-03T10:00:00Z"
        val summaryWithNeedle = "A".repeat(400) + " deep-summary-needle " + "B".repeat(400)
        val entries =
            listOf(
                EntryEntity(
                    id = "wtr-active-img",
                    kind = "article",
                    title = "Active WTR With Inline Image",
                    url = "https://b.example/wtr",
                    summary = summaryWithNeedle,
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "art-unread-no-img",
                    kind = "article",
                    title = "Unread Text-Only Article",
                    url = "https://b.example/text-only",
                    summary = summaryWithNeedle,
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    id = "saved-read",
                    kind = "article",
                    title = "Read Saved Article",
                    url = "https://b.example/saved-read",
                    summary = summaryWithNeedle,
                    createdAt = ts,
                    updatedAt = ts,
                ),
            )
        val contents =
            listOf(
                EntryContentEntity(
                    entryId = "wtr-active-img",
                    contentType = "article",
                    contentHtml = """<p><IMG src="https://example.com/wtr-hero.jpg"/>Hello</p>""",
                    contentText = "word ".repeat(500),
                ),
                EntryContentEntity(
                    entryId = "art-unread-no-img",
                    contentType = "article",
                    contentHtml = "<p>" + "text ".repeat(600) + "</p>",
                    contentText = "text ".repeat(600),
                    duration = "4m",
                ),
                EntryContentEntity(
                    entryId = "saved-read",
                    contentType = "article",
                    contentHtml = """<p><img src="https://example.com/read.jpg"/>Body</p>""",
                    contentText = "Read body",
                ),
            )
        val states =
            listOf(
                EntryStateEntity("wtr-active-img", inboxState = "none", updatedAt = ts),
                EntryStateEntity("art-unread-no-img", inboxState = "unread", updatedAt = ts),
                EntryStateEntity("saved-read", inboxState = "none", readAt = ts, updatedAt = ts),
            )
        dao.executeInTransaction {
            dao.upsertEntries(entries)
            dao.insertEntryContentsIgnore(contents)
            dao.insertEntryStatesIgnore(states)
            dao.upsertCollectionEntry(
                CollectionEntryEntity(WANT_TO_READ_COLLECTION_ID, "wtr-active-img", addedAt = ts)
            )
        }
    }

    private fun buildUnicodeChaptersArray(count: Int): String = buildString {
        append('[')
        for (idx in 0 until count) {
            if (idx > 0) append(',')
            append(
                """{"start_ms":${idx * 30_000L},""" +
                    """"title":"Part ${idx + 1} \u2014 Reader\u2019s discussions"}"""
            )
        }
        append(']')
    }
}
