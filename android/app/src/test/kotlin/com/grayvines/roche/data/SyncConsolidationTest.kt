package com.grayvines.roche.data

import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.MAX_CLOCK_DRIFT_MS
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_TAG
import com.grayvines.roche.core.TOMBSTONE_TYPE_BOARD
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.resolveOrSynthesizeHlc
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.deleteMemberWithTombstoneInTx
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncBoardItemStateDto
import com.grayvines.roche.data.remote.SyncCollectionGeneratorDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.SyncTransactionContext
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.foldMergedDuplicateInDao
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.EntryKind
import java.io.File
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uniffi.roche_core_ffi.FfiPollTelemetrySnapshot
import uniffi.roche_core_ffi.crdtResolveMergedPollTelemetry

private const val SYNC_CONSOL_NOW_ISO = "2026-11-26T12:00:00Z"
private const val SYNC_CONSOL_PEER = "peer-android"

class SyncConsolidationTest {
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
    fun `resolveOrSynthesizeHlc avoids epoch zero on invalid fallbackIso and clamps future drift`() {
        val nowMs = Instant.parse(SYNC_CONSOL_NOW_ISO).toEpochMilli()

        val fromBlankFallback =
            resolveOrSynthesizeHlc(
                rawHlc = "",
                fallbackIso = "   ",
                nowIso = SYNC_CONSOL_NOW_ISO,
                peerId = "server",
                nowMs = nowMs,
            )
        assertEquals(nowMs, checkNotNull(HlcTimestamp.parse(fromBlankFallback)).wallMs)

        val fromGarbageBoth =
            resolveOrSynthesizeHlc(
                rawHlc = null,
                fallbackIso = "not-a-timestamp",
                nowIso = "also-invalid",
                peerId = "server",
                nowMs = nowMs,
            )
        assertEquals(nowMs, checkNotNull(HlcTimestamp.parse(fromGarbageBoth)).wallMs)

        val farFuture =
            HlcTimestamp.create(nowMs + MAX_CLOCK_DRIFT_MS + 90_000L, 42, "srv").encode()
        val clamped =
            checkNotNull(
                HlcTimestamp.parse(
                    resolveOrSynthesizeHlc(farFuture, null, SYNC_CONSOL_NOW_ISO, "srv", nowMs)
                )
            )
        assertEquals(nowMs + MAX_CLOCK_DRIFT_MS, clamped.wallMs)
        assertEquals(0, clamped.counter)
    }

    @Test
    fun `PersistedHlcClock witnessInTx advances flag monotonically and rolls back on failure`() =
        runTest {
            val nowMs = Instant.parse(SYNC_CONSOL_NOW_ISO).toEpochMilli()
            val remoteHlc = HlcTimestamp.create(nowMs + 5_000L, 3, "server").encode()

            val witnessed = database.inWriteTx {
                PersistedHlcClock.witnessInTx(
                    dao = database.syncDao(),
                    nodeId = SYNC_CONSOL_PEER,
                    remoteHlcValues = listOf(null, "invalid", remoteHlc),
                    nowMs = nowMs,
                )
            }
            assertEquals(witnessed, database.syncDao().getLocalSyncFlag(FLAG_LOCAL_HLC))
            assertTrue(witnessed > remoteHlc)

            val err = runCatching {
                database.inWriteTx {
                    PersistedHlcClock.tickInTx(
                        dao = database.syncDao(),
                        nodeId = SYNC_CONSOL_PEER,
                        nowMs = nowMs + 120_000L,
                    )
                    error("rollback")
                }
            }
                .exceptionOrNull()
            assertNotNull(err)
            assertEquals(witnessed, database.syncDao().getLocalSyncFlag(FLAG_LOCAL_HLC))
        }

