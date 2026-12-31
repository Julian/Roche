package com.grayvines.roche.data

import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.throwIfFailure
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.boards.HackerNewsSection
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItems
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.ItemStatus
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val TEST_FEED_ID = "feed-example-blog"
private const val TEST_FEED_URL = "https://blog.example.com/feed.xml"
private const val TEST_DEEP_URL = "http://www.blog.example.com/posts/deep/?utm_source=rss"
private const val TEST_DONE_URL = "https://blog.example.com/posts/done"
private const val TEST_PROGRESS = 0.45
private const val PROGRESS_EPS = 1e-6
private const val SAMPLE_BLOG_RSS_XML =
    """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Example Blog</title><link>https://blog.example.com/</link><item><title>Deep Dive Post</title><link>https://www.blog.example.com/posts/deep/?utm_source=rss</link><description>RSS summary</description></item><item><title>Finished Essay</title><link>http://blog.example.com/posts/done?utm_medium=feed</link><description>Done summary</description></item></channel></rss>"""

class BoardFeedSyncTest {
    @TempDir lateinit var tempDir: File

    private val fakeBoardAndFeedTransport = HttpTransport { req ->
        when (req.url) {
            HackerNewsSection.TOP.apiStoriesUrl -> HttpResponse(200, "[7001, 7002]")
            "https://hacker-news.firebaseio.com/v0/item/7001.json" ->
                HttpResponse(
                    200,
                    """{"id":7001,"title":"Deep Dive (HN)","url":"https://blog.example.com/posts/deep","by":"alice","score":210,"descendants":142,"time":1730000000}""",
                )
            "https://hacker-news.firebaseio.com/v0/item/7002.json" ->
                HttpResponse(
                    200,
                    """{"id":7002,"title":"Finished Essay (HN)","url":"https://www.blog.example.com/posts/done/","by":"bob","score":120,"descendants":19,"time":1730000100}""",
                )
            TEST_FEED_URL -> HttpResponse(200, SAMPLE_BLOG_RSS_XML)
            else -> HttpResponse(404, "not found")
        }
    }

    @Test
    fun `board matches feed variants and exposes live HN comments in regular reader`() = runTest {
        val env = TestRocheEnv(tempDir, "board_feed_match_test.preferences_pb")
        val repo = mockRepository(env.database, env.settings, transport = fakeBoardAndFeedTransport)
        try {
            val (deepId, doneId) = seedFeedWithTwoPosts(env.database.dao(), repo)
            val board =
                repo.boards
                    .createBoard(BoardAdapterType.HACKER_NEWS, "https://news.ycombinator.com/")
                    .getOrThrow()
            val boardsSnap = repo.domainStreams.boards.first()
            val items = boardsSnap.boardItems[board.id].orEmpty()
            assertEquals(2, items.size)

            val item1 = items.first { it.externalId == "7001" }
            assertEquals(deepId, item1.linkedEntryId)
            assertEquals(TEST_FEED_ID, item1.linkedFeedId)
            assertEquals("Example Blog", item1.linkedFeedTitle)
            assertTrue(item1.isInFeed)
            assertEquals(TEST_PROGRESS, item1.linkedReadProgress, PROGRESS_EPS)
            assertFalse(item1.isDismissed)

            val item2 = items.first { it.externalId == "7002" }
            assertEquals(doneId, item2.linkedEntryId)
            assertTrue(item2.isFinished)
            assertFalse(item2.isDismissed)

            val loadedEntry = requireNotNull(repo.inbox.loadInboxEntry(deepId))
            assertEquals(1, loadedEntry.discussions.size)
            assertEquals(
                "Hacker News (142 comments)",
                loadedEntry.discussions.first().displayLabel,
            )
            assertEquals(
                "https://news.ycombinator.com/item?id=7001",
                loadedEntry.discussions.first().url,
            )

            val readerDomain =
                repo.domainStreams
                    .readerStamped(flowOf(ReaderTargetSpec(readerEntryId = deepId)), flowOf(null))
                    .first()
                    .first
            val readerEntry = requireNotNull(readerDomain.entryById[deepId])
            assertEquals(1, readerEntry.discussions.size)
            assertEquals(
                "Hacker News (142 comments)",
                readerEntry.discussions.first().displayLabel,
            )
            assertEquals(
                "https://news.ycombinator.com/item?id=7001",
                readerEntry.discussions.first().url,
            )
        } finally {
            env.close()
        }
    }

