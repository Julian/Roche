package com.grayvines.roche.data

import com.grayvines.roche.core.LocalMutationNotifier
import com.grayvines.roche.data.boards.BoardAdapterRegistry
import com.grayvines.roche.data.boards.BoardItemView
import com.grayvines.roche.data.boards.BoardPromoteAction
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.sync.ServerConnectivityState
import com.grayvines.roche.media.OfflineCacheManager
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RepositoryDecompositionTest {
    @TempDir lateinit var tempDir: File

    private var envOrNull: TestRocheEnv? = null
    private val env: TestRocheEnv
        get() = checkNotNull(envOrNull)

    @BeforeEach
    fun setUp() {
        envOrNull = TestRocheEnv(tempDir)
    }

    @AfterEach
    fun tearDown() {
        envOrNull?.close()
        envOrNull = null
    }

    @Test
    fun `catalog store notifies injected LocalMutationNotifier without repository wiring`() =
        runTest {
            val probe = MutationLockProbe(env.database.writeLock)
            val catalog =
                CatalogStore(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    mutationNotifier = probe.notifier,
                )

            catalog.logEntry(
                UpsertCatalogEntryInput(
                    kind = EntryKind.BOOK,
                    title = "The Timeless Way of Building",
                    creators = listOf("Christopher Alexander"),
                ),
                ConsumptionStatus.CONSUMED,
            )

            assertEquals(1, probe.count)
            assertFalse(probe.observedLocked, "Notifier must run after DbWriteLock release")
        }

    @Test
    fun `markFeedItemFinished and auto-finish notify once after releasing DbWriteLock`() = runTest {
        val probe = MutationLockProbe(env.database.writeLock)
        val inbox = buildTestInboxRepository(env, probe.notifier)
        env.database.dao().upsertItem(testInboxRow("item-finish", "https://example.com/a"))
        env.database.dao().upsertItem(testInboxRow("item-progress", "https://example.com/b"))
        env.database.dao().upsertItem(testInboxRow("item-remote", "https://example.com/c"))

        assertNotNull(inbox.markFeedItemFinished("item-finish"))
        assertEquals(1, probe.count)
        assertFalse(probe.observedLocked)

        // Below threshold with syncRemote = false must not notify
        inbox.updateReadProgress("item-progress", progress = 0.4, syncRemote = false)
        assertEquals(1, probe.count)

        // Auto-finish crossing threshold notifies once outside writeLock; repeat emits 0
        inbox.updateReadProgress("item-progress", progress = 0.99, syncRemote = false)
        assertEquals(2, probe.count)
        assertFalse(probe.observedLocked)
        inbox.updateReadProgress("item-progress", progress = 0.99, syncRemote = false)
        assertEquals(2, probe.count)

        // Auto-finish with syncRemote = true notifies once (not twice) outside writeLock
        inbox.updateReadProgress("item-remote", progress = 0.99, syncRemote = true)
        assertEquals(3, probe.count)
        assertFalse(probe.observedLocked)
    }

    @Test
    fun `subscribeFeedInBackground requires managed scope and runs on injected scope`() = runTest {
        assertThrows(IllegalStateException::class.java) {
            env.repository.feeds.subscribeFeedInBackground("https://example.com/feed.xml")
        }

        val managedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val rssXml =
                "<rss version=\"2.0\"><channel>" +
                    "<title>Managed Scope Feed</title>" +
                    "<link>https://example.com</link>" +
                    "<item><title>Post</title><link>https://example.com/post</link></item>" +
                    "</channel></rss>"
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(statusCode = 200, body = rssXml) },
                    backgroundScope = managedScope,
                )
            val completed = CompletableDeferred<Result<SaveUrlResult>>()
            repo.feeds.subscribeFeedInBackground(
                inputUrl = "https://example.com/feed.xml",
                onComplete = { completed.complete(it) },
            )
            val result = completed.await()
            assertTrue(result.isSuccess)
            assertEquals("Managed Scope Feed", result.getOrThrow().title)
        } finally {
            managedScope.cancel()
        }
    }

    @Test
    fun `unfinishBoardItem atomically marks seen and emits one post-lock notification`() = runTest {
        assertSame(env.repository.snapshotStream.snapshot, env.repository.snapshot)

        val probe = MutationLockProbe(env.database.writeLock)
        val boards = buildTestBoardRepository(env, probe.notifier)
        val created = boards.createBoard(BoardAdapterType.HACKER_NEWS, "top").getOrThrow()
        val promoted =
            boards
                .promoteBoardItem(
                    boardId = created.id,
                    externalId = "42",
                    action = BoardPromoteAction.FINISH,
                    fallbackItem = sampleBoardItem(created.id, "42"),
                )
                .getOrThrow()
        // Clear board_item_states so unfinishBoardItem must genuinely write seenAt
        env.database.inWriteTx {
            env.database.dao().pruneExpiredBoardItemStates("2099-01-01T00:00:00Z")
        }
        assertNull(env.database.dao().getBoardItemState(created.id, "42"))
        probe.reset()

        boards.unfinishBoardItem(created.id, "42", promoted.entryId).getOrThrow()

        assertEquals(1, probe.count)
        assertFalse(probe.observedLocked)
        assertNotNull(env.database.dao().getBoardItemState(created.id, "42")?.seenAt)
    }

    @Test
    fun `focused repositories reject mismatched CatalogStore writeLock`() {
        val mismatchedCatalog = CatalogStore(dao = env.database.dao(), writeLock = DbWriteLock())
        val transport = { _: HttpRequest -> HttpResponse(statusCode = 200, body = "{}") }
        val fetcher = PublicWebFetcher(transport)
        val offlineCache =
            OfflineCacheManager(
                dao = env.database.dao(),
                serverApi = tailnetServerApi(transport),
                publicWebFetcher = fetcher,
                settings = env.settings,
                writeLock = env.database.writeLock,
            )
        val syncManager = env.repository.sync
        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceSnapshotStream(env.database, mismatchedCatalog, syncManager)
        }
        assertThrows(IllegalArgumentException::class.java) {
            InboxRepository(
                database = env.database,
                catalog = mismatchedCatalog,
                offlineCacheManager = offlineCache,
                localPeerIdProvider = { "peer" },
                mutationNotifier = LocalMutationNotifier.NO_OP,
                latestSnapshotProvider = { null },
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            FeedRepository(
                database = env.database,
                serverApi = tailnetServerApi(transport),
                publicWebFetcher = fetcher,
                settings = env.settings,
                catalog = mismatchedCatalog,
                offlineCacheManager = offlineCache,
                syncManager = syncManager,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            BoardRepository(
                database = env.database,
                publicWebFetcher = fetcher,
                settings = env.settings,
                catalog = mismatchedCatalog,
                boardAdapterRegistry = BoardAdapterRegistry.default(fetcher),
                syncManager = syncManager,
                feedRepository = env.repository.feeds,
            )
        }
    }

    @Test
    fun `shared ServerConnectivityState coordinates backoff and auth state without cycles`() =
        runTest {
            var nowMs = 10_000L
            val connectivity = ServerConnectivityState(isVpnActive = { true }, clockMs = { nowMs })
            val serverUrl = "https://roche.tail.ts.net"
            assertTrue(connectivity.isServerEndpointReachable(serverUrl))

            // Transport failure recorded before repository creation must still apply to SyncManager
            connectivity.recordTransportFailure()
            assertFalse(connectivity.isServerEndpointReachable(serverUrl))

            val repo =
                RocheRepository.create(
                    database = env.database,
                    serverApi = tailnetServerApi { HttpResponse(statusCode = 200, body = "{}") },
                    settings = env.settings,
                    networkTierProvider = tailnetNetworkTierProvider(),
                    clockMs = { nowMs },
                    serverConnectivity = connectivity,
                )
            assertTrue(repo.sync.isServerInBackoff())

            repo.sync.resetServerBackoff()
            assertFalse(repo.sync.isServerInBackoff())
            assertTrue(connectivity.isServerEndpointReachable(serverUrl))

            // Backoff expires via shared clock
            connectivity.recordTransportFailure()
            assertTrue(repo.sync.isServerInBackoff())
            nowMs += 31_000L
            assertFalse(repo.sync.isServerInBackoff())
            assertTrue(connectivity.isServerEndpointReachable(serverUrl))

            repo.sync.recordServerAuthFailure(IllegalStateException("401 unauthorized"))
            assertTrue(repo.sync.isServerInBackoff())
            assertFalse(connectivity.isServerEndpointReachable(serverUrl))

            repo.sync.clearServerConfigState()
            assertFalse(repo.sync.isServerInBackoff())
            assertTrue(connectivity.isServerEndpointReachable(serverUrl))
        }
}