    @Test
    fun `SyncTransactionContext multi-key tombstone suppression preserves stale keys when another suppresses`() =
        runTest {
            val dao = database.dao()
            val nowMs = Instant.parse(SYNC_CONSOL_NOW_ISO).toEpochMilli()
            val staleHlc = HlcTimestamp.create(nowMs - 10_000L, 0, "srv").encode()
            val incomingHlc = HlcTimestamp.create(nowMs, 0, "srv").encode()
            val blockingHlc = HlcTimestamp.create(nowMs + 10_000L, 0, "srv").encode()

            database.inWriteTx {
                dao.upsertTombstone(
                    TombstoneEntity(
                        TOMBSTONE_TYPE_BOARD,
                        "key-stale",
                        SYNC_CONSOL_NOW_ISO,
                        staleHlc,
                    )
                )
                dao.upsertTombstone(
                    TombstoneEntity(
                        TOMBSTONE_TYPE_BOARD,
                        "key-blocking",
                        SYNC_CONSOL_NOW_ISO,
                        blockingHlc,
                    )
                )
                val txCtx =
                    SyncTransactionContext(
                        dao,
                        "server",
                        SYNC_CONSOL_PEER,
                        SYNC_CONSOL_NOW_ISO,
                        nowMs,
                    )
                val blocked =
                    txCtx.isSuppressedByAnyTombstone(
                        TOMBSTONE_TYPE_BOARD,
                        listOf("key-stale", "key-blocking"),
                        incomingHlc,
                    )
                assertTrue(blocked)
                assertNotNull(dao.getTombstone(TOMBSTONE_TYPE_BOARD, "key-stale"))

                val newerIncoming = HlcTimestamp.create(nowMs + 20_000L, 0, "srv").encode()
                val allowed =
                    txCtx.isSuppressedByAnyTombstone(
                        TOMBSTONE_TYPE_BOARD,
                        listOf("key-stale", "key-blocking"),
                        newerIncoming,
                    )
                assertFalse(allowed)
                assertNull(dao.getTombstone(TOMBSTONE_TYPE_BOARD, "key-stale"))
                assertNull(dao.getTombstone(TOMBSTONE_TYPE_BOARD, "key-blocking"))
            }
        }

    @Test
    fun `SyncTransactionContext keeps specs and feed URL index coherent across sync phases`() =
        runTest {
            val dao = database.dao()
            val nowMs = Instant.parse(SYNC_CONSOL_NOW_ISO).toEpochMilli()
            val oldHlc = HlcTimestamp.create(nowMs - 5_000L, 0, "srv").encode()
            val newHlc = HlcTimestamp.create(nowMs + 5_000L, 0, "srv").encode()
            seedCrossPhaseFixtures(oldHlc)

            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = database.writeLock,
                localPeerId = SYNC_CONSOL_PEER,
                response = buildCrossPhaseSyncResponse(newHlc),
            )

