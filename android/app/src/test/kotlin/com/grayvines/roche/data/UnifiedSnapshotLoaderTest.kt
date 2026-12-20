package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.remote.PeerNodeDto
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val SNAP_TEST_NOW_ISO = "2026-11-26T12:00:00Z"
private const val SNAP_TEST_PEER = "snap-test-peer"
private const val CONCURRENT_WRITE_CYCLES = 20
private const val CONCURRENT_READ_CYCLES = 25

class UnifiedSnapshotLoaderTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv
    private val catalog: CatalogStore
        get() = env.repository.catalog

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "unified_snapshot_loader.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `loadSnapshot short-circuits matching stamp distinguishes in-tx hits and avoids torn stale cache`() =
        runTest {
            env.seedDefaultData()
            catalog.ensureSystemSeeded()
            val loader = env.repository.snapshotStream.unifiedSnapshotLoader
            val stamp = env.database.dao().getRepositoryStamp()
            val peerA = PeerNodeDto(peerId = "peer-a", deviceName = "A")
            val peerB = PeerNodeDto(peerId = "peer-b", deviceName = "B")

            val first = loader.loadSnapshot(activePeers = listOf(peerA), observedStamp = stamp)
            val txAfterFirst = loader.unifiedTxCount
            val rebuildsAfterFirst = loader.inboxProjectionRebuilds
            val hitsAfterFirst = catalog.catalogSnapshotCacheHits

            // Matching observedStamp hits tryShortCircuitLocked with zero SQLite transactions.
            val shortCircuited =
                loader.loadSnapshot(activePeers = listOf(peerB), observedStamp = stamp)
            assertEquals(listOf(peerA), first.activePeers)
            assertEquals(listOf(peerB), shortCircuited.activePeers)
            assertEquals(txAfterFirst, loader.unifiedTxCount)
            assertEquals(rebuildsAfterFirst, loader.inboxProjectionRebuilds)
            assertEquals(hitsAfterFirst + 1, catalog.catalogSnapshotCacheHits)

            // Null observedStamp enters one tx, increments unifiedTxCount, but avoids rebuilds.
            loader.loadSnapshot(activePeers = listOf(peerB), observedStamp = null)
            assertEquals(txAfterFirst + 1, loader.unifiedTxCount)
            assertEquals(rebuildsAfterFirst, loader.inboxProjectionRebuilds)
            assertEquals(hitsAfterFirst + 2, catalog.catalogSnapshotCacheHits)

            // Standalone catalog.getSnapshot() after a new write advances catalog's cached stamp,
            // so passing the old observedStamp must NOT short-circuit to a torn snapshot.
            val addedId =
                catalog.logEntry(
                    UpsertCatalogEntryInput(kind = EntryKind.BOOK, title = "Fresh Book"),
                    ConsumptionStatus.CONSUMED,
                )
            catalog.getSnapshot()
            val refreshed = loader.loadSnapshot(activePeers = listOf(peerB), observedStamp = stamp)
            assertEquals(txAfterFirst + 2, loader.unifiedTxCount)
            assertEquals(first.catalog.consumedCount + 1, refreshed.catalog.consumedCount)
            assertTrue(catalog.loadDiaryPage().entries.any { it.entryId == addedId })
        }

    @Test
    fun `mid-transaction failure releases locks preserves caches and counters and recovers cleanly`() =
        runTest {
            env.seedDefaultData()
            val failingDao = FailOnceOnBoardsDao(env.database.dao())
            val isolatedCatalog = CatalogStore(database = env.database, dao = failingDao)
            val loader =
                UnifiedSnapshotLoader(
                    dao = failingDao,
                    catalog = isolatedCatalog,
                    entryCache = InboxEntryCache(),
                )

            val failure = runCatching { loader.loadSnapshot(activePeers = emptyList()) }
            assertEquals("injected board read failure", failure.exceptionOrNull()?.message)
            assertEquals(0, loader.unifiedTxCount)
            assertEquals(0, loader.inboxProjectionRebuilds)
            assertEquals(0, isolatedCatalog.catalogSnapshotBuilds)
            assertEquals(0, isolatedCatalog.catalogTableReloads)
            assertEquals(0, isolatedCatalog.catalogSnapshotCacheHits)

            // Subsequent load succeeds cleanly once transient failure clears.
            val recovered = loader.loadSnapshot(activePeers = emptyList())
            assertTrue(recovered.entries.isNotEmpty())
            assertEquals(1, loader.unifiedTxCount)
            assertEquals(1, loader.inboxProjectionRebuilds)
            assertEquals(1, isolatedCatalog.catalogSnapshotBuilds)
            assertEquals(1, isolatedCatalog.catalogTableReloads)
        }

    @Test
    fun `single-tx snapshot never tears inbox and catalog state under concurrent atomic writes`() =
        runTest {
            catalog.ensureSystemSeeded()
            val dao = env.database.dao()
            val loader = env.repository.snapshotStream.unifiedSnapshotLoader
            val articlesCollectionId =
                checkNotNull(dao.getCollectionSpecBySlug(EntryKind.ARTICLE.systemListSlug))
                    .collectionId

            withContext(Dispatchers.Default) {
                val writer = async {
                    for (i in 1..CONCURRENT_WRITE_CYCLES) {
                        env.database.inWriteTx {
                            seedConsumedInboxArticleInTx(dao, index = i)
                        }
                    }
                }
                val unifiedReader = async {
                    repeat(CONCURRENT_READ_CYCLES) {
                        val snap = loader.loadSnapshot(activePeers = emptyList())
                        val inboxCount = snap.entries.count { it.id.startsWith("atomic-art-") }
                        val articlesList =
                            snap.catalog.lists.firstOrNull {
                                it.collectionId == articlesCollectionId
                            }
                        val articlesCount = articlesList?.entryCount ?: 0
                        assertEquals(
                            inboxCount,
                            articlesCount,
                            "Inbox count ($inboxCount) diverged from catalog count ($articlesCount)",
                        )
                    }
                }
                val catalogReader = async {
                    repeat(CONCURRENT_READ_CYCLES) { catalog.getSnapshot() }
                }
                awaitAll(writer, unifiedReader, catalogReader)
            }

            val finalSnap = loader.loadSnapshot(activePeers = emptyList())
            val finalArticlesCount =
                finalSnap.catalog.lists.first { it.collectionId == articlesCollectionId }.entryCount
            assertEquals(CONCURRENT_WRITE_CYCLES, finalSnap.entries.size)
            assertEquals(CONCURRENT_WRITE_CYCLES, finalArticlesCount)
            assertTrue(catalog.catalogSnapshotCacheHits > 0)
        }
}

