package com.grayvines.roche.data

import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.EntryKind
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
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
    fun `repository coordinator and peer sync reject mismatched CatalogStore writeLock`() =
        runTest {
            val env = TestRocheEnv(tempDir, "lock_mismatch.preferences_pb")
            try {
                val mismatchedCatalog =
                    CatalogStore(dao = env.database.dao(), writeLock = DbWriteLock())
                val api = tailnetServerApi { HttpResponse(200, "{}") }

                assertThrows(IllegalArgumentException::class.java) {
                    RocheRepository(
                        database = env.database,
                        serverApi = api,
                        settings = env.settings,
                        catalogStore = mismatchedCatalog,
                    )
                }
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
            } finally {
                env.close()
            }
        }
}

private fun testEntry(id: String, title: String, hlc: String): EntryEntity =
    EntryEntity(
        id = id,
        kind = EntryKind.ARTICLE.wireValue,
        title = title,
        createdAt = TX_TEST_NOW_ISO,
        updatedAt = TX_TEST_NOW_ISO,
        hlc = hlc,
    )
