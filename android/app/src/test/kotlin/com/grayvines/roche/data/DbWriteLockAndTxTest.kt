package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.upsertFeeds
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.EntryKind
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val TX_TEST_NOW_ISO = "2026-11-25T12:00:00Z"
private const val TX_TEST_PEER = "tx-test-peer"
private const val CONCURRENT_WRITER_COUNT = 6

class DbWriteLockAndTxTest {
    @TempDir lateinit var tempDir: File

    private var managedDbOrNull: ManagedTestDatabase? = null
    private val database: RocheDatabase
        get() = (managedDbOrNull ?: ManagedTestDatabase().also { managedDbOrNull = it }).database

    @AfterEach
    fun tearDown() {
        managedDbOrNull?.close()
        managedDbOrNull = null
    }

    @Test
    fun `inWriteTx returns typed values rolls back on error and releases write lock`() = runTest {
        val dao = database.dao()
        val insertedId = database.inWriteTx {
            val hlc = PersistedHlcClock.tickInTx(dao, TX_TEST_PEER)
            dao.upsertEntry(testEntry("tx-ok", "Committed Entry", hlc))
            "tx-ok"
        }
        assertEquals("Committed Entry", dao.getEntryById(insertedId)?.title)

        val failure = runCatching {
            database.inWriteTx<Unit> {
                val hlc = PersistedHlcClock.tickInTx(dao, TX_TEST_PEER)
                dao.upsertEntry(testEntry("tx-rolled-back", "Should Rollback", hlc))
                error("boom")
            }
        }
        assertEquals("boom", failure.exceptionOrNull()?.message)
        assertNull(dao.getEntryById("tx-rolled-back"))

        // Lock must be released cleanly so subsequent writers succeed.
        val recoveredTitle = database.inWriteTx {
            val hlc = PersistedHlcClock.tickInTx(dao, TX_TEST_PEER)
            dao.upsertEntry(testEntry("tx-after-error", "Recovered Entry", hlc))
            dao.getEntryById("tx-after-error")?.title
        }
        assertEquals("Recovered Entry", recoveredTitle)
    }

    @Test
    fun `DbWriteLock supports same-coroutine reentrancy and serializes concurrent coroutines`() =
        runTest {
            val lock = database.writeLock
            val dao = database.dao()

            val nestedResult = lock.withLock {
                lock.withWriteTx(dao) {
                    val hlc = PersistedHlcClock.tickInTx(dao, TX_TEST_PEER)
                    dao.upsertEntry(testEntry("reentrant-entry", "Reentrant", hlc))
                    "nested-ok"
                }
            }
            assertEquals("nested-ok", nestedResult)
            assertEquals("Reentrant", dao.getEntryById("reentrant-entry")?.title)

            val activeInside = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            val firstEntered = CompletableDeferred<Unit>()
            val allowFirstExit = CompletableDeferred<Unit>()
            withContext(Dispatchers.Default) {
                val jobs =
                    (0 until CONCURRENT_WRITER_COUNT).map { index ->
                        async {
                            lock.withLock {
                                val concurrent = activeInside.incrementAndGet()
                                maxConcurrent.accumulateAndGet(concurrent, ::maxOf)
                                if (index == 0) {
                                    firstEntered.complete(Unit)
                                    allowFirstExit.await()
                                }
                                activeInside.decrementAndGet()
                            }
                        }
                    }
                firstEntered.await()
                allowFirstExit.complete(Unit)
                jobs.awaitAll()
            }
            assertEquals(1, maxConcurrent.get())
        }

    @Test
    fun `coordinator and peer sync reject mismatched CatalogStore writeLock`() = runTest {
        val env = TestRocheEnv(tempDir, "lock_mismatch.preferences_pb")
        try {
            assertSame(env.database.writeLock, env.repository.catalog.writeLock)
            ManagedTestDatabase().use { other ->
                val mismatchedCatalog = CatalogStore(other.database)
                val api = tailnetServerApi { HttpResponse(200, "{}") }

                assertThrows(IllegalArgumentException::class.java) {
                    PeerSyncCoordinator(
                        dao = env.database.dao(),
                        serverApi = api,
                        writeLock = env.database.writeLock,
                        catalogStore = mismatchedCatalog,
                    )
                }
                val syncError = runCatching {
                    reconcilePeerSyncResponse(
                        dao = env.database.dao(),
                        response =
                            PeerSyncResponseDto(
                                serverPeerId = "server",
                                syncTimestamp = TX_TEST_NOW_ISO,
                            ),
                        writeLock = env.database.writeLock,
                        catalogStore = mismatchedCatalog,
                    )
                }
                assertEquals(
                    IllegalArgumentException::class.java,
                    syncError.exceptionOrNull()?.javaClass,
                )
            }
        } finally {
            env.close()
        }
    }