private class MutationLockProbe(private val writeLock: DbWriteLock) {
    private val counter = AtomicInteger(0)
    private val lockedFlag = AtomicBoolean(false)

    val count: Int
        get() = counter.get()

    val observedLocked: Boolean
        get() = lockedFlag.get()

    val notifier: LocalMutationNotifier = LocalMutationNotifier {
        if (writeLock.isLocked) {
            lockedFlag.set(true)
        }
        counter.incrementAndGet()
    }

    fun reset() {
        counter.set(0)
        lockedFlag.set(false)
    }
}

private fun buildTestInboxRepository(
    env: TestRocheEnv,
    notifier: LocalMutationNotifier,
): InboxRepository {
    val catalog =
        CatalogStore(
            dao = env.database.dao(),
            writeLock = env.database.writeLock,
            mutationNotifier = notifier,
        )
    val transport = { _: HttpRequest -> HttpResponse(statusCode = 200, body = "{}") }
    val offlineCache =
        OfflineCacheManager(
            dao = env.database.dao(),
            serverApi = tailnetServerApi(transport),
            publicWebFetcher = PublicWebFetcher(transport),
            settings = env.settings,
            writeLock = env.database.writeLock,
        )
    return InboxRepository(
        database = env.database,
        catalog = catalog,
        offlineCacheManager = offlineCache,
        localPeerIdProvider = { "peer-test" },
        mutationNotifier = notifier,
        latestSnapshotProvider = { null },
    )
}