            assertNotNull(dao.getCollectionSpecById("col-keep"))
            assertNotNull(dao.getCollectionGenerator("col-keep"))
            assertNull(dao.getCollectionSpecById("col-dup"))
            assertNull(dao.getFeedSourceById("feed-dup-a"))
            assertNotNull(dao.getFeedSourceById("feed-dup-b"))
            assertNull(dao.getFeedSourceById("feed-hijack"))
        }

    @Test
    fun `SyncTransactionContext refreshSpecIfLoaded evicts folded manual spec from cache`() =
        runTest {
            val dao = database.dao()
            val nowMs = Instant.parse(SYNC_CONSOL_NOW_ISO).toEpochMilli()
            val hlc = HlcTimestamp.create(nowMs, 0, "srv").encode()
            seedCrossPhaseFixtures(hlc)

            database.inWriteTx {
                val txCtx =
                    SyncTransactionContext(dao, "srv", SYNC_CONSOL_PEER, SYNC_CONSOL_NOW_ISO, nowMs)
                assertTrue("col-dup" in txCtx.specsById())
                foldMergedDuplicateInDao(dao, "col-dup", "col-keep", SYNC_CONSOL_NOW_ISO)
                txCtx.refreshSpecIfLoaded("col-dup")
                assertFalse("col-dup" in txCtx.specsById())
                assertTrue("col-keep" in txCtx.specsById())
            }
        }

    @Test
    fun `crdtResolveMergedPollTelemetry normalizes timestamps handles unarchive and respects newer polls`() {
        val nowMs = System.currentTimeMillis()
        val existing =
            FfiPollTelemetrySnapshot(
                lastPolledAt = " 2026-11-26T10:00:00Z ",
                lastPolledBy = " peer-a ",
                lastError = "timeout",
                lastErrorBy = "peer-a",
                consecutiveFailures = 3,
            )
        val incomingUnarchive =
            FfiPollTelemetrySnapshot(
                lastPolledAt = "   ",
                lastPolledBy = "",
                lastError = "  ",
                lastErrorBy = "peer-b",
                consecutiveFailures = 2,
            )
        val unarchived =
            crdtResolveMergedPollTelemetry(
                existing = existing,
                incoming = incomingUnarchive,
                nowMs = nowMs,
                configWins = true,
                urlChanged = false,
                unarchived = true,
            )
        assertEquals("2026-11-26T10:00:00Z", unarchived.lastPolledAt)
        assertEquals("peer-a", unarchived.lastPolledBy)
        assertNull(unarchived.lastError)
        assertEquals(0, unarchived.consecutiveFailures)

        val newerIncoming =
            FfiPollTelemetrySnapshot(
                lastPolledAt = "2026-11-26T11:00:00Z",
                lastPolledBy = "peer-b",
                lastError = "  ",
                lastErrorBy = "peer-b",
                consecutiveFailures = 1,
            )
        val merged =
            crdtResolveMergedPollTelemetry(
                existing = existing,
                incoming = newerIncoming,
                nowMs = nowMs,
                configWins = false,
                urlChanged = false,
                unarchived = false,
            )
        assertEquals("2026-11-26T11:00:00Z", merged.lastPolledAt)
        assertEquals("peer-b", merged.lastPolledBy)
        assertNull(merged.lastError)
        assertEquals(0, merged.consecutiveFailures)
    }

    @Test
    fun `equal HLC board item state clears dirty on match and stays dirty on divergent join`() =
        runTest {
            val dao = database.dao()
            val nowMs = Instant.parse(SYNC_CONSOL_NOW_ISO).toEpochMilli()
            val sharedHlc = HlcTimestamp.create(nowMs, 0, SYNC_CONSOL_PEER).encode()
            seedBoardAndStarredMember(sharedHlc)
            database.inWriteTx {
                dao.upsertBoardItemState(
                    BoardItemStateEntity(
                        boardId = "board-1",
                        externalId = "item-1",
                        seenAt = "2026-11-26T12:00:00Z",
                        dismissedAt = null,
                        lastSeenInSnapshotAt = SYNC_CONSOL_NOW_ISO,
                        updatedAt = SYNC_CONSOL_NOW_ISO,
                        hlc = sharedHlc,
                        isLocalDirty = true,
                    )
                )
            }

            syncBoardItemState(
                seenAt = "2026-11-26T12:00:00.000Z",
                dismissedAt = null,
                hlc = sharedHlc,
            )
            assertFalse(checkNotNull(dao.getBoardItemState("board-1", "item-1")).isLocalDirty)

            syncBoardItemState(
                seenAt = "2026-11-26T11:00:00Z",
                dismissedAt = "2026-11-26T12:05:00Z",
                hlc = sharedHlc,
            )
            val joined = checkNotNull(dao.getBoardItemState("board-1", "item-1"))
            assertEquals("2026-11-26T12:00:00Z", joined.seenAt)
            assertEquals("2026-11-26T12:05:00Z", joined.dismissedAt)
            assertTrue(joined.isLocalDirty)
        }

    private suspend fun syncBoardItemState(seenAt: String?, dismissedAt: String?, hlc: String) {
        reconcilePeerSyncResponse(
            dao = database.dao(),
            writeLock = database.writeLock,
            response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncTimestamp = SYNC_CONSOL_NOW_ISO,
                    boardItemStates =
                        listOf(
                            SyncBoardItemStateDto(
                                boardId = "board-1",
                                externalId = "item-1",
                                seenAt = seenAt,
                                dismissedAt = dismissedAt,
                                lastSeenInSnapshotAt = SYNC_CONSOL_NOW_ISO,
                                updatedAt = SYNC_CONSOL_NOW_ISO,
                                hlc = hlc,
                            )
                        ),
                ),
        )
    }

    private fun buildCrossPhaseSyncResponse(newHlc: String): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "srv",
            syncTimestamp = SYNC_CONSOL_NOW_ISO,
            tombstones =
                listOf(
                    SyncTombstoneDto(
                        TOMBSTONE_ENTITY_TAG,
                        "unused-tag",
                        SYNC_CONSOL_NOW_ISO,
                        newHlc,
                    ),
                    SyncTombstoneDto(
                        TOMBSTONE_ENTITY_ENTRY,
                        "col-keep",
                        SYNC_CONSOL_NOW_ISO,
                        newHlc,
                    ),
                    SyncTombstoneDto(
                        TOMBSTONE_ENTITY_FEED,
                        "feed-dup-a",
                        SYNC_CONSOL_NOW_ISO,
                        newHlc,
                    ),
                ),
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = "col-dup",
                        kind = EntryKind.COLLECTION.wireValue,
                        title = "Dup List",
                        mergedIntoId = "col-keep",
                        hlc = newHlc,
                    ),
                    SyncEntryRecordDto(
                        id = "feed-hijack",
                        kind = EntryKind.PUBLICATION.wireValue,
                        title = "Hijack Feed",
                        hlc = newHlc,
                        feedSource =
                            SyncFeedSourceDto(
                                feedUrl = "https://shared.example.com/rss",
                                hlc = newHlc,
                            ),
                    ),
                ),
            collectionGenerators =
                listOf(
                    SyncCollectionGeneratorDto(
                        collectionId = "col-keep",
                        enabled = true,
                        updatedAt = SYNC_CONSOL_NOW_ISO,
                        hlc = newHlc,
                    )
                ),
        )

    @Test
    fun `PeerSyncOut isResetRetry omits clean board snapshots and deleteMemberWithTombstoneInTx records tombstone`() =
        runTest {
            val dao = database.dao()
            val nowMs = Instant.parse(SYNC_CONSOL_NOW_ISO).toEpochMilli()
            val hlc = HlcTimestamp.create(nowMs, 0, SYNC_CONSOL_PEER).encode()
            seedBoardAndStarredMember(hlc)

            val resetBatch =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = SYNC_CONSOL_PEER,
                            deviceName = "Pixel",
                            sinceSeq = 0L,
                            isResetRetry = true,
                        ),
                )
            assertNull(resetBatch.request.boards.single { it.id == "board-1" }.snapshotItems)

            val initialBatch =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = SYNC_CONSOL_PEER,
                            deviceName = "Pixel",
                            sinceSeq = 0L,
                            isResetRetry = false,
                        ),
                )
            assertEquals(
                1,
                initialBatch.request.boards.single { it.id == "board-1" }.snapshotItems?.size,
            )

            database.inWriteTx {
                dao.deleteMemberWithTombstoneInTx(
                    collectionId = STARRED_COLLECTION_ID,
                    entryId = "entry-1",
                    nowIso = SYNC_CONSOL_NOW_ISO,
                    hlc = hlc,
                )
            }
            assertNull(dao.getCollectionEntry(STARRED_COLLECTION_ID, "entry-1"))
            val tomb =
                dao.getTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(STARRED_COLLECTION_ID, "entry-1"),
                )
            assertNotNull(tomb)
            assertTrue(tomb!!.isLocalDirty)
        }

    @Test
    fun `pollDueFeedsOnDeviceNow and exportOpml enforce server transport policy when VPN is inactive`() =
        runTest {
            val env = TestRocheEnv(tempDir, "sync_consol_policy.preferences_pb")
            try {
                env.settings.update {
                    it.copy(
                        serverUrl = "http://100.64.0.10:3000",
                        bearerToken = "secret-token",
                        peerId = SYNC_CONSOL_PEER,
                    )
                }
                env.database.inWriteTx {
                    env.database
                        .dao()
                        .upsertFeed(
                            FeedRow(
                                id = "feed-due-1",
                                url = "https://example.com/rss.xml",
                                title = "Example Feed",
                                feedType = "rss",
                                pollInterval = 60,
                                isActive = true,
                            ),
                            markDirty = false,
                        )
                }
                val requestedUrls = mutableListOf<String>()
                val transport = HttpTransport { request ->
                    requestedUrls.add(request.url)
                    HttpResponse(
                        statusCode = 200,
                        body = if (request.url.endsWith(".xml")) SIMPLE_RSS_XML else "{}",
                    )
                }
                val noVpnProvider =
                    object : NetworkTierProvider {
                        override fun currentNetworkTier(): NetworkTier = NetworkTier.WIFI

                        override fun isVpnTransportActive(): Boolean = false
                    }
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = transport,
                        networkTierProvider = noVpnProvider,
                    )

                assertEquals(1, repo.sync.pollDueFeedsOnDeviceNow().getOrThrow())
                val opml = repo.feeds.exportOpml().getOrThrow()
                assertTrue(opml.contains("https://example.com/rss.xml"))
                assertTrue(requestedUrls.any { it == "https://example.com/rss.xml" })
                assertTrue(requestedUrls.none { it.startsWith("http://100.64.0.10") })
            } finally {
                env.close()
            }
        }

    private suspend fun seedCrossPhaseFixtures(hlc: String) {
        val dao = database.dao()
        database.inWriteTx {
            dao.upsertEntries(
                listOf(
                    simpleEntry("col-keep", EntryKind.COLLECTION, "Keep List", hlc),
                    simpleEntry("col-dup", EntryKind.COLLECTION, "Dup List", hlc),
                    simpleEntry("feed-dup-a", EntryKind.PUBLICATION, "Feed A", hlc),
                    simpleEntry("feed-dup-b", EntryKind.PUBLICATION, "Feed B", hlc),
                )
            )
            dao.upsertCollectionSpec(
                CollectionSpecEntity("col-keep", "keep-list", CollectionRole.LIST.wireValue)
            )
            dao.upsertCollectionSpec(
                CollectionSpecEntity("col-dup", "dup-list", CollectionRole.LIST.wireValue)
            )
            dao.insertConsumptionLogIgnore(
                ConsumptionLogEntity(
                    "log-col-keep",
                    "col-keep",
                    SYNC_CONSOL_NOW_ISO,
                    "consumed",
                    createdAt = SYNC_CONSOL_NOW_ISO,
                    hlc = hlc,
                )
            )
            dao.upsertFeedSource(
                FeedSourceEntity("feed-dup-a", "https://shared.example.com/rss/", hlc = hlc)
            )
            dao.upsertFeedSource(
                FeedSourceEntity("feed-dup-b", "https://shared.example.com/rss", hlc = hlc)
            )
        }
    }

    private suspend fun seedBoardAndStarredMember(hlc: String) {
        database.inWriteTx {
            seedBoardFixture(hlc)
            seedStarredFixture(hlc)
        }
    }

    private suspend fun seedBoardFixture(hlc: String) {
        val dao = database.dao()
        dao.upsertBoard(
            BoardEntity(
                id = "board-1",
                adapterType = "hacker_news",
                sourceKey = "top",
                sourceUrl = "https://news.ycombinator.com/",
                title = "HN",
                snapshotFetchedAt = SYNC_CONSOL_NOW_ISO,
                snapshotHlc = hlc,
                createdAt = SYNC_CONSOL_NOW_ISO,
                updatedAt = SYNC_CONSOL_NOW_ISO,
                hlc = hlc,
                isLocalDirty = true,
                isSnapshotDirty = false,
            )
        )
        dao.insertBoardItems(
            listOf(
                BoardItemEntity(
                    boardId = "board-1",
                    externalId = "item-1",
                    rank = 1,
                    title = "Story",
                    url = "https://example.com/story",
                    fetchedAt = SYNC_CONSOL_NOW_ISO,
                )
            )
        )
    }

    private suspend fun seedStarredFixture(hlc: String) {
        val dao = database.dao()
        dao.upsertEntries(
            listOf(
                simpleEntry(STARRED_COLLECTION_ID, EntryKind.COLLECTION, "Starred", hlc),
                simpleEntry("entry-1", EntryKind.BOOK, "Book 1", hlc),
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                STARRED_COLLECTION_ID,
                "entry-1",
                addedAt = SYNC_CONSOL_NOW_ISO,
                hlc = hlc,
            )
        )
    }
}

private fun simpleEntry(id: String, kind: EntryKind, title: String, hlc: String): EntryEntity =
    EntryEntity(
        id = id,
        kind = kind.wireValue,
        title = title,
        createdAt = SYNC_CONSOL_NOW_ISO,
        updatedAt = SYNC_CONSOL_NOW_ISO,
        hlc = hlc,
    )

private const val SIMPLE_RSS_XML =
    """<?xml version="1.0" encoding="UTF-8"?>""" +
        """<rss version="2.0"><channel><title>Example Feed</title>""" +
        """<item><title>Post 1</title><link>https://example.com/post-1</link></item>""" +
        """</channel></rss>"""