    @Test
    fun `DbWriteLock grants interactive writers ahead of queued background writers`() = runTest {
        val lock = database.writeLock
        val holderEntered = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()
        val acquisitionOrder = Collections.synchronizedList(mutableListOf<String>())

        withContext(Dispatchers.Default) {
            val holder = launch {
                lock.withBackgroundLock {
                    acquisitionOrder.add("holder")
                    holderEntered.complete(Unit)
                    releaseHolder.await()
                }
            }
            holderEntered.await()

            val bgQueued1 = launch { lock.withBackgroundLock { acquisitionOrder.add("bg-1") } }
            val bgQueued2 = launch { lock.withBackgroundLock { acquisitionOrder.add("bg-2") } }
            while (lock.pendingBackgroundWaiterCount() < 2) {
                yield()
            }
            val interactive = launch { lock.withLock { acquisitionOrder.add("interactive") } }
            while (lock.pendingInteractiveWaiterCount() < 1) {
                yield()
            }

            releaseHolder.complete(Unit)
            holder.join()
            interactive.join()
            bgQueued1.join()
            bgQueued2.join()
        }

        assertEquals("holder", acquisitionOrder[0])
        assertEquals("interactive", acquisitionOrder[1])
        assertEquals(setOf("bg-1", "bg-2"), acquisitionOrder.drop(2).toSet())
        assertFalse(lock.isLocked)
    }

    @Test
    fun `DbWriteLock handles waiter cancellation without deadlock or lock leak`() = runTest {
        val lock = database.writeLock
        val holderEntered = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()
        var secondAcquired = false

        withContext(Dispatchers.Default) {
            val holder = launch {
                lock.withBackgroundLock {
                    holderEntered.complete(Unit)
                    releaseHolder.await()
                }
            }
            holderEntered.await()

            val cancelledWaiter = launch { lock.withLock { error("Should not run") } }
            while (lock.pendingInteractiveWaiterCount() < 1) {
                yield()
            }
            val nextWaiter = launch { lock.withBackgroundLock { secondAcquired = true } }
            while (lock.pendingBackgroundWaiterCount() < 1) {
                yield()
            }

            cancelledWaiter.cancelAndJoin()
            releaseHolder.complete(Unit)
            holder.join()
            nextWaiter.join()
        }

        assertTrue(secondAcquired)
        assertFalse(lock.isLocked)
    }

    @Test
    fun `getItemsForFeed CTE matches feedId and case-insensitive feedUrl accurately`() = runTest {
        val dao = database.dao()
        dao.upsertFeeds(
            listOf(
                FeedRow(
                    id = "feed-primary",
                    title = "Primary Feed",
                    url = "https://Example.COM/rss.xml",
                    siteUrl = "https://example.com",
                    feedType = "rss",
                ),
                FeedRow(
                    id = "feed-other",
                    title = "Other Feed",
                    url = "https://other.example.com/rss.xml",
                    siteUrl = "https://other.example.com",
                    feedType = "rss",
                ),
            )
        )
        dao.upsertItem(testInboxRow("item-in-primary", "feed-primary", "Primary Item"))
        dao.upsertItem(testInboxRow("item-in-other", "feed-other", "Other Item"))

        val byId = dao.getItemsForFeed("feed-primary", "https://unused.example.com/rss.xml")
        assertEquals(listOf("item-in-primary"), byId.map { it.id })

        val byUrl = dao.getItemsForFeed("missing-feed-id", "https://example.com/RSS.XML")
        assertEquals(listOf("item-in-primary"), byUrl.map { it.id })

        val other = dao.getItemsForFeed("feed-other", "https://other.example.com/rss.xml")
        assertEquals(listOf("item-in-other"), other.map { it.id })
    }