private fun buildTestBoardRepository(
    env: TestRocheEnv,
    notifier: LocalMutationNotifier,
): BoardRepository {
    val transport = { _: HttpRequest -> HttpResponse(statusCode = 200, body = "[]") }
    val fetcher = PublicWebFetcher(transport)
    val registry = BoardAdapterRegistry.default(fetcher)
    val offlineCache =
        OfflineCacheManager(
            dao = env.database.dao(),
            serverApi = tailnetServerApi(transport),
            publicWebFetcher = fetcher,
            settings = env.settings,
            writeLock = env.database.writeLock,
        )
    val catalog =
        CatalogStore(
            dao = env.database.dao(),
            writeLock = env.database.writeLock,
            mutationNotifier = notifier,
        )
    val syncManager =
        SyncManager(
            database = env.database,
            serverApi = tailnetServerApi(transport),
            settings = env.settings,
            networkTierProvider = tailnetNetworkTierProvider(),
            publicWebFetcher = fetcher,
            boardAdapterRegistry = registry,
            offlineCacheManager = offlineCache,
            catalogSync = catalog,
        )
    val feeds =
        FeedRepository(
            database = env.database,
            serverApi = tailnetServerApi(transport),
            publicWebFetcher = fetcher,
            settings = env.settings,
            catalog = catalog,
            offlineCacheManager = offlineCache,
            syncManager = syncManager,
            mutationNotifier = notifier,
        )
    return BoardRepository(
        database = env.database,
        publicWebFetcher = fetcher,
        settings = env.settings,
        catalog = catalog,
        boardAdapterRegistry = registry,
        syncManager = syncManager,
        feedRepository = feeds,
        mutationNotifier = notifier,
    )
}

private fun sampleBoardItem(boardId: String, externalId: String): BoardItemView =
    BoardItemView(
        boardId = boardId,
        externalId = externalId,
        rank = 1,
        title = "SQLite Architecture",
        url = "https://example.com/sqlite",
        discussionUrl = "https://news.ycombinator.com/item?id=$externalId",
        author = "alice",
        domain = "example.com",
        publishedAt = "2026-01-01T00:00:00Z",
        score = 100,
        commentCount = 25,
        summary = null,
        selfTextHtml = null,
        fetchedAt = "2026-01-01T00:00:00Z",
    )

private fun testInboxRow(id: String, url: String): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = null,
        feedTitle = "Saved",
        title = "Sample $id",
        url = url,
        author = null,
        summary = null,
        contentText = null,
        contentHtml = null,
        contentType = "article",
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = null,
        createdAt = "2026-01-01T00:00:00Z",
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
        inboxState = "unread",
    )
