package com.grayvines.roche.data

import com.grayvines.roche.core.SCHEME_HACKER_NEWS
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.findLiveBoardDiscussions
import com.grayvines.roche.data.boards.resolveDedupEntryIdInDao
import com.grayvines.roche.data.feeds.ParsedFeedCandidateItem
import com.grayvines.roche.data.feeds.upsertPolledFeedBatch
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItems
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.boards.BoardPaginationState
import com.grayvines.roche.ui.boards.reconcileBoardPaginationFromDao
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val FEED_A_ID = "feed-a"
private const val FEED_B_ID = "feed-b"
private const val FEED_A_URL = "https://alpha.example.com/rss.xml"
private const val FEED_B_URL = "https://beta.example.com/rss.xml"
private const val BOARD_HN_ID = "board-hn-edge"
private const val NOW_ISO = "2026-06-15T12:00:00Z"

class BoardFeedSyncEdgeCasesTest {
    @TempDir lateinit var tempDir: File
    private val emptyTransport = HttpTransport { HttpResponse(404, "not found") }

    @Test
    fun `ephemeral board dismiss and undismiss couple via fallback url`() = runTest {
        val env = TestRocheEnv(tempDir, "ephemeral_dismiss_test.preferences_pb")
        val repo = mockRepository(env.database, env.settings, transport = emptyTransport)
        try {
            val dao = env.database.dao()
            seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
            seedBoard(dao, BOARD_HN_ID)
            val entryId = deterministicItemId(FEED_A_URL, "https://alpha.example.com/live-story")
            dao.upsertItems(
                listOf(
                    sampleRow(
                        id = entryId,
                        feedId = FEED_A_ID,
                        feedUrl = FEED_A_URL,
                        feedTitle = "Alpha Blog",
                        title = "Live Story",
                        url = "https://alpha.example.com/live-story",
                    )
                ),
                markDirty = false,
            )

            val variantUrl = "https://www.alpha.example.com/live-story/?utm_source=hn"
            assertTrue(repo.boards.dismissBoardItem(BOARD_HN_ID, "88001", itemUrl = variantUrl))
            assertEquals("dismissed", dao.getEntryStateById(entryId)?.inboxState)

            assertTrue(repo.boards.undismissBoardItem(BOARD_HN_ID, "88001", itemUrl = variantUrl))
            assertEquals("unread", dao.getEntryStateById(entryId)?.inboxState)
        } finally {
            env.close()
        }
    }

    @Test
    fun `multi-feed poll links second feed and records alternate url identifier`() = runTest {
        val env = TestRocheEnv(tempDir, "multi_feed_link_test.preferences_pb")
        try {
            val dao = env.database.dao()
            val feedA = seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
            val feedB = seedFeed(dao, FEED_B_ID, FEED_B_URL, "Beta Aggregator")
            val urlA = "https://alpha.example.com/shared-post"
            val urlB = "https://www.alpha.example.com/shared-post/?utm_source=beta"

            assertEquals(1, pollOne(dao, feedA, "Shared Post", urlA))
            val sharedId = deterministicItemId(FEED_A_URL, urlA)

            assertEquals(0, pollOne(dao, feedB, "Shared Post", urlB))
            assertEquals(1, dao.hasCollectionMembership(FEED_B_ID, sharedId))
            assertEquals(sharedId, dao.getEntryIdByIdentifier("url", canonicalizeSyncUrl(urlB)))
        } finally {
            env.close()
        }
    }

    @Test
    fun `feed poll adopts starred catalog-only entry without creating duplicates`() = runTest {
        val env = TestRocheEnv(tempDir, "catalog_adopt_test.preferences_pb")
        val repo = mockRepository(env.database, env.settings, transport = emptyTransport)
        try {
            repo.catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            val feedA = seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
            val catalogId = "catalog-only-1"
            val catalogUrl = "https://alpha.example.com/catalog-paper"
            dao.upsertEntry(
                EntryEntity(
                    id = catalogId,
                    kind = "article",
                    title = "Saved Catalog Paper",
                    creatorsJson = """["Ada Lovelace"]""",
                    url = catalogUrl,
                    urlMatchKey = canonicalizeUrlMatchKey(catalogUrl),
                    createdAt = NOW_ISO,
                    updatedAt = NOW_ISO,
                    hlc = "1-0001-t",
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = STARRED_COLLECTION_ID,
                    entryId = catalogId,
                    position = null,
                    addedAt = NOW_ISO,
                    hlc = "1-0002-t",
                )
            )

            val variantUrl = "https://www.alpha.example.com/catalog-paper/?utm_source=rss"
            assertEquals(1, pollOne(dao, feedA, "Feed Title", variantUrl))
            assertEquals(1, dao.getEntriesByUrlMatchKeys(listOf(catalogUrl)).size)
            assertEquals(1, dao.hasCollectionMembership(FEED_A_ID, catalogId))
            assertEquals(1, dao.hasCollectionMembership(STARRED_COLLECTION_ID, catalogId))
            assertEquals("Saved Catalog Paper", dao.getEntryById(catalogId)?.title)
            assertEquals("unread", dao.getEntryStateById(catalogId)?.inboxState)
        } finally {
            env.close()
        }
    }

