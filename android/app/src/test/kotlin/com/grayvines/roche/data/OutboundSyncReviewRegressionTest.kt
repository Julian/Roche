package com.grayvines.roche.data

import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncBoardDto
import com.grayvines.roche.data.remote.SyncBoardItemStateDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionGeneratorDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.remote.rocheJson
import com.grayvines.roche.data.settings.Settings
import com.grayvines.roche.data.sync.FLAG_PENDING_RESET_MODE
import com.grayvines.roche.data.sync.OverflowDrainState
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.RESET_MODE_PULL_ONLY
import com.grayvines.roche.data.sync.SyncRoundCallResult
import com.grayvines.roche.data.sync.TrackedOutgoingSyncBatch
import com.grayvines.roche.data.sync.buildRetriedTrackedRequest
import com.grayvines.roche.data.sync.buildSinglePeerSyncResult
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.computeMembershipsDigest
import com.grayvines.roche.data.sync.isCaughtUpTerminalContinuationPage
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.data.sync.stripEntriesFor413Retry
import com.grayvines.roche.data.sync.truncateUtf8Bytes
import java.io.File
import kotlinx.coroutines.flow.first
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

private const val REG_TS = "2026-12-15T10:00:00Z"
private const val REG_TS_NEWER = "2026-12-15T11:00:00Z"
private const val REG_TS_OLDER = "2026-12-15T08:00:00Z"
private const val REG_HLC = "001797242400000-0000-android"
private const val REG_SNAP_HLC = "001797242400000-0001-android"
private const val REG_PEER_ID = "android-review-reg-peer"
private const val MIXED_413_LIMIT_BYTES = 20_000
private const val BULK_INITIAL_ENTRY_COUNT = 2_520

class OutboundSyncReviewRegressionTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "outbound_review_reg_test.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `private LAN feed member is excluded across all outbound tables while its catalog item syncs stripped`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedPrivateFeedMemberAndCatalogItemFixture(dao)

                val batch =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = REG_PEER_ID,
                                deviceName = "Pixel",
                                sinceSeq = 10L,
                            ),
                    )
                assertPrivateFeedExcludedAndItemStripped(batch)

                val remaps =
                    reconcilePeerSyncResponse(
                        dao = dao,
                        response = emptySyncResponse(syncSeq = 11L),
                        writeLock = managed.database.writeLock,
                        localPeerId = REG_PEER_ID,
                        sentBatch = batch,
                    )
                assertTrue(remaps.isEmpty())
                assertPrivateFeedFixtureDirtyCleared(dao)
            }
        }

    @Test
    fun `mixed 413 with one entry and oversized board snapshot halves snapshot without quarantining entry`() =
        runTest {
            val dao = env.database.dao()
            seedMixed413Fixture(dao, itemCount = 80)
            configureServer(cursor = "10")

            var nextSeq = 11L
            val acceptedEntryIds = LinkedHashSet<String>()
            val acceptedSnapshotSizes = ArrayList<Int>()
            val coordinator = buildCoordinator { req ->
                val rawBody = req.body.orEmpty()
                if (rawBody.toByteArray(Charsets.UTF_8).size > MIXED_413_LIMIT_BYTES) {
                    payloadTooLargeResponse()
                } else {
                    val parsed =
                        rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), rawBody)
                    parsed.entries.forEach { acceptedEntryIds.add(it.id) }
                    parsed.boards.forEach { board ->
                        board.snapshotItems?.size?.let(acceptedSnapshotSizes::add)
                    }
                    HttpResponse(statusCode = 200, body = okSyncJson(syncSeq = nextSeq++))
                }
            }

            assertNotNull(coordinator.syncAndCooperativePoll(env.settings.settings.first()))
            assertTrue("e1-small" in acceptedEntryIds, "small entry must not be quarantined")
            assertTrue(
                acceptedSnapshotSizes.any { it in 1 until 80 },
                "oversized board snapshot must halve and sync cleanly",
            )
            assertEquals(false, dao.getEntryById("e1-small")?.isLocalDirty)
            assertEquals(false, dao.getBoardById("b1-oversized")?.isLocalDirty)
            assertEquals(false, dao.getBoardById("b1-oversized")?.isSnapshotDirty)
        }

    @Test
    fun `oversized single board snapshot quarantines cleanly at one item and empty snapshot never blocks quarantine`() =
        runTest {
            val dao = env.database.dao()
            seedBoardWithPublicItems(dao, boardId = "b-poison", itemCount = 4, summaryLen = 40)
            configureServer(cursor = "10")

            var nextSeq = 11L
            var requestCount = 0
            val attemptedSnapshotSizes = ArrayList<Int>()
            val coordinator = buildCoordinator { req ->
                requestCount++
                val parsed =
                    rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), req.body.orEmpty())
                val nonEmptySizes =
                    parsed.boards.mapNotNull { it.snapshotItems?.size?.takeIf { s -> s > 0 } }
                if (nonEmptySizes.isNotEmpty()) {
                    attemptedSnapshotSizes.addAll(nonEmptySizes)
                    payloadTooLargeResponse()
                } else {
                    HttpResponse(statusCode = 200, body = okSyncJson(syncSeq = nextSeq++))
                }
            }

            assertNotNull(coordinator.syncAndCooperativePoll(env.settings.settings.first()))
            assertEquals(listOf(4, 2, 1), attemptedSnapshotSizes)
            assertEquals(6, requestCount)
            assertEquals(false, dao.getBoardById("b-poison")?.isLocalDirty)
            assertEquals(true, dao.getBoardById("b-poison")?.isSnapshotDirty)

            assertEmptyBoardSnapshotDoesNotBlockSingleEntryQuarantine()
        }

    @Test
    fun `initial full sync drains all 2520 clean entries across overflow rounds`() = runTest {
        val dao = env.database.dao()
        val seededIds =
            (1..BULK_INITIAL_ENTRY_COUNT).map { idx ->
                "bulk-entry-${idx.toString().padStart(4, '0')}"
            }
        env.database.inWriteTx {
            dao.upsertEntries(
                seededIds.map { id ->
                    EntryEntity(
                        id = id,
                        kind = "album",
                        title = "Album $id",
                        createdAt = REG_TS,
                        updatedAt = REG_TS,
                        hlc = REG_HLC,
                        isLocalDirty = false,
                    )
                }
            )
        }
        configureServer(cursor = "0")

        var nextSeq = 1L
        val roundEntrySizes = ArrayList<Int>()
        val pushedIds = LinkedHashSet<String>()
        val coordinator = buildCoordinator { req ->
            val parsed =
                rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), req.body.orEmpty())
            roundEntrySizes.add(parsed.entries.size)
            parsed.entries.forEach { pushedIds.add(it.id) }
            HttpResponse(statusCode = 200, body = okSyncJson(syncSeq = nextSeq++))
        }

        assertNotNull(coordinator.syncAndCooperativePoll(env.settings.settings.first()))
        assertEquals(listOf(2_000, 520), roundEntrySizes)
        assertEquals(seededIds.toSet(), pushedIds)
        assertTrue(dao.getDirtyEntriesPage(10).isEmpty())
    }

    @Test
    fun `truncateUtf8Bytes preserves UTF-8 codepoint and surrogate boundaries`() {
        val cases =
            listOf(
                Triple("", 10, ""),
                Triple("abc", 0, ""),
                Triple("abc", -4, ""),
                Triple("abcdef", 3, "abc"),
                Triple("abcdef", 6, "abcdef"),
                Triple("aé", 1, "a"),
                Triple("aé", 2, "a"),
                Triple("aé", 3, "aé"),
                Triple("a中b", 1, "a"),
                Triple("a中b", 2, "a"),
                Triple("a中b", 3, "a"),
                Triple("a中b", 4, "a中"),
                Triple("a中b", 5, "a中b"),
                Triple("a🚀b", 1, "a"),
                Triple("a🚀b", 2, "a"),
                Triple("a🚀b", 3, "a"),
                Triple("a🚀b", 4, "a"),
                Triple("a🚀b", 5, "a🚀"),
                Triple("a🚀b", 6, "a🚀b"),
                Triple("🚀", 3, ""),
                Triple("🚀", 4, "🚀"),
                Triple("🚀🚀", 7, "🚀"),
                Triple("🚀🚀", 12, "🚀🚀"),
            )
        for ((input, maxBytes, expected) in cases) {
            val actual = truncateUtf8Bytes(input, maxBytes)
            assertEquals(expected, actual, "truncateUtf8Bytes('$input', $maxBytes)")
            val encoded = actual.toByteArray(Charsets.UTF_8)
            assertTrue(encoded.size <= maxBytes.coerceAtLeast(0))
            assertEquals(actual, String(encoded, Charsets.UTF_8))
            assertNoDanglingSurrogates(actual)
        }
    }

    @Test
    fun `terminal empty continuation page marks cycle caught up and rejects non-terminal pages`() =
        runTest {
            val dao = env.database.dao()
            env.database.inWriteTx {
                dao.upsertLocalSyncFlag(
                    LocalSyncFlagEntity(FLAG_PENDING_RESET_MODE, RESET_MODE_PULL_ONLY)
                )
            }
            configureServer(cursor = "5")
            val emptyDigest = computeMembershipsDigest(emptyList())
            val seenSinceSeqs = ArrayList<Long>()
            val coordinator = buildCoordinator { req ->
                val parsed =
                    rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), req.body.orEmpty())
                seenSinceSeqs.add(parsed.sinceSeq)
                if (seenSinceSeqs.size == 1) {
                    HttpResponse(statusCode = 200, body = okSyncJson(syncSeq = 10L, hasMore = true))
                } else {
                    HttpResponse(
                        statusCode = 200,
                        body = okSyncJson(syncSeq = 10L, hasMore = false, digest = emptyDigest),
                    )
                }
            }

            assertNotNull(coordinator.syncAndCooperativePoll(env.settings.settings.first()))
            assertEquals(listOf(5L, 10L), seenSinceSeqs)
            assertEquals("10", env.settings.settings.first().lastPeerSyncCursor)
            assertNull(dao.getLocalSyncFlag(FLAG_PENDING_RESET_MODE))

            assertIsCaughtUpTerminalContinuationPageRules()
        }

    @Test
    fun `reconcilePeerSyncResponse clears all SkippedLocalOnlyDirtyRows while preserving unsent syncable overflow`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedSkippedLocalOnlyAndOverflowFixture(dao)

                val batch =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = REG_PEER_ID,
                                deviceName = "Pixel",
                                sinceSeq = 10L,
                                maxEntries = 1,
                            ),
                    )
                assertEquals(listOf("sync-sent-1"), batch.request.entries.map { it.id })
                assertTrue("sync-overflow-2" in batch.byteOverflowEntryIds)

                val remaps =
                    reconcilePeerSyncResponse(
                        dao = dao,
                        response = emptySyncResponse(syncSeq = 11L),
                        writeLock = managed.database.writeLock,
                        localPeerId = REG_PEER_ID,
                        sentBatch = batch,
                    )
                assertTrue(remaps.isEmpty())
                assertAllSkippedLocalOnlyDirtyRowsClearedAndOverflowPreserved(dao)
            }
        }

    private fun buildCoordinator(
        handler: suspend (HttpRequest) -> HttpResponse
    ): PeerSyncCoordinator =
        PeerSyncCoordinator(
            dao = env.database.dao(),
            writeLock = env.database.writeLock,
            serverApi = tailnetServerApi(handler),
            catalogStore = env.repository.catalog,
            onSyncCursorUpdated = { cursor ->
                env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
            },
        )

    private suspend fun configureServer(cursor: String) {
        env.settings.update {
            it.copy(
                serverUrl = "https://roche.tailnet.ts.net",
                bearerToken = "test-device-token",
                lastPeerSyncCursor = cursor,
            )
        }
    }
}