private class FailOnceOnBoardsDao(private val delegate: RocheDao) : RocheDao by delegate {
    private val shouldFail = AtomicBoolean(true)

    override suspend fun getAllBoards(): List<BoardEntity> {
        if (shouldFail.compareAndSet(true, false)) {
            error("injected board read failure")
        }
        return delegate.getAllBoards()
    }
}

private suspend fun seedConsumedInboxArticleInTx(dao: RocheDao, index: Int) {
    val id = "atomic-art-$index"
    val hlc = PersistedHlcClock.tickInTx(dao, SNAP_TEST_PEER)
    dao.upsertEntry(
        EntryEntity(
            id = id,
            kind = EntryKind.ARTICLE.wireValue,
            title = "Atomic Article $index",
            url = "https://example.com/atomic/$index",
            createdAt = SNAP_TEST_NOW_ISO,
            updatedAt = SNAP_TEST_NOW_ISO,
            hlc = hlc,
        )
    )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = id,
            contentType = "article",
            contentHtml = "<p>Body $index</p>",
        )
    )
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = id,
            inboxState = "archived",
            readAt = SNAP_TEST_NOW_ISO,
            progress = 1.0,
            updatedAt = SNAP_TEST_NOW_ISO,
            hlc = hlc,
        )
    )
    dao.insertConsumptionLogIgnore(
        ConsumptionLogEntity(
            id = "log-$id",
            entryId = id,
            ts = SNAP_TEST_NOW_ISO,
            status = ConsumptionStatus.CONSUMED.wireValue,
            createdAt = SNAP_TEST_NOW_ISO,
            hlc = hlc,
        )
    )
}