    @Test
    fun `feed poll adopts pure catalog-only entry unseen by getItemById without duplicating`() =
        runTest {
            val env = TestRocheEnv(tempDir, "pure_catalog_adopt_test.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedA = seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
                val pureCatalogId = "catalog-pure-1"
                val pureUrl = "https://alpha.example.com/pure-catalog-book"
                dao.upsertEntry(
                    EntryEntity(
                        id = pureCatalogId,
                        kind = "book",
                        title = "Catalog Book",
                        creatorsJson = """["Grace Hopper"]""",
                        url = pureUrl,
                        urlMatchKey = canonicalizeUrlMatchKey(pureUrl),
                        createdAt = NOW_ISO,
                        updatedAt = NOW_ISO,
                        hlc = "1-0001-t",
                    )
                )
                assertNull(dao.getItemById(pureCatalogId))

                val variantUrl = "https://www.alpha.example.com/pure-catalog-book/?utm_source=rss"
                assertEquals(1, pollOne(dao, feedA, "RSS Book Title", variantUrl))
                assertEquals(1, dao.getEntriesByUrlMatchKeys(listOf(pureUrl)).size)
                assertEquals(1, dao.hasCollectionMembership(FEED_A_ID, pureCatalogId))
                assertEquals("Catalog Book", dao.getEntryById(pureCatalogId)?.title)
                assertEquals("""["Grace Hopper"]""", dao.getEntryById(pureCatalogId)?.creatorsJson)
                assertEquals("unread", dao.getEntryStateById(pureCatalogId)?.inboxState)
            } finally {
                env.close()
            }
        }

    @Test
    fun `board-dismissed poll excludes newCount and none-to-unread clears stale readAt`() =
        runTest {
            val env = TestRocheEnv(tempDir, "poll_count_readat_test.preferences_pb")
            val repo = mockRepository(env.database, env.settings, transport = emptyTransport)
            try {
                val dao = env.database.dao()
                val feedA = seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
                seedBoard(dao, BOARD_HN_ID)

                val dismissedUrl = "https://alpha.example.com/already-dismissed-on-board"
                dao.insertBoardItems(
                    listOf(
                        BoardItemEntity(
                            boardId = BOARD_HN_ID,
                            externalId = "88002",
                            rank = 1,
                            title = "Dismissed Story",
                            url = dismissedUrl,
                            urlMatchKey = canonicalizeUrlMatchKey(dismissedUrl),
                            discussionUrl = "https://news.ycombinator.com/item?id=88002",
                            fetchedAt = NOW_ISO,
                        )
                    )
                )
                assertTrue(repo.boards.dismissBoardItem(BOARD_HN_ID, "88002"))
                assertEquals(0, pollOne(dao, feedA, "Dismissed Story", dismissedUrl))

                val manualUrl = "https://alpha.example.com/manual-stale-read"
                val manualId = deterministicItemId(null, manualUrl)
                dao.upsertItems(
                    listOf(
                        sampleRow(manualId, null, null, "Saved Link", "Manual", manualUrl)
                            .copy(
                                inboxState = "none",
                                status = ItemStatus.ARCHIVED.wireValue,
                                readAt = NOW_ISO,
                            )
                    ),
                    markDirty = false,
                )
                pollOne(dao, feedA, "Manual", "$manualUrl?utm_source=rss")
                val manualState = dao.getEntryStateById(manualId)
                assertEquals("unread", manualState?.inboxState)
                assertNull(manualState?.readAt)
            } finally {
                env.close()
            }
        }

    @Test
    fun `dedup ranking prefers finished standalone over dismissed feed`() = runTest {
        val env = TestRocheEnv(tempDir, "dedup_rank_finished_test.preferences_pb")
        try {
            val dao = env.database.dao()
            seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
            val mixedUrl = "https://alpha.example.com/mixed"
            val standaloneFinId = "standalone-finished"
            dao.upsertEntry(
                EntryEntity(
                    id = standaloneFinId,
                    kind = "article",
                    title = "Standalone Finished",
                    url = mixedUrl,
                    urlMatchKey = mixedUrl,
                    createdAt = NOW_ISO,
                    updatedAt = NOW_ISO,
                    hlc = "1-0001-t",
                )
            )
            dao.upsertConsumptionLog(
                ConsumptionLogEntity(
                    id = "cl-1",
                    entryId = standaloneFinId,
                    ts = NOW_ISO,
                    status = "consumed",
                    createdAt = NOW_ISO,
                    hlc = "1-0002-t",
                )
            )
            dao.upsertItems(
                listOf(
                    sampleRow(
                            "feed-dismissed",
                            FEED_A_ID,
                            FEED_A_URL,
                            "Alpha Blog",
                            "Feed Copy",
                            "https://www.alpha.example.com/mixed/?utm_source=rss",
                        )
                        .copy(status = ItemStatus.ARCHIVED.wireValue, inboxState = "dismissed")
                ),
                markDirty = false,
            )
            assertEquals(standaloneFinId, resolveDedupEntryIdInDao(dao, mixedUrl))
        } finally {
            env.close()
        }
    }