private suspend fun seedPrivateFeedMemberAndCatalogItemFixture(dao: RocheDao) {
    dao.upsertEntry(
        EntryEntity(
            id = "manual-list-1",
            kind = "collection",
            title = "Manual List",
            createdAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = false,
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = "manual-list-1", role = "list"))
    dao.upsertEntry(
        EntryEntity(
            id = "priv-feed-member",
            kind = "collection",
            title = "Private LAN Feed",
            url = "http://192.168.1.50/rss.xml",
            createdAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = "priv-feed-member", role = "feed"))
    dao.upsertFeedSource(
        FeedSourceEntity(
            collectionId = "priv-feed-member",
            feedUrl = "http://192.168.1.50/rss.xml",
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = "manual-list-1",
            entryId = "priv-feed-member",
            addedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.insertConsumptionLogIgnore(
        ConsumptionLogEntity(
            id = "log-priv-feed",
            entryId = "priv-feed-member",
            ts = REG_TS,
            status = "consumed",
            createdAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    seedPrivateFeedCatalogItem(dao)
}

private suspend fun seedPrivateFeedCatalogItem(dao: RocheDao) {
    dao.upsertEntry(
        EntryEntity(
            id = "priv-feed-item",
            kind = "article",
            title = "Private Feed Article",
            url = "http://192.168.1.50/post-1",
            createdAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = "priv-feed-item",
            contentType = "article",
            contentHtml = "<p>private lan body</p>",
        )
    )
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = "priv-feed-item",
            inboxState = "unread",
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertEntryIdentifier(
        EntryIdentifierEntity("url", "http://192.168.1.50/post-1", "priv-feed-item")
    )
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = "priv-feed-member",
            entryId = "priv-feed-item",
            addedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = "manual-list-1",
            entryId = "priv-feed-item",
            addedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
}

private fun assertPrivateFeedExcludedAndItemStripped(batch: TrackedOutgoingSyncBatch) {
    val req = batch.request
    assertTrue(req.entries.none { it.id == "priv-feed-member" })
    assertTrue(
        req.collectionEntries.none {
            it.entryId == "priv-feed-member" || it.collectionId == "priv-feed-member"
        }
    )
    assertTrue(req.consumptionLog.none { it.id == "log-priv-feed" })

    assertTrue("priv-feed-member" in batch.skippedLocalOnly.entryHlcById)
    assertTrue("priv-feed-member" in batch.skippedLocalOnly.feedSourceVersionById)
    assertTrue(
        Pair("manual-list-1", "priv-feed-member") in batch.skippedLocalOnly.membershipHlcByKey
    )
    assertTrue("log-priv-feed" in batch.skippedLocalOnly.logHlcById)

    val itemDto = req.entries.single { it.id == "priv-feed-item" }
    assertNull(itemDto.url)
    assertNull(itemDto.content)
    assertNull(itemDto.state)
    assertTrue(itemDto.identifiers.isEmpty())
    assertEquals(
        listOf("manual-list-1" to "priv-feed-item"),
        req.collectionEntries.map { it.collectionId to it.entryId },
    )
}

private suspend fun assertPrivateFeedFixtureDirtyCleared(dao: RocheDao) {
    assertEquals(false, dao.getEntryById("priv-feed-member")?.isLocalDirty)
    assertEquals(false, dao.getFeedSourceById("priv-feed-member")?.isLocalDirty)
    assertEquals(false, dao.getCollectionEntry("manual-list-1", "priv-feed-member")?.isLocalDirty)
    assertEquals(false, dao.getConsumptionLogById("log-priv-feed")?.isLocalDirty)
    assertEquals(false, dao.getEntryById("priv-feed-item")?.isLocalDirty)
    assertEquals(false, dao.getEntryStateById("priv-feed-item")?.isLocalDirty)
    assertEquals(false, dao.getCollectionEntry("manual-list-1", "priv-feed-item")?.isLocalDirty)
    assertEquals(false, dao.getCollectionEntry("priv-feed-member", "priv-feed-item")?.isLocalDirty)
}

private suspend fun seedMixed413Fixture(dao: RocheDao, itemCount: Int) {
    dao.upsertEntry(
        EntryEntity(
            id = "e1-small",
            kind = "album",
            title = "Small Entry",
            createdAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    seedBoardWithPublicItems(dao, boardId = "b1-oversized", itemCount = itemCount, summaryLen = 400)
}

private suspend fun seedBoardWithPublicItems(
    dao: RocheDao,
    boardId: String,
    itemCount: Int,
    summaryLen: Int,
) {
    dao.upsertBoard(
        BoardEntity(
            id = boardId,
            adapterType = "hacker_news",
            sourceKey = boardId,
            sourceUrl = "https://news.ycombinator.com/",
            title = "Board $boardId",
            isActive = false,
            snapshotHlc = REG_SNAP_HLC,
            createdAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
            isSnapshotDirty = true,
        )
    )
    val summary = "s".repeat(summaryLen)
    dao.insertBoardItems(
        (1..itemCount).map { idx ->
            BoardItemEntity(
                boardId = boardId,
                externalId = "story-$idx",
                rank = idx,
                title = "Story $idx",
                url = "https://example.com/story-$idx",
                summary = summary,
                fetchedAt = REG_TS,
            )
        }
    )
}

private fun assertEmptyBoardSnapshotDoesNotBlockSingleEntryQuarantine() {
    val request =
        PeerSyncRequestDto(
            peerId = REG_PEER_ID,
            entries = listOf(SyncEntryRecordDto(id = "e-poison", kind = "album", title = "Poison")),
            boards =
                listOf(
                    SyncBoardDto(
                        id = "b-empty-snap",
                        adapterType = "hacker_news",
                        sourceKey = "top",
                        sourceUrl = "https://news.ycombinator.com/",
                        title = "HN",
                        snapshotHlc = REG_SNAP_HLC,
                        hlc = REG_HLC,
                        snapshotItems = emptyList(),
                    )
                ),
        )
    val originalTracked =
        TrackedOutgoingSyncBatch(
            request = request,
            sentEntryHlcById = mapOf("e-poison" to REG_HLC),
            sentBoardSnapshotHlcById = mapOf("b-empty-snap" to REG_SNAP_HLC),
        )
    val retried = stripEntriesFor413Retry(request)
    val effectiveTracked = buildRetriedTrackedRequest(originalTracked, retried)
    val roundResult =
        buildSinglePeerSyncResult(
            originalTracked = originalTracked,
            effectiveTracked = effectiveTracked,
            roundCall =
                SyncRoundCallResult(
                    response = emptySyncResponse(syncSeq = 10L),
                    retriedRequestAfter413 = retried,
                ),
        )
    assertEquals(setOf("e-poison"), roundResult.droppedEntryIdsOn413)
    assertTrue(roundResult.droppedBoardSnapshotIdsOn413.isEmpty())
    assertEquals(0, roundResult.droppedBoardSnapshotMaxItemCount)

    val drainState =
        OverflowDrainState.create(
            initialSettings = Settings(peerId = REG_PEER_ID),
            initialCaughtUp = true,
            initialDigest = null,
            initialRound = roundResult,
        )
    assertTrue("e-poison" in drainState.queues.quarantinedIds)
    assertTrue(drainState.queues.quarantinedBoardSnapshotIds.isEmpty())
}

private fun assertNoDanglingSurrogates(value: String) {
    for (idx in value.indices) {
        val ch = value[idx]
        if (ch.isHighSurrogate()) {
            assertTrue(
                idx + 1 < value.length && value[idx + 1].isLowSurrogate(),
                "dangling high surrogate at index $idx in '$value'",
            )
        } else if (ch.isLowSurrogate()) {
            assertTrue(
                idx > 0 && value[idx - 1].isHighSurrogate(),
                "dangling low surrogate at index $idx in '$value'",
            )
        }
    }
}

private fun assertIsCaughtUpTerminalContinuationPageRules() {
    val emptyAt10 = emptySyncResponse(syncSeq = 10L, hasMore = false)
    assertTrue(isCaughtUpTerminalContinuationPage(emptyAt10, pageSeq = 10L))
    assertFalse(isCaughtUpTerminalContinuationPage(emptyAt10.copy(hasMore = true), pageSeq = 10L))
    assertFalse(isCaughtUpTerminalContinuationPage(emptyAt10.copy(syncSeq = 9L), pageSeq = 10L))

    val nonEmptyVariants =
        listOf(
            emptyAt10.copy(
                entries = listOf(SyncEntryRecordDto(id = "e1", kind = "book", title = "B"))
            ),
            emptyAt10.copy(
                collectionEntries = listOf(SyncCollectionEntryDto("c1", "e1", addedAt = REG_TS))
            ),
            emptyAt10.copy(
                collectionGenerators =
                    listOf(SyncCollectionGeneratorDto("c1", enabled = true, updatedAt = REG_TS))
            ),
            emptyAt10.copy(
                consumptionLog =
                    listOf(SyncConsumptionLogDto("l1", "e1", ts = REG_TS, status = "consumed"))
            ),
            emptyAt10.copy(
                comparisons =
                    listOf(SyncComparisonDto("cmp1", ts = REG_TS, ordering = listOf(listOf("e1"))))
            ),
            emptyAt10.copy(
                tombstones = listOf(SyncTombstoneDto("entry", "e1", deletedAt = REG_TS))
            ),
            emptyAt10.copy(
                boards =
                    listOf(
                        SyncBoardDto(
                            id = "b1",
                            adapterType = "hacker_news",
                            sourceKey = "top",
                            sourceUrl = "https://news.ycombinator.com/",
                            title = "HN",
                        )
                    )
            ),
            emptyAt10.copy(boardItemStates = listOf(SyncBoardItemStateDto("b1", "ext1"))),
        )
    for (resp in nonEmptyVariants) {
        assertFalse(isCaughtUpTerminalContinuationPage(resp, pageSeq = 10L))
    }
}

private suspend fun seedSkippedLocalOnlyAndOverflowFixture(dao: RocheDao) {
    dao.upsertEntry(
        EntryEntity(
            id = "sync-sent-1",
            kind = "album",
            title = "Sent Syncable Entry",
            createdAt = REG_TS_NEWER,
            updatedAt = REG_TS_NEWER,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertEntry(
        EntryEntity(
            id = "sync-overflow-2",
            kind = "album",
            title = "Overflow Syncable Entry",
            createdAt = REG_TS_OLDER,
            updatedAt = REG_TS_OLDER,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    seedSkippedLocalOnlyEntriesAndFeed(dao)
    seedSkippedLocalOnlyDynamicLogAndComp(dao)
    seedSkippedLocalOnlyBoardAndTombstone(dao)
}

private suspend fun seedSkippedLocalOnlyEntriesAndFeed(dao: RocheDao) {
    dao.upsertEntry(
        EntryEntity(
            id = "pdf-skip-1",
            kind = "article",
            title = "Local PDF Skip",
            url = "${LOCAL_PDF_SCHEME}skip-1.pdf",
            createdAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = "pdf-skip-1",
            inboxState = "unread",
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertEntry(
        EntryEntity(
            id = "priv-feed-skip",
            kind = "collection",
            title = "Private Feed Skip",
            createdAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = "priv-feed-skip", role = "feed"))
    dao.upsertFeedSource(
        FeedSourceEntity(
            collectionId = "priv-feed-skip",
            feedUrl = "http://192.168.1.50/skip.xml",
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
}

private suspend fun seedSkippedLocalOnlyDynamicLogAndComp(dao: RocheDao) {
    dao.upsertEntry(
        EntryEntity(
            id = "dyn-col-skip",
            kind = "collection",
            title = "Dynamic Skip",
            createdAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = false,
        )
    )
    dao.upsertCollectionSpec(
        CollectionSpecEntity(
            collectionId = "dyn-col-skip",
            role = "list",
            ruleJson = """{"kinds":["album"]}""",
        )
    )
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = "dyn-col-skip",
            entryId = "sync-sent-1",
            addedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.insertConsumptionLogIgnore(
        ConsumptionLogEntity(
            id = "log-pdf-skip",
            entryId = "pdf-skip-1",
            ts = REG_TS,
            status = "consumed",
            createdAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.insertComparisonIgnore(
        ComparisonEntity(
            id = "comp-bad-skip",
            ts = REG_TS,
            scopeCollectionId = null,
            orderingJson = "{not-valid-json",
            createdAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
}

private suspend fun seedSkippedLocalOnlyBoardAndTombstone(dao: RocheDao) {
    dao.upsertTombstone(
        TombstoneEntity(
            entityType = TOMBSTONE_ENTITY_ITEM,
            naturalKey = "manual\u0000${LOCAL_PDF_SCHEME}skip-tomb",
            deletedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertBoard(
        BoardEntity(
            id = "board-priv-skip",
            adapterType = "rss",
            sourceKey = "http://192.168.1.50/b",
            sourceUrl = "http://192.168.1.50/b",
            title = "Private LAN Board",
            snapshotHlc = REG_SNAP_HLC,
            createdAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
            isSnapshotDirty = true,
        )
    )
    dao.upsertBoardItemState(
        BoardItemStateEntity(
            boardId = "board-priv-skip",
            externalId = "ext-1",
            seenAt = REG_TS,
            lastSeenInSnapshotAt = REG_TS,
            updatedAt = REG_TS,
            hlc = REG_HLC,
            isLocalDirty = true,
        )
    )
}

private suspend fun assertAllSkippedLocalOnlyDirtyRowsClearedAndOverflowPreserved(dao: RocheDao) {
    assertEquals(false, dao.getEntryById("pdf-skip-1")?.isLocalDirty)
    assertEquals(false, dao.getEntryStateById("pdf-skip-1")?.isLocalDirty)
    assertEquals(false, dao.getEntryById("priv-feed-skip")?.isLocalDirty)
    assertEquals(false, dao.getFeedSourceById("priv-feed-skip")?.isLocalDirty)
    assertEquals(false, dao.getCollectionEntry("dyn-col-skip", "sync-sent-1")?.isLocalDirty)
    assertEquals(false, dao.getConsumptionLogById("log-pdf-skip")?.isLocalDirty)
    assertEquals(false, dao.getComparisonById("comp-bad-skip")?.isLocalDirty)
    assertEquals(
        false,
        dao.getTombstone(TOMBSTONE_ENTITY_ITEM, "manual\u0000${LOCAL_PDF_SCHEME}skip-tomb")
            ?.isLocalDirty,
    )
    val privBoard = dao.getBoardById("board-priv-skip")
    assertEquals(false, privBoard?.isLocalDirty)
    assertEquals(false, privBoard?.isSnapshotDirty)
    assertEquals(false, dao.getBoardItemState("board-priv-skip", "ext-1")?.isLocalDirty)

    assertEquals(false, dao.getEntryById("sync-sent-1")?.isLocalDirty)
    assertEquals(
        true,
        dao.getEntryById("sync-overflow-2")?.isLocalDirty,
        "unsent syncable overflow row must remain dirty",
    )
}

private fun payloadTooLargeResponse(): HttpResponse =
    HttpResponse(statusCode = 413, body = """{"title":"Payload Too Large","status":413}""")

private fun emptySyncResponse(syncSeq: Long, hasMore: Boolean = false): PeerSyncResponseDto =
    PeerSyncResponseDto(
        serverPeerId = "server",
        syncSeq = syncSeq,
        serverHlc = REG_HLC,
        syncTimestamp = REG_TS,
        hasMore = hasMore,
    )

private fun okSyncJson(syncSeq: Long, hasMore: Boolean = false, digest: String? = null): String {
    val digestField = digest?.let { ""","collection_memberships_digest":"$it"""" }.orEmpty()
    return """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"$REG_HLC","sync_timestamp":"$REG_TS","has_more":$hasMore,"reset_required":false,"active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]$digestField}"""
}
