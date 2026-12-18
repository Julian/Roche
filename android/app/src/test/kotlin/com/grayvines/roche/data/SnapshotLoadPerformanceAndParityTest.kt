package com.grayvines.roche.data

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.extractDiscussionsForEntry
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.model.EntryKind
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SnapshotLoadPerformanceAndParityTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "snapshot_perf_parity.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `bulk preview loader matches legacy correlated query across all fields and edge cases`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            seedParityFeedsAndCollections(dao)
            seedParityEntries(dao)

            val feeds = dao.getAllFeeds()
            val bulk = loadBulkPreviewItems(dao, feeds)
            assertEquals(dao.countItems(), bulk.size)
            assertEquals(
                listOf("ep-pod", "art-multi", "saved-archived", "saved-want", "orphan-linked"),
                bulk.map { it.id },
            )
            val sqlByIds = dao.getPreviewItemsByIds(bulk.map { it.id })

            assertEquals(sqlByIds.size, bulk.size)

            val expectedById = sqlByIds.associateBy { it.id }
            val bulkById = bulk.associateBy { it.id }
            for ((id, expected) in expectedById) {
                val actual = requireNotNull(bulkById[id])
                assertEquals(projectExpectedSlimPreviewRow(expected), actual, "Mismatch for $id")
            }

            // Full podcast show notes and article bodies remain intact via getItemById.
            val fullPod = requireNotNull(dao.getItemById("ep-pod"))
            assertEquals("<p>Full show notes</p>", fullPod.contentHtml)
            assertEquals("Plain show notes", fullPod.contentText)
            val fullArt = requireNotNull(dao.getItemById("art-multi"))
            assertEquals("<p>Body html</p>", fullArt.contentHtml)
            assertEquals("Body text", fullArt.contentText)
        }

    private fun projectExpectedSlimPreviewRow(expected: InboxItemRow): InboxItemRow {
        val isActive = isActivePreviewRow(expected)
        val isActiveArticle = isActive && expected.entryKind == "article"
        val needsDuration = expected.duration.isNullOrEmpty()
        val needsHtml = needsPreviewHtml(expected, needsDuration)
        val summaryCap = if (isActive) 320 else 160
        return expected.copy(
            summary = expected.summary?.take(summaryCap),
            contentText = if (isActiveArticle && needsDuration) expected.contentText else null,
            contentHtml = if (isActiveArticle && needsHtml) expected.contentHtml else null,
            metadataJson = projectExpectedMetadataJson(expected.metadataJson),
        )
    }

    private fun isActivePreviewRow(row: InboxItemRow): Boolean =
        row.inboxState == "unread" || row.inboxState == "none" && row.readAt == null

    private fun needsPreviewHtml(row: InboxItemRow, needsDuration: Boolean): Boolean {
        val htmlHasImg = row.contentHtml?.contains("<img", ignoreCase = true) == true
        return row.thumbnailUrl.isNullOrEmpty() && htmlHasImg ||
            needsDuration && row.contentText.isNullOrEmpty()
    }

    private fun projectExpectedMetadataJson(raw: String): String =
        if (raw.contains("\"discussions\":[") || raw.contains("\\u0064iscussions")) raw else "{}"

    @Test
    fun `formatCreatorsAuthorFast handles single multi escaped invalid and empty arrays`() {
        assertNull(formatCreatorsAuthorFast(""))
        assertNull(formatCreatorsAuthorFast("[]"))
        assertNull(formatCreatorsAuthorFast("not-json"))
        assertNull(formatCreatorsAuthorFast("{}"))
        assertNull(formatCreatorsAuthorFast("[null]"))
        assertEquals("", formatCreatorsAuthorFast("""[""]"""))
        assertEquals("Alice", formatCreatorsAuthorFast("""["Alice"]"""))
        assertEquals("Alice, Bob", formatCreatorsAuthorFast("""["Alice", "Bob"]"""))
        assertEquals(
            """A "Quoted" Name""",
            formatCreatorsAuthorFast("""["A \"Quoted\" Name"]"""),
        )
        val rawNewlineJson = buildString {
            append("""["raw""")
            append('\n')
            append("""newline"]""")
        }
        assertNull(formatCreatorsAuthorFast(rawNewlineJson))
    }

    @Test
    fun `discussion extraction fast path preserves exact behavior including unicode escapes`() {
        assertTrue(extractDiscussionsForEntry(null, null).isEmpty())
        assertTrue(extractDiscussionsForEntry("{}", null).isEmpty())
        assertTrue(extractDiscussionsForEntry("""{"chapters":[]}""", null).isEmpty())
        assertTrue(extractDiscussionsForEntry("""{"edited_hlc":"1"}""", null).isEmpty())

        val fromHn = extractDiscussionsForEntry("{}", "424242")
        assertEquals(1, fromHn.size)
        assertEquals("424242", fromHn.single().externalId)

        val fromMeta =
            extractDiscussionsForEntry(
                """{"discussions":[{"source":"lobsters","url":"https://lobste.rs/s/xyz"}]}""",
                null,
            )
        assertEquals(1, fromMeta.size)
        assertEquals("lobsters", fromMeta.single().source)

        val unicodeEscaped =
            """{"\u0064iscussions":[{"source":"lobsters","url":"https://lobste.rs/s/esc"}]}"""
        assertEquals(1, extractDiscussionsForEntry(unicodeEscaped, null).size)
    }

    @Test
    fun `engaged counts and diary non-song queries match exact semantics`() = runTest {
        env.repository.catalog.ensureSystemSeeded()
        val dao = env.database.dao()
        seedEngagedAndDiaryFixture(dao)

        val engaged =
            dao.getEngagedEntryCountsByKind("""["book-compared"]""").associate {
                it.kind to it.count
            }
        assertEquals(2, engaged["book"]) // book-consumed + book-compared
        assertEquals(1, engaged["movie"]) // movie-started (active)
        assertNull(engaged["game"]) // game-abandoned excluded
        assertEquals(1, engaged["album"]) // album-engaged (album-abandoned excluded)
        assertEquals(2, engaged["song"]) // song-for-album + song-for-abandoned-album
        assertEquals(1, engaged["podcast_episode"]) // ep-finished (ep-unconsumed excluded)

        // Diary non-song: excludes song logs, includes book + movie + game + album + ep-finished
        assertEquals(6, dao.countDiaryLogsNonSong())
        assertEquals(
            mapOf("2026" to 5, "2025" to 1),
            dao.getDiaryYearCountsNonSong().associate { it.year to it.count },
        )
        assertEquals(
            mapOf("2026" to 1),
            dao.getDiaryYearCountsForLoggedKind("podcast_episode").associate {
                it.year to it.count
            },
        )
        assertEquals(
            1,
            dao.getDiaryMonthCountsForLoggedKind(
                    "podcast_episode",
                    "consumed",
                    "2026-01-01",
                    "2027-01-01",
                )
                .single()
                .count,
        )
        assertEquals(
            1,
            dao.getDiaryLogPageForLoggedKind(
                    kind = "podcast_episode",
                    status = "consumed",
                    minTs = "2026-01-01",
                    maxTs = "2027-01-01",
                    limit = 10,
                    offset = 0,
                )
                .size,
        )
        assertEquals(
            1,
            dao.getDiaryLogPageNonSong("started", "2026-01-01", "2027-01-01", 10, 0).size,
        )
        assertEquals(
            1,
            dao.getDiaryLogPageNonSong(null, "2025-01-01", "2026-01-01", 10, 0).size,
        )
        assertEquals(
            listOf("ep-finished"),
            dao.getKindEngagedThumbs("podcast_episode", 4).map { it.id },
        )
        assertEquals(
            listOf("ep-finished"),
            dao.getDynamicThumbnailPreviews("podcast_episode", 4).map { it.id },
        )
    }

    @Test
    fun `bulk preview loader ignores merged feed links and preserves live feed metadata`() =
        runTest {
            env.repository.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "feed-live",
                    title = "Live Feed",
                    url = "https://live.example/rss",
                    siteUrl = "https://live.example",
                    feedType = "rss",
                    showInInbox = true,
                    thumbnailUrl = "https://live.example/icon.png",
                )
            )
            dao.upsertFeed(
                FeedRow(
                    id = "feed-merged",
                    title = "Merged Feed",
                    url = "https://merged.example/rss",
                    feedType = "rss",
                    showInInbox = false,
                )
            )
            val mergedFeedEntry = requireNotNull(dao.getEntryById("feed-merged"))
            dao.upsertEntry(mergedFeedEntry.copy(mergedIntoId = "feed-live"))

            val ts = "2026-05-01T00:00:00Z"
            dao.upsertEntry(
                EntryEntity(
                    id = "item-merged-feed-link",
                    kind = "article",
                    title = "Article Under Merged And Live Feed",
                    url = "https://live.example/post",
                    createdAt = ts,
                    updatedAt = ts,
                )
            )
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = "item-merged-feed-link",
                    inboxState = "unread",
                    updatedAt = ts,
                )
            )
            dao.upsertCollectionEntries(
                listOf(
                    CollectionEntryEntity(
                        "feed-merged",
                        "item-merged-feed-link",
                        addedAt = "2026-04-01T00:00:00Z",
                    ),
                    CollectionEntryEntity(
                        "feed-live",
                        "item-merged-feed-link",
                        addedAt = "2026-05-01T00:00:00Z",
                    ),
                )
            )

            val feeds = dao.getAllFeeds()
            val item = loadBulkPreviewItems(dao, feeds).single { it.id == "item-merged-feed-link" }
            assertEquals("feed-live", item.feedId)
            assertEquals("Live Feed", item.feedTitle)
            assertEquals("https://live.example/rss", item.feedUrl)
            assertEquals("https://live.example", item.feedSiteUrl)
            assertEquals("https://live.example/icon.png", item.feedThumbnailUrl)
            assertTrue(item.feedShowsInInbox)
        }

    @Test
    fun `configured sqlite driver applies cache temp_store and recursive_triggers per connection`() {
        val driver = ConfiguredBundledSQLiteDriver()
        val conn = driver.open(":memory:")
        try {
            val cacheSize =
                conn.prepare("PRAGMA cache_size").use { stmt ->
                    assertTrue(stmt.step())
                    stmt.getLong(0)
                }
            val tempStore =
                conn.prepare("PRAGMA temp_store").use { stmt ->
                    assertTrue(stmt.step())
                    stmt.getLong(0)
                }
            val recursiveTriggers =
                conn.prepare("PRAGMA recursive_triggers").use { stmt ->
                    assertTrue(stmt.step())
                    stmt.getLong(0)
                }
            assertEquals(-8192L, cacheSize)
            assertEquals(2L, tempStore)
            assertEquals(1L, recursiveTriggers)
        } finally {
            conn.close()
        }
    }

    @Test
    fun `unified snapshot loads thousands of podcast episodes cleanly and accurately`() = runTest {
        env.repository.catalog.ensureSystemSeeded()
        val dao = env.database.dao()
        seedLargePodcastLibrary(dao, feedCount = 25, episodesPerFeed = 120)

        val snap = env.repository.prewarm()
        assertEquals(3_000, snap.entries.size)
        assertEquals(25, snap.feeds.size)
        assertEquals(3_000 - 250, snap.visibleInboxUnreadCount)
        assertEquals(250, snap.catalog.totalDiaryCount)
        assertEquals(250, snap.catalog.consumedCount)
        assertTrue(snap.entries.all { it.entryKind == EntryKind.PODCAST_EPISODE })
        assertTrue(snap.entries.all { it.contentHtml == null && it.contentText == null })
        assertTrue(snap.entries.all { it.feedId != null && it.feedShowsInInbox })
    }

    private suspend fun seedParityFeedsAndCollections(dao: RocheDao) {
        dao.upsertFeed(
            FeedRow(
                id = "feed-hidden",
                title = "Hidden Feed",
                url = "https://hidden.example/rss",
                siteUrl = "https://hidden.example",
                feedType = "rss",
                showInInbox = false,
                thumbnailUrl = "https://hidden.example/icon.png",
            )
        )
        dao.upsertFeed(
            FeedRow(
                id = "feed-visible",
                title = "Visible Feed",
                url = "https://visible.example/rss",
                siteUrl = "https://visible.example",
                feedType = "podcast",
                showInInbox = true,
                thumbnailUrl = "https://visible.example/art.jpg",
            )
        )
        dao.upsertEntry(
            EntryEntity(
                id = "legacy-feed-spec",
                kind = "publication",
                title = "Legacy Feed",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
            )
        )
        dao.upsertCollectionSpec(CollectionSpecEntity("legacy-feed-spec", role = "feed"))
        dao.upsertEntry(
            EntryEntity(
                id = "orphan-pod-container",
                kind = "podcast",
                title = "Orphan Podcast",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
            )
        )
        dao.upsertEntry(
            EntryEntity(
                id = "custom-want-col",
                kind = "collection",
                title = "Custom Want",
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
            )
        )
        dao.upsertCollectionSpec(CollectionSpecEntity("custom-want-col", role = "want"))
    }

    private suspend fun seedParityEntries(dao: RocheDao) {
        seedArticleAndMultiFeedItems(dao)
        seedReadStateAndLegacyFeedItems(dao)
    }

    private suspend fun seedArticleAndMultiFeedItems(dao: RocheDao) {
        dao.upsertEntry(
            EntryEntity(
                id = "art-multi",
                kind = "article",
                title = "Multi-feed Article",
                creatorsJson = """["Alice", "Bob"]""",
                url = "https://example.com/multi",
                publishedAt = "2026-05-10T10:00:00Z",
                summary = "Summary text",
                thumbnailUrl = "https://example.com/t.jpg",
                metadataJson =
                    """{"discussions":[{"source":"lobsters","url":"https://lobste.rs/s/1"}]}""",
                createdAt = "2026-05-10T09:00:00Z",
                updatedAt = "2026-05-10T09:00:00Z",
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = "art-multi",
                contentType = "article",
                contentText = "Body text",
                contentHtml = "<p>Body html</p>",
                duration = "5m",
            )
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "art-multi",
                inboxState = "unread",
                progress = 0.25,
                updatedAt = "2026-05-10T10:00:00Z",
                isCachedOffline = true,
            )
        )
        dao.upsertCollectionEntries(
            listOf(
                CollectionEntryEntity("feed-hidden", "art-multi", addedAt = "2026-05-10T09:00:00Z"),
                CollectionEntryEntity(
                    "feed-visible",
                    "art-multi",
                    addedAt = "2026-05-10T11:00:00Z",
                ),
                CollectionEntryEntity(
                    STARRED_COLLECTION_ID,
                    "art-multi",
                    addedAt = "2026-05-10T12:00:00Z",
                ),
            )
        )
        dao.insertEntryIdentifiersIgnore(
            listOf(
                EntryIdentifierEntity("hacker_news", "999", "art-multi"),
                EntryIdentifierEntity("hacker_news", "111", "art-multi"),
            )
        )

        dao.upsertEntry(
            EntryEntity(
                id = "ep-pod",
                kind = "podcast_episode",
                title = "Episode One",
                creatorsJson = """["Host Name"]""",
                url = "https://visible.example/ep1",
                publishedAt = "2026-05-11T10:00:00Z",
                summary = "Ep summary",
                createdAt = "2026-05-11T09:00:00Z",
                updatedAt = "2026-05-11T09:00:00Z",
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = "ep-pod",
                contentType = "audio",
                contentText = "Plain show notes",
                contentHtml = "<p>Full show notes</p>",
                audioUrl = "https://visible.example/ep1.mp3",
                duration = "45:00",
            )
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "ep-pod",
                inboxState = "dismissed",
                updatedAt = "2026-05-11T10:00:00Z",
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity("feed-visible", "ep-pod", addedAt = "2026-05-11T09:00:00Z")
        )
        dao.insertConsumptionLogIgnore(
            ConsumptionLogEntity(
                id = "log-ep-pod",
                entryId = "ep-pod",
                ts = "2026-05-12T00:00:00Z",
                status = "consumed",
                createdAt = "2026-05-12T00:00:00Z",
            )
        )
    }

    private suspend fun seedReadStateAndLegacyFeedItems(dao: RocheDao) {
        // inboxState = 'none', readAt != null, NOT in want -> archived
        dao.upsertEntry(
            EntryEntity(
                id = "saved-archived",
                kind = "article",
                title = "Read Saved Link",
                creatorsJson = "[]",
                url = "https://example.com/saved-arch",
                createdAt = "2026-05-08T00:00:00Z",
                updatedAt = "2026-05-08T00:00:00Z",
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity("saved-archived", fallbackFeedTitle = "Fallback Blog")
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "saved-archived",
                inboxState = "none",
                readAt = "2026-05-09T00:00:00Z",
                updatedAt = "2026-05-09T00:00:00Z",
            )
        )

        // inboxState = 'none', readAt != null, IN custom want -> unread
        dao.upsertEntry(
            EntryEntity(
                id = "saved-want",
                kind = "article",
                title = "Read Want Link",
                creatorsJson = """["Solo \"Quote\" Author"]""",
                url = "https://example.com/saved-want",
                createdAt = "2026-05-07T00:00:00Z",
                updatedAt = "2026-05-07T00:00:00Z",
            )
        )
        dao.upsertEntryContent(EntryContentEntity("saved-want"))
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "saved-want",
                inboxState = "none",
                readAt = "2026-05-08T00:00:00Z",
                updatedAt = "2026-05-08T00:00:00Z",
            )
        )
        dao.upsertCollectionEntries(
            listOf(
                CollectionEntryEntity(
                    "custom-want-col",
                    "saved-want",
                    addedAt = "2026-05-07T00:00:00Z",
                ),
                CollectionEntryEntity(
                    "legacy-feed-spec",
                    "saved-want",
                    addedAt = "2026-05-07T01:00:00Z",
                ),
            )
        )

        // Orphan container collection + WANT_TO_READ_COLLECTION_ID
        dao.upsertEntry(
            EntryEntity(
                id = "orphan-linked",
                kind = "article",
                title = "Orphan Linked",
                creatorsJson = "invalid-json",
                url = "https://example.com/orphan",
                createdAt = "2026-05-06T00:00:00Z",
                updatedAt = "2026-05-06T00:00:00Z",
            )
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "orphan-linked",
                inboxState = "none",
                readAt = "2026-05-06T05:00:00Z",
                updatedAt = "2026-05-06T05:00:00Z",
            )
        )
        dao.upsertCollectionEntries(
            listOf(
                CollectionEntryEntity(
                    WANT_TO_READ_COLLECTION_ID,
                    "orphan-linked",
                    addedAt = "2026-05-06T00:00:00Z",
                ),
                CollectionEntryEntity(
                    "orphan-pod-container",
                    "orphan-linked",
                    addedAt = "2026-05-06T01:00:00Z",
                ),
            )
        )
    }

    private suspend fun seedEngagedAndDiaryFixture(dao: RocheDao) {
        val ts = "2026-02-01T00:00:00Z"
        dao.upsertEntries(
            listOf(
                EntryEntity(
                    "book-consumed",
                    "book",
                    "Book Consumed",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    "book-compared",
                    "book",
                    "Book Compared",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    "movie-started",
                    "movie",
                    "Movie Started",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    "game-abandoned",
                    "game",
                    "Game Abandoned",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    "album-engaged",
                    "album",
                    "Album Engaged",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    "album-abandoned",
                    "album",
                    "Album Abandoned",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity("song-a", "song", "Song A", createdAt = ts, updatedAt = ts),
                EntryEntity("song-b", "song", "Song B", createdAt = ts, updatedAt = ts),
                EntryEntity(
                    "ep-finished",
                    "podcast_episode",
                    "Ep Finished",
                    thumbnailUrl = "https://example.com/ep.jpg",
                    createdAt = ts,
                    updatedAt = ts,
                ),
                EntryEntity(
                    "ep-unconsumed",
                    "podcast_episode",
                    "Ep Unconsumed",
                    createdAt = ts,
                    updatedAt = ts,
                ),
            )
        )
        dao.upsertCollectionEntries(
            listOf(
                CollectionEntryEntity("album-engaged", "song-a", addedAt = ts),
                CollectionEntryEntity("album-abandoned", "song-b", addedAt = ts),
            )
        )
        dao.insertConsumptionLogsIgnore(
            listOf(
                ConsumptionLogEntity(
                    "l1",
                    "book-consumed",
                    "2026-03-01T00:00:00Z",
                    "consumed",
                    createdAt = ts,
                ),
                ConsumptionLogEntity(
                    "l2",
                    "movie-started",
                    "2026-03-02T00:00:00Z",
                    "started",
                    createdAt = ts,
                ),
                ConsumptionLogEntity(
                    "l3",
                    "game-abandoned",
                    "2025-03-01T00:00:00Z",
                    "started",
                    createdAt = ts,
                ),
                ConsumptionLogEntity(
                    "l4",
                    "game-abandoned",
                    "2026-03-03T00:00:00Z",
                    "abandoned",
                    createdAt = ts,
                ),
                ConsumptionLogEntity(
                    "l5",
                    "album-abandoned",
                    "2026-03-04T00:00:00Z",
                    "abandoned",
                    createdAt = ts,
                ),
                ConsumptionLogEntity(
                    "l6",
                    "song-a",
                    "2026-03-05T00:00:00Z",
                    "consumed",
                    createdAt = ts,
                ),
                ConsumptionLogEntity(
                    "l7",
                    "song-b",
                    "2026-03-06T00:00:00Z",
                    "consumed",
                    createdAt = ts,
                ),
                ConsumptionLogEntity(
                    "l8",
                    "ep-finished",
                    "2026-03-07T00:00:00Z",
                    "consumed",
                    createdAt = ts,
                ),
            )
        )
    }

    private suspend fun seedLargePodcastLibrary(
        dao: RocheDao,
        feedCount: Int,
        episodesPerFeed: Int,
    ) {
        val feeds =
            (1..feedCount).map { f ->
                FeedRow(
                    id = "pod-feed-$f",
                    title = "Podcast $f",
                    url = "https://pod$f.example/feed.xml",
                    feedType = "podcast",
                    showInInbox = true,
                )
            }
        dao.upsertFeeds(feeds)

        val entries = ArrayList<EntryEntity>(feedCount * episodesPerFeed)
        val contents = ArrayList<EntryContentEntity>(feedCount * episodesPerFeed)
        val states = ArrayList<EntryStateEntity>(feedCount * episodesPerFeed)
        val links = ArrayList<CollectionEntryEntity>(feedCount * episodesPerFeed)
        val logs = ArrayList<ConsumptionLogEntity>(feedCount * 10)
        val baseTs = "2026-01-01T00:00:00Z"

        for (f in 1..feedCount) {
            for (e in 1..episodesPerFeed) {
                val id = "pod-$f-$e"
                val day = (e - 1) % 28 + 1
                val pub = "2026-04-%02dT%02d:%02d:00Z".format(day, f % 24, e % 60)
                entries.add(
                    EntryEntity(
                        id = id,
                        kind = "podcast_episode",
                        title = "Episode $f.$e",
                        creatorsJson = """["Host $f"]""",
                        url = "https://pod$f.example/ep/$e",
                        publishedAt = pub,
                        summary = "Summary $e",
                        createdAt = pub,
                        updatedAt = pub,
                    )
                )
                contents.add(
                    EntryContentEntity(
                        entryId = id,
                        contentType = "audio",
                        contentHtml = "<p>Show notes for episode $e</p>",
                        audioUrl = "https://pod$f.example/ep/$e.mp3",
                        duration = "30:00",
                    )
                )
                states.add(
                    EntryStateEntity(
                        entryId = id,
                        inboxState = if (e <= 10) "dismissed" else "unread",
                        updatedAt = baseTs,
                    )
                )
                links.add(CollectionEntryEntity("pod-feed-$f", id, addedAt = pub))
                if (e <= 10) {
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
        }
        dao.executeInTransaction {
            dao.upsertEntries(entries)
            for (content in contents) {
                dao.insertEntryContentIgnore(content)
            }
            for (state in states) {
                dao.upsertEntryState(state)
            }
            dao.upsertCollectionEntries(links)
            dao.insertConsumptionLogsIgnore(logs)
        }
    }
}