    @Test
    fun `dedup ranking prefers subscribed feed over standalone entry`() = runTest {
        val env = TestRocheEnv(tempDir, "dedup_rank_feed_test.preferences_pb")
        try {
            val dao = env.database.dao()
            seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
            val dualUrl = "https://alpha.example.com/dual"
            val standaloneDualId = deterministicItemId(null, dualUrl)
            val feedDualId = "feed-dual-winner"
            dao.upsertItems(
                listOf(
                    sampleRow(standaloneDualId, null, null, "Saved Link", "Standalone", dualUrl)
                        .copy(inboxState = "none"),
                    sampleRow(
                        feedDualId,
                        FEED_A_ID,
                        FEED_A_URL,
                        "Alpha Blog",
                        "Feed Winner",
                        "https://www.alpha.example.com/dual/",
                    ),
                ),
                markDirty = false,
            )
            assertEquals(feedDualId, resolveDedupEntryIdInDao(dao, dualUrl))
        } finally {
            env.close()
        }
    }

    @Test
    fun `board dismiss couples unread duplicate even when another duplicate feed entry is dismissed`() =
        runTest {
            val env = TestRocheEnv(tempDir, "mixed_unread_dismissed_dup_test.preferences_pb")
            val repo = mockRepository(env.database, env.settings, transport = emptyTransport)
            try {
                val dao = env.database.dao()
                seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
                seedFeed(dao, FEED_B_ID, FEED_B_URL, "Beta Blog")
                seedBoard(dao, BOARD_HN_ID)
                val sharedUrl = "https://alpha.example.com/mixed-dup-unread"
                dao.upsertItems(
                    listOf(
                        sampleRow(
                                "dup-dismissed",
                                FEED_A_ID,
                                FEED_A_URL,
                                "Alpha Blog",
                                "Copy A",
                                sharedUrl,
                            )
                            .copy(status = ItemStatus.ARCHIVED.wireValue, inboxState = "dismissed"),
                        sampleRow(
                            "dup-unread",
                            FEED_B_ID,
                            FEED_B_URL,
                            "Beta Blog",
                            "Copy B",
                            "https://www.alpha.example.com/mixed-dup-unread/?utm_source=beta",
                        ),
                    ),
                    markDirty = false,
                )
                assertTrue(repo.boards.dismissBoardItem(BOARD_HN_ID, "88015", itemUrl = sharedUrl))
                assertEquals("dismissed", dao.getEntryStateById("dup-unread")?.inboxState)
                assertTrue(
                    !dao.getBoardItemState(BOARD_HN_ID, "88015")?.dismissedAt.isNullOrBlank()
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `live discussions match HN identifier even without url match`() = runTest {
        val env = TestRocheEnv(tempDir, "hn_ident_live_disc_test.preferences_pb")
        try {
            val dao = env.database.dao()
            seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
            seedBoard(dao, BOARD_HN_ID)
            val feedEntryId = "feed-hn-ident"
            dao.upsertItems(
                listOf(
                    sampleRow(
                        feedEntryId,
                        FEED_A_ID,
                        FEED_A_URL,
                        "Alpha Blog",
                        "Story",
                        "https://alpha.example.com/dual",
                    )
                ),
                markDirty = false,
            )
            dao.insertBoardItems(
                listOf(
                    BoardItemEntity(
                        boardId = BOARD_HN_ID,
                        externalId = "88009",
                        rank = 1,
                        title = "HN Story",
                        url = "https://other-mirror.example.org/story",
                        urlMatchKey = "https://other-mirror.example.org/story",
                        discussionUrl = "https://news.ycombinator.com/item?id=88009",
                        commentCount = 77,
                        fetchedAt = NOW_ISO,
                    )
                )
            )
            dao.insertEntryIdentifierIgnore(
                EntryIdentifierEntity(SCHEME_HACKER_NEWS, "88009", feedEntryId)
            )
            val liveDiscussions = findLiveBoardDiscussions(dao, feedEntryId, null)
            assertEquals(1, liveDiscussions.size)
            assertEquals("Hacker News (77 comments)", liveDiscussions.single().displayLabel)
        } finally {
            env.close()
        }
    }

    @Test
    fun `ephemeral board item clears isFinished after linked entry is unfinished`() = runTest {
        val env = TestRocheEnv(tempDir, "ephemeral_unfinish_test.preferences_pb")
        val repo = mockRepository(env.database, env.settings, transport = emptyTransport)
        try {
            val dao = env.database.dao()
            seedFeed(dao, FEED_A_ID, FEED_A_URL, "Alpha Blog")
            seedBoard(dao, BOARD_HN_ID)
            val dualUrl = "https://alpha.example.com/dual"
            val feedEntryId = "feed-ephemeral-unfinish"
            dao.upsertItems(
                listOf(
                    sampleRow(feedEntryId, FEED_A_ID, FEED_A_URL, "Alpha Blog", "Story", dualUrl)
                ),
                markDirty = false,
            )
            val boardsSnapshot = repo.domainStreams.boards.first()
            val reconciled =
                reconcileBoardPaginationFromDao(
                    paginationByBoardId =
                        mapOf(
                            BOARD_HN_ID to
                                BoardPaginationState(
                                    ephemeralItems =
                                        listOf(sampleEphemeralItem(feedEntryId, dualUrl))
                                )
                        ),
                    boardsSnapshot = boardsSnapshot,
                    dao = dao,
                )
            assertFalse(reconciled.getValue(BOARD_HN_ID).ephemeralItems.single().isFinished)
        } finally {
            env.close()
        }
    }

    private suspend fun pollOne(dao: RocheDao, feed: FeedRow, title: String, url: String): Int =
        upsertPolledFeedBatch(
                dao = dao,
                feed = feed,
                candidates = listOf(sampleCandidate(title, url)),
                nowIso = NOW_ISO,
                markDirty = true,
                nodeId = "test",
            )
            .newCount

    private suspend fun seedFeed(dao: RocheDao, id: String, url: String, title: String): FeedRow {
        val row = FeedRow(id = id, url = url, title = title, feedType = "rss")
        dao.upsertFeed(row, markDirty = false)
        return row
    }

    private suspend fun seedBoard(dao: RocheDao, id: String) {
        dao.upsertBoard(
            BoardEntity(
                id = id,
                adapterType = SCHEME_HACKER_NEWS,
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                sourceConfigJson = """{"section":"top"}""",
                title = "Hacker News",
                orderMode = "ranked",
                pollInterval = 30,
                isActive = true,
                snapshotHlc = "1-0001-t",
                createdAt = NOW_ISO,
                updatedAt = NOW_ISO,
                hlc = "1-0001-t",
            )
        )
    }

    private fun sampleCandidate(title: String, url: String): ParsedFeedCandidateItem =
        ParsedFeedCandidateItem(
            title = title,
            url = url,
            author = "Alice",
            summary = "Summary",
            contentHtml = "<p>Body</p>",
            contentType = "article",
            publishedAt = NOW_ISO,
            duration = null,
            thumbnailUrl = null,
            audioUrl = null,
        )

    private fun sampleEphemeralItem(linkedEntryId: String, url: String): BoardItemView =
        BoardItemView(
            boardId = BOARD_HN_ID,
            externalId = "88010",
            rank = 31,
            title = "Ephemeral Story",
            url = url,
            discussionUrl = "https://news.ycombinator.com/item?id=88010",
            author = "alice",
            domain = "alpha.example.com",
            publishedAt = null,
            score = 40,
            commentCount = 5,
            summary = null,
            selfTextHtml = null,
            metadataJson = "{}",
            fetchedAt = NOW_ISO,
            seenAt = null,
            dismissedAt = null,
            linkedEntryId = linkedEntryId,
            isInQueue = false,
            isStarred = false,
            isFinished = true,
            linkedFeedId = FEED_A_ID,
            linkedFeedTitle = "Alpha Blog",
            linkedInboxState = "unread",
            linkedReadProgress = 0.0,
            isDismissedInFeed = false,
            isEphemeralPageItem = true,
        )

    private fun sampleRow(
        id: String,
        feedId: String?,
        feedUrl: String?,
        feedTitle: String,
        title: String,
        url: String,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedUrl = feedUrl,
            feedTitle = feedTitle,
            title = title,
            url = url,
            author = "Alice",
            summary = "Summary",
            contentText = null,
            contentHtml = "<p>Body</p>",
            contentType = "article",
            status = ItemStatus.UNREAD.wireValue,
            inboxState = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = NOW_ISO,
            createdAt = NOW_ISO,
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
            readAt = null,
            thumbnailUrl = null,
            interactionUpdatedAt = null,
            audioUrl = null,
        )
}
