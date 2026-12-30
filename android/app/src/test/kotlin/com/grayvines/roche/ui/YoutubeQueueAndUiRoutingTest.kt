package com.grayvines.roche.ui

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.data.TestRocheEnv
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.boards.BoardPromoteParams
import com.grayvines.roche.data.boards.createOrReactivateBoardInTx
import com.grayvines.roche.data.boards.promoteBoardItemInTx
import com.grayvines.roche.data.catalog.CatalogEntryItem
import com.grayvines.roche.data.catalog.RankedCatalogEntry
import com.grayvines.roche.data.feeds.resolveDiscoveryFeedType
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.setItemReadAt
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.InboxEntry
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.ui.components.resolveCatalogEntryOpenAction
import com.grayvines.roche.ui.components.resolveInboxEntryOpenAction
import com.grayvines.roche.ui.home.buildInProgressMetaSuffix
import com.grayvines.roche.ui.inbox.buildInboxEntryMetaText
import com.grayvines.roche.ui.inbox.detectAutoSubscribeFeedType
import com.grayvines.roche.ui.inbox.resolveAddSheetModeForUrl
import com.grayvines.roche.ui.inbox.resolveSubmittedAddFeedType
import com.grayvines.roche.ui.queue.buildWantMetaLine
import com.grayvines.roche.ui.reader.resolveReaderEndCardModel
import com.grayvines.roche.ui.shell.AddSheetMode
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class YoutubeQueueAndUiRoutingTest {
    @TempDir lateinit var tempDir: File

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `addUrlToWantToRead routes videos to canonical Queue, canonicalizes URL, and STATUS_EXPR keeps them unarchived`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_queue_save.preferences_pb")
            try {
                val repo = env.repository
                val dao = env.database.dao()
                val saved =
                    repo.feeds.addUrlToWantToRead(
                        inputUrl = "https://youtu.be/dQw4w9WgXcQ?si=track",
                        titleOverride = "Queued Talk",
                    )
                assertEquals("Queue", saved.queueTitle)
                assertEquals(WANT_TO_READ_COLLECTION_ID, saved.queueCollectionId)

                assertEquals(null, dao.getCollectionSpecBySlug("want:videos"))
                val queueMembers = dao.getCollectionMemberships(WANT_TO_READ_COLLECTION_ID)
                assertEquals(1, queueMembers.size)

                val entryId = queueMembers.single().entryId
                val item = dao.getItemById(entryId)!!
                assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", item.url)

                // Even after marking readAt, STATUS_EXPR keeps queued video entries unarchived.
                dao.setItemReadAt(entryId, "2026-06-01T10:00:00Z")
                assertEquals("unread", dao.getItemById(entryId)?.status)
                assertTrue(entryId in dao.getAllWantEntryIds())
            } finally {
                env.close()
            }
        }

    @Test
    fun `BoardDaoOps queues YouTube video into canonical Queue and clears it on finish`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_board_queue.preferences_pb")
            try {
                val dao = env.database.dao()
                val board =
                    dao.createOrReactivateBoardInTx(
                        adapterType = BoardAdapterType.HACKER_NEWS,
                        sourceKey = "top",
                        sourceUrl = "https://news.ycombinator.com/",
                        sourceConfigJson = """{"section":"top"}""",
                        title = "HN Top",
                        defaultTitle = "HN Top",
                        orderMode = "ranked",
                        pollInterval = 30,
                    )
                val boardItem = buildBoardVideoItem(board.id)
                val queued =
                    dao.promoteBoardItemInTx(
                        BoardPromoteParams(
                            board = board,
                            item = boardItem,
                            action = BoardPromoteAction.QUEUE,
                        )
                    )
                assertEquals("Queue", queued.result.queueTitle)
                assertEquals(null, dao.getCollectionSpecBySlug("want:videos"))
                assertTrue(
                    dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, queued.result.entryId) >
                        0
                )

                dao.promoteBoardItemInTx(
                    BoardPromoteParams(
                        board = board,
                        item = boardItem,
                        action = BoardPromoteAction.FINISH,
                    )
                )
                assertEquals(
                    0,
                    dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, queued.result.entryId),
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `MainViewModel ToggleWantToRead queues video into canonical Queue with Queue snackbar`() =
        runTest {
            val env = TestRocheEnv(tempDir, "yt_vm_toggle.preferences_pb")
            val dao = env.database.dao()
            dao.upsertFeed(buildYoutubeFeedRow())
            dao.upsertItem(buildVideoInboxRow())
            val viewModel = MainViewModel(env.repository, env.settings)
            try {
                val inboxJob =
                    launch(UnconfinedTestDispatcher()) { viewModel.inboxState.collect {} }
                val shellJob =
                    launch(UnconfinedTestDispatcher()) { viewModel.shellState.collect {} }
                viewModel.inboxState.first { state -> "yt-inbox-1" in state.entryById }

                viewModel.dispatch(MainAction.ToggleWantToRead("yt-inbox-1"))
                val updated =
                    viewModel.shellState.first { state -> state.statusBanner == "Added to Queue" }

                assertEquals(null, dao.getCollectionSpecBySlug("want:videos"))
                assertTrue(
                    dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "yt-inbox-1") > 0
                )
                assertEquals("Added to Queue", updated.statusBanner)
                inboxJob.cancel()
                shellJob.cancel()
            } finally {
                viewModel.playerController.releaseController()
                runBlocking { viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                env.close()
            }
        }

    @Test
    fun `video entries launch externally in Inbox, Home, and Queue while Reader end card says Finished watching`() {
        val openedReaderIds = mutableListOf<String>()
        val openedExternalUrls = mutableListOf<String>()
        val videoEntry = buildSampleEntry("vid-1", ContentType.VIDEO, EntryKind.VIDEO)
        val articleEntry = buildSampleEntry("art-1", ContentType.ARTICLE, EntryKind.ARTICLE)

        resolveInboxEntryOpenAction(videoEntry, openedReaderIds::add, openedExternalUrls::add)()
        resolveInboxEntryOpenAction(articleEntry, openedReaderIds::add, openedExternalUrls::add)()
        assertEquals(listOf("art-1"), openedReaderIds)
        assertEquals(listOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ"), openedExternalUrls)

        openedReaderIds.clear()
        openedExternalUrls.clear()
        resolveCatalogEntryOpenAction(
                entryId = "vid-1",
                externalUrl = videoEntry.url,
                readableIds = setOf("vid-1"),
                onOpenReader = openedReaderIds::add,
                onOpenExternalUrl = openedExternalUrls::add,
                entryKind = EntryKind.VIDEO,
            )!!
            .invoke()
        assertTrue(openedReaderIds.isEmpty())
        assertEquals(listOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ"), openedExternalUrls)

        assertEquals(
            "Finished watching?",
            resolveReaderEndCardModel(videoEntry, isLocalPdf = false).headingText,
        )
        assertEquals(
            "Finished reading?",
            resolveReaderEndCardModel(articleEntry, isLocalPdf = false).headingText,
        )
        assertFalse(resolveReaderEndCardModel(videoEntry, isLocalPdf = false).showUnfinishCta)
    }

    @Test
    fun `video duration surfaces in Inbox, Home Continue, and Queue metadata`() {
        val videoEntry =
            buildSampleEntry("vid-dur-1", ContentType.VIDEO, EntryKind.VIDEO)
                .copy(duration = "14:20", readProgress = 0.42)
        val articleEntry =
            buildSampleEntry("art-dur-1", ContentType.ARTICLE, EntryKind.ARTICLE)
                .copy(duration = "5m", readProgress = 0.42)

        assertTrue(buildInboxEntryMetaText(videoEntry).contains("14:20"))
        assertFalse(buildInboxEntryMetaText(articleEntry).contains("5m"))
        assertEquals("· 14:20 · 42%", buildInProgressMetaSuffix(videoEntry))
        assertEquals("· 42%", buildInProgressMetaSuffix(articleEntry))

        val rankedVideo =
            RankedCatalogEntry(
                entry =
                    CatalogEntryItem(
                        id = "vid-dur-1",
                        kind = EntryKind.VIDEO,
                        title = "Systems Talk",
                        creators = listOf("Channel"),
                        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                        publishedAt = null,
                        releaseYear = null,
                        summary = null,
                        thumbnailUrl = null,
                        identifiers = emptyList(),
                    ),
                rank = 1,
                mean = 0.0,
                variance = 1.0,
                scoreOutOfTen = 5.0,
                tier = null,
                addedAt = "2026-06-01T10:00:00Z",
            )
        val queueMeta =
            buildWantMetaLine(
                item = rankedVideo,
                now = Instant.parse("2026-06-01T12:00:00Z"),
                duration = "14:20",
            )
        assertTrue(queueMeta.contains("14:20"))
        assertTrue(queueMeta.contains("Video"))
    }

    @Test
    fun `AddUrlOrFeedBottomSheet detects YouTube, arXiv, and respects FeedType selector`() {
        // Channel handle switches mode to SUBSCRIBE_FEED and detects YouTube
        assertEquals(
            AddSheetMode.SUBSCRIBE_FEED,
            resolveAddSheetModeForUrl(
                nextUrl = "@Veritasium",
                currentMode = AddSheetMode.WANT_TO_READ,
                initialMode = AddSheetMode.WANT_TO_READ,
                modeManuallyPicked = false,
            ),
        )
        assertEquals(FeedType.YOUTUBE, detectAutoSubscribeFeedType("@Veritasium"))
        assertEquals(
            FeedType.YOUTUBE,
            resolveSubmittedAddFeedType("@Veritasium", feedTypeOverride = FeedType.PODCAST),
        )

        // YouTube watch URL stays in Queue when queuing, but detects YouTube if subscribing
        assertEquals(
            AddSheetMode.WANT_TO_READ,
            resolveAddSheetModeForUrl(
                nextUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                currentMode = AddSheetMode.WANT_TO_READ,
                initialMode = AddSheetMode.WANT_TO_READ,
                modeManuallyPicked = false,
            ),
        )
        assertEquals(
            FeedType.YOUTUBE,
            resolveSubmittedAddFeedType(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                feedTypeOverride = FeedType.PODCAST,
            ),
        )

        // arXiv feed detects ARXIV even if Podcast was selected
        assertEquals(
            FeedType.ARXIV,
            resolveSubmittedAddFeedType(
                "https://rss.arxiv.org/rss/cs.AI",
                feedTypeOverride = FeedType.PODCAST,
            ),
        )

        // Regular blog/RSS URL stays Auto (null) by default and honors explicit RSS/Podcast choice
        assertEquals(
            null,
            resolveSubmittedAddFeedType(
                "https://blog.example.com/feed.xml",
                feedTypeOverride = null,
            ),
        )
        assertEquals(
            FeedType.RSS,
            resolveSubmittedAddFeedType(
                "https://blog.example.com/feed.xml",
                feedTypeOverride = FeedType.RSS,
            ),
        )
        assertEquals(
            FeedType.PODCAST,
            resolveSubmittedAddFeedType(
                "https://blog.example.com/feed.xml",
                feedTypeOverride = FeedType.PODCAST,
            ),
        )

        // Clearing an auto-switched URL reverts mode back to initialMode
        assertEquals(
            AddSheetMode.WANT_TO_READ,
            resolveAddSheetModeForUrl(
                nextUrl = "",
                currentMode = AddSheetMode.SUBSCRIBE_FEED,
                initialMode = AddSheetMode.WANT_TO_READ,
                modeManuallyPicked = false,
            ),
        )

        // FeedDiscovery never overrides inferred youtube or arxiv with podcast
        assertEquals(
            FeedType.YOUTUBE.wireValue,
            resolveDiscoveryFeedType(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UC123",
                FeedType.PODCAST.wireValue,
            ),
        )
        assertEquals(
            FeedType.ARXIV.wireValue,
            resolveDiscoveryFeedType(
                "https://rss.arxiv.org/rss/cs.AI",
                FeedType.PODCAST.wireValue,
            ),
        )
        assertEquals(
            FeedType.PODCAST.wireValue,
            resolveDiscoveryFeedType(
                "https://feeds.example.com/podcast.xml",
                FeedType.PODCAST.wireValue,
            ),
        )
    }

    private fun buildBoardVideoItem(boardId: String): BoardItemView =
        BoardItemView(
            boardId = boardId,
            externalId = "9001",
            rank = 1,
            title = "Systems Talk",
            url = "https://www.youtube.com/watch?v=sysTalk1234",
            discussionUrl = null,
            author = null,
            domain = "youtube.com",
            publishedAt = null,
            score = null,
            commentCount = null,
            summary = null,
            selfTextHtml = null,
            fetchedAt = "2026-06-01T00:00:00Z",
        )

    private fun buildYoutubeFeedRow(): FeedRow =
        FeedRow(
            id = "yt-feed-1",
            title = "Main Channel",
            url = "https://www.youtube.com/feeds/videos.xml?channel_id=UC_x5XG1OV2P6uZZ5FSM9Ttw",
            feedType = "youtube",
            isActive = true,
        )

    private fun buildVideoInboxRow(): InboxItemRow =
        InboxItemRow(
            id = "yt-inbox-1",
            feedId = "yt-feed-1",
            feedTitle = "Main Channel",
            title = "Deep Dive Video",
            url = "https://www.youtube.com/watch?v=deepDive123",
            author = "Main Channel",
            summary = "Notes",
            contentText = null,
            contentHtml = "<p>Notes</p>",
            contentType = "video",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T00:00:00Z",
            createdAt = "2026-06-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "14:20",
            entryKind = "video",
        )

    private fun buildSampleEntry(id: String, type: ContentType, kind: EntryKind): InboxEntry =
        InboxEntry(
            id = id,
            feedId = "yt-feed",
            feedTitle = "Channel",
            title = "Talk",
            url =
                if (type == ContentType.VIDEO) {
                    "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
                } else {
                    "https://example.com/post"
                },
            author = "Host",
            summary = "Desc",
            contentText = null,
            contentHtml = "<p>Desc</p>",
            contentType = type,
            status = ItemStatus.UNREAD,
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-06-01T00:00:00Z",
            createdAt = "2026-06-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "12:00",
            tags = emptyList(),
            entryKind = kind,
        )
}