    @Test
    fun `board and feed dismissal couple bidirectionally without unfinishing completed stories`() =
        runTest {
            val env = TestRocheEnv(tempDir, "board_feed_dismiss_test.preferences_pb")
            val repo =
                mockRepository(env.database, env.settings, transport = fakeBoardAndFeedTransport)
            try {
                val dao = env.database.dao()
                val (deepId, doneId) = seedFeedWithTwoPosts(dao, repo)
                val board =
                    repo.boards
                        .createBoard(BoardAdapterType.HACKER_NEWS, "https://news.ycombinator.com/")
                        .getOrThrow()

                repo.inbox.setArchiveStateWithSnapshot(deepId, archived = true)
                val dismissed1 =
                    repo.domainStreams.boards.first().boardItems[board.id].orEmpty().first {
                        it.externalId == "7001"
                    }
                assertTrue(dismissed1.isDismissedInFeed)
                assertTrue(dismissed1.isDismissed)

                assertTrue(repo.boards.undismissBoardItem(board.id, "7001"))
                assertEquals(
                    ItemStatus.UNREAD,
                    repo.inbox.loadInboxEntry(deepId)?.status,
                )

                assertTrue(repo.boards.dismissBoardItem(board.id, "7001"))
                assertEquals(
                    ItemStatus.ARCHIVED,
                    repo.inbox.loadInboxEntry(deepId)?.status,
                )

                repo.inbox.setArchiveStateWithSnapshot(deepId, archived = false)
                assertNull(dao.getBoardItemState(board.id, "7001")?.dismissedAt)
                assertFalse(
                    repo.domainStreams.boards
                        .first()
                        .boardItems[board.id]
                        .orEmpty()
                        .first { it.externalId == "7001" }
                        .isDismissed
                )

                assertTrue(repo.boards.dismissBoardItem(board.id, "7002"))
                assertTrue(repo.inbox.loadInboxEntry(doneId)?.isFinished == true)
            } finally {
                env.close()
            }
        }

    @Test
    fun `reverse order board finish and dismiss deduplicate when local feed polls later`() =
        runTest {
            val env = TestRocheEnv(tempDir, "board_reverse_dedup_test.preferences_pb")
            val repo =
                mockRepository(env.database, env.settings, transport = fakeBoardAndFeedTransport)
            try {
                val board =
                    repo.boards
                        .createBoard(BoardAdapterType.HACKER_NEWS, "https://news.ycombinator.com/")
                        .getOrThrow()

                val promoted =
                    repo.boards
                        .promoteBoardItem(board.id, "7002", BoardPromoteAction.FINISH)
                        .getOrThrow()
                assertTrue(repo.boards.dismissBoardItem(board.id, "7001"))

                repo.feeds
                    .discoverAndSubscribeFeed(TEST_FEED_URL, titleOverride = "Example Blog")
                    .throwIfFailure()
                val snap = repo.loadTestWorkspaceSnapshot()
                val feed = snap.feeds.single()

                val finishedEntry = snap.entries.first { it.id == promoted.entryId }
                assertEquals(feed.id, finishedEntry.feedId)
                assertTrue(finishedEntry.isFinished)
                assertTrue(finishedEntry.inFeedInbox)
                assertEquals(ItemStatus.ARCHIVED, finishedEntry.status)
                assertEquals(
                    "dismissed",
                    env.database.dao().getEntryStateById(promoted.entryId)?.inboxState,
                )

                val dismissedEntry = snap.entries.first { it.title == "Deep Dive Post" }
                assertEquals(feed.id, dismissedEntry.feedId)
                assertFalse(dismissedEntry.isFinished)
                assertTrue(dismissedEntry.inFeedInbox)
                assertEquals(ItemStatus.ARCHIVED, dismissedEntry.status)
                assertEquals(
                    "dismissed",
                    env.database.dao().getEntryStateById(dismissedEntry.id)?.inboxState,
                )
            } finally {
                env.close()
            }
        }

    private suspend fun seedFeedWithTwoPosts(
        dao: RocheDao,
        repo: RocheRepository,
    ): Pair<String, String> {
        dao.upsertFeed(
            FeedRow(
                id = TEST_FEED_ID,
                url = TEST_FEED_URL,
                title = "Example Blog",
                feedType = "rss",
            ),
            markDirty = false,
        )
        val deepId = deterministicItemId(TEST_FEED_URL, TEST_DEEP_URL)
        val doneId = deterministicItemId(TEST_FEED_URL, TEST_DONE_URL)
        dao.upsertItems(
            listOf(
                sampleFeedItemRow(deepId, "Deep Dive Post", TEST_DEEP_URL, TEST_PROGRESS),
                sampleFeedItemRow(doneId, "Finished Essay", TEST_DONE_URL, 0.0),
            ),
            markDirty = false,
        )
        assertNotNull(repo.inbox.markFeedItemFinished(doneId))
        return deepId to doneId
    }

    private fun sampleFeedItemRow(
        id: String,
        title: String,
        url: String,
        progress: Double,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = TEST_FEED_ID,
            feedUrl = TEST_FEED_URL,
            feedTitle = "Example Blog",
            title = title,
            url = url,
            author = "Alice",
            summary = "Summary",
            contentText = null,
            contentHtml = "<p>Article body</p>",
            contentType = "article",
            status = ItemStatus.UNREAD.wireValue,
            inboxState = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-01-01T01:00:00Z",
            createdAt = "2026-01-01T01:00:00Z",
            readProgress = progress,
            thumbnailMediaId = null,
            duration = null,
            readAt = null,
            thumbnailUrl = null,
            interactionUpdatedAt = null,
            audioUrl = null,
        )
}