    @Test
    fun `DbWriteLock bounds consecutive interactive grants so background writers are not starved`() =
        runTest {
            val lock = database.writeLock
            val holderEntered = CompletableDeferred<Unit>()
            val releaseHolder = CompletableDeferred<Unit>()
            val order = Collections.synchronizedList(mutableListOf<String>())

            withContext(Dispatchers.Default) {
                val holder = launch {
                    lock.withBackgroundLock {
                        order.add("holder")
                        holderEntered.complete(Unit)
                        releaseHolder.await()
                    }
                }
                holderEntered.await()

                val bg = launch { lock.withBackgroundLock { order.add("bg-waiting") } }
                while (lock.pendingBackgroundWaiterCount() < 1) {
                    yield()
                }
                val interactives =
                    (1..8).map { i -> launch { lock.withLock { order.add("int-$i") } } }
                while (lock.pendingInteractiveWaiterCount() < 8) {
                    yield()
                }

                releaseHolder.complete(Unit)
                holder.join()
                bg.join()
                interactives.forEach { it.join() }
            }

            val bgIndex = order.indexOf("bg-waiting")
            assertTrue(bgIndex in 1..7, "Expected bg-waiting within anti-starvation cap: $order")
            assertFalse(lock.isLocked)
        }

    @Test
    fun `DbWriteLock tryWithLock and multi-page throttle forceFlush merge pending emissions`() =
        runTest {
            val lock = database.writeLock
            val holderEntered = CompletableDeferred<Unit>()
            val releaseHolder = CompletableDeferred<Unit>()
            withContext(Dispatchers.Default) {
                val holder = launch {
                    lock.withBackgroundLock {
                        holderEntered.complete(Unit)
                        releaseHolder.await()
                    }
                }
                holderEntered.await()
                assertNull(lock.tryWithLock { "should-not-run" })
                releaseHolder.complete(Unit)
                holder.join()
            }
            assertEquals("acquired", lock.tryWithLock { "acquired" })

            val initial = testRepoStamp(entriesStamp = 1L)
            val heldSyncPage = testRepoStamp(entriesStamp = 10L, feedsStamp = 5L)
            val localFlush = testRepoStamp(entriesStamp = 2L, statesStamp = 9L)
            val emitted =
                flowOf(
                        StampThrottleEvent(initial, multiPagePullActive = false),
                        StampThrottleEvent(heldSyncPage, multiPagePullActive = true),
                        StampThrottleEvent(
                            localFlush,
                            multiPagePullActive = true,
                            forceFlush = true,
                        ),
                    )
                    .throttleDuringMultiPagePullEvents(::mergeRepositoryStampsMax)
                    .toList()

            assertEquals(2, emitted.size)
            assertEquals(10L, emitted[1].entriesStamp)
            assertEquals(5L, emitted[1].feedsStamp)
            assertEquals(9L, emitted[1].statesStamp)
        }
}

private fun testRepoStamp(
    entriesStamp: Long = 0L,
    statesStamp: Long = 0L,
    feedsStamp: Long = 0L,
): RepositoryStampRow =
    RepositoryStampRow(
        entriesStamp = entriesStamp,
        identsStamp = 0L,
        specsStamp = 0L,
        membersStamp = 0L,
        generatorsStamp = 0L,
        logsStamp = 0L,
        comparisonsStamp = 0L,
        statesStamp = statesStamp,
        contentsStamp = 0L,
        feedsStamp = feedsStamp,
    )

private fun testInboxRow(id: String, feedId: String, title: String): InboxItemRow =
    InboxItemRow(
        id = id,
        feedId = feedId,
        feedTitle = feedId,
        title = title,
        url = "https://example.com/$id",
        author = "Author",
        summary = "Summary",
        contentText = null,
        contentHtml = "<p>Body</p>",
        contentType = "article",
        status = "unread",
        isFavorite = false,
        isCachedOffline = false,
        publishedAt = TX_TEST_NOW_ISO,
        createdAt = TX_TEST_NOW_ISO,
        readProgress = 0.0,
        thumbnailMediaId = null,
        duration = null,
    )

private fun testEntry(id: String, title: String, hlc: String): EntryEntity =
    EntryEntity(
        id = id,
        kind = EntryKind.ARTICLE.wireValue,
        title = title,
        createdAt = TX_TEST_NOW_ISO,
        updatedAt = TX_TEST_NOW_ISO,
        hlc = hlc,
    )
