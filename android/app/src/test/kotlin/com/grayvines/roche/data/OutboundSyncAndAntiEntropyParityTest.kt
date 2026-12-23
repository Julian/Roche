package com.grayvines.roche.data

import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.BoardItemEntity
import com.grayvines.roche.data.local.BoardItemStateEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ComparisonEntity
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SyncCollectionMembershipDigestRow
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.rocheJson
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.PullResyncResult
import com.grayvines.roche.data.sync.ReconcileContext
import com.grayvines.roche.data.sync.ReconcileHooks
import com.grayvines.roche.data.sync.SentBoardVersion
import com.grayvines.roche.data.sync.SentFeedSourceVersion
import com.grayvines.roche.data.sync.TrackedOutgoingSyncBatch
import com.grayvines.roche.data.sync.acknowledgeSentAndDeferredRows
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.computeMembershipsDigest
import com.grayvines.roche.data.sync.isSyncableDigestRow
import com.grayvines.roche.data.sync.reconcileMembershipsIfNeeded
import com.grayvines.roche.data.sync.toFfiPollableSource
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

private const val PARITY_TS = "2026-12-12T10:00:00Z"
private const val PARITY_TS_OLD = "2026-12-12T09:00:00Z"
private const val PARITY_HLC = "001796983200000-0000-android"
private const val PARITY_SNAP_HLC = "001796983200000-0001-android"
private const val PARITY_PEER_ID = "android-parity-peer"
private const val PARITY_COL_ID = "parity-manual-col"

class OutboundSyncAndAntiEntropyParityTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "outbound_parity_test.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `reset_required restore_rollback retries with full bidirectional push`() = runTest {
        seedCleanEntry(env.database.dao(), id = "clean-post-backup", title = "Post Backup Album")
        val requests = ArrayList<PeerSyncRequestDto>()
        val coordinator = buildCoordinator { req ->
            val parsed =
                rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), req.body.orEmpty())
            requests.add(parsed)
            if (requests.size == 1) {
                HttpResponse(
                    statusCode = 200,
                    body = resetPeerSyncJson(syncSeq = 20, resetReason = "restore_rollback"),
                )
            } else {
                HttpResponse(statusCode = 200, body = okPeerSyncJson(syncSeq = 20))
            }
        }
        configureServer(cursor = "80")

        coordinator.syncAndCooperativePoll(env.settings.settings.first())

        assertEquals(listOf(80L, 0L), requests.map { it.sinceSeq })
        assertTrue(requests[0].entries.none { it.id == "clean-post-backup" })
        assertTrue(requests[1].entries.any { it.id == "clean-post-backup" })
        assertEquals("20", env.settings.settings.first().lastPeerSyncCursor)
    }

    @Test
    fun `reset_required tombstones_pruned stays pull-only even across an interrupted retry`() =
        runTest {
            seedCleanEntry(env.database.dao(), id = "clean-pruned-item", title = "Already Synced")
            val requests = ArrayList<PeerSyncRequestDto>()
            val resetBody = resetPeerSyncJson(syncSeq = 50, resetReason = "tombstones_pruned")
            val coordinator = buildCoordinator { req ->
                val parsed =
                    rocheJson.decodeFromString(PeerSyncRequestDto.serializer(), req.body.orEmpty())
                requests.add(parsed)
                when (requests.size) {
                    1 -> HttpResponse(statusCode = 200, body = resetBody)
                    2 -> HttpResponse(statusCode = 503, body = "interrupted retry")
                    else -> HttpResponse(statusCode = 200, body = okPeerSyncJson(syncSeq = 50))
                }
            }
            configureServer(cursor = "80")

            val firstResult = runSuspendCatching {
                coordinator.syncAndCooperativePoll(env.settings.settings.first())
            }
            assertTrue(firstResult.isFailure)
            assertEquals("0", env.settings.settings.first().lastPeerSyncCursor)
            assertEquals(listOf(80L, 0L), requests.map { it.sinceSeq })
            assertTrue(requests[1].entries.none { it.id == "clean-pruned-item" })

            coordinator.syncAndCooperativePoll(env.settings.settings.first())
            assertEquals(listOf(80L, 0L, 0L), requests.map { it.sinceSeq })
            assertTrue(requests[2].entries.none { it.id == "clean-pruned-item" })
            assertEquals("50", env.settings.settings.first().lastPeerSyncCursor)
        }

    @Test
    fun `outbound sync strips localpdf private tombstones boards media dynamic memberships and generator target`() =
        runTest {
            val dao = env.database.dao()
            seedPrivacyFilterFixture(dao)

            val batch =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = PARITY_PEER_ID,
                            deviceName = "Pixel",
                            sinceSeq = 10L,
                        ),
                )
            val req = batch.request
            assertTrue(req.entries.none { it.id == "pdf-local-1" })
            assertEquals(
                listOf("manual\u0000https://example.com/public-ok"),
                req.tombstones.map { it.naturalKey },
            )
            assertEquals(listOf("pub-board"), req.boards.map { it.id })
            assertEquals(
                listOf("pub-story"),
                req.boards.single().snapshotItems.orEmpty().map { it.externalId },
            )
            assertEquals(listOf("pub-board"), req.boardItemStates.map { it.boardId })
            val mediaEntry = req.entries.single { it.id == "art-priv-media" }
            assertNull(mediaEntry.thumbnailUrl)
            assertNull(mediaEntry.content?.audioUrl)
            assertTrue(req.collectionEntries.none { it.collectionId == "dyn-col" })
            assertTrue(req.collectionGenerators.none { it.currentEntryId == "pdf-local-1" })
            val genDto = req.collectionGenerators.firstOrNull { it.collectionId == PARITY_COL_ID }
            assertNotNull(genDto)
            val sanitizedGen = checkNotNull(genDto)
            assertNull(sanitizedGen.currentEntryId)
            assertNull(sanitizedGen.drawnAt)
        }

    @Test
    fun `InboxRepository localpdf state updates and deleteItem never emit dirty sync rows`() =
        runTest {
            val dao = env.database.dao()
            val pdfId = "local-pdf-inbox-1"
            seedLocalPdfInboxItem(dao, pdfId)

            env.repository.inbox.setReadState(pdfId, isRead = true)
            env.repository.inbox.updateReadProgress(pdfId, progress = 0.5)
            assertEquals(false, dao.getEntryStateById(pdfId)?.isLocalDirty)

            assertEquals("Private Local PDF", env.repository.inbox.deleteItem(pdfId).getOrThrow())
            assertTrue(
                dao.getDirtyTombstones().isEmpty(),
                "deleting a localpdf:// item must never emit a dirty tombstone",
            )
        }

    @Test
    fun `batch outbound dirty clearing guards feed and board poll telemetry fields`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            seedDirtyFeedAndBoardForTelemetryRace(dao)
            assertFeedDirtyClearGuardedByTelemetry(dao)
            assertBoardDirtyClearGuardedByTelemetry(dao)
        }
    }

    @Test
    fun `delta sync bundles clean mergedIntoId canonical target before dirty stub`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            seedCleanEntry(dao, id = "canon-target", title = "Canonical Work")
            dao.upsertEntry(
                EntryEntity(
                    id = "dup-stub",
                    kind = "album",
                    title = "Duplicate Stub",
                    mergedIntoId = "canon-target",
                    createdAt = PARITY_TS,
                    updatedAt = PARITY_TS,
                    hlc = PARITY_HLC,
                    isLocalDirty = true,
                )
            )

            val batch =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = PARITY_PEER_ID,
                            deviceName = "Pixel",
                            sinceSeq = 10L,
                        ),
                )
            val ids = batch.request.entries.map { it.id }
            assertTrue("canon-target" in ids, "clean merge target must be bundled in delta sync")
            assertTrue("dup-stub" in ids, "dirty merged stub must be sent in delta sync")
            assertTrue(
                ids.indexOf("canon-target") < ids.indexOf("dup-stub"),
                "canonical merge target must precede merged stub in request.entries",
            )
        }
    }

    @Test
    fun `isSyncableDigestRow aligns digest with server for bad URLs localpdf and non-public feeds`() =
        runTest {
            val nonPublic = setOf("priv-feed-id")
            assertTrue(
                isSyncableDigestRow(
                    digestRow("cred-entry", "https://user:pass@private.example.com/item"),
                    nonPublic,
                )
            )
            assertTrue(
                isSyncableDigestRow(
                    digestRow("ftp-entry", "ftp://example.com/archive.zip"),
                    nonPublic,
                )
            )
            assertFalse(
                isSyncableDigestRow(
                    digestRow("pdf-entry", "${LOCAL_PDF_SCHEME}doc-1.pdf"),
                    nonPublic,
                )
            )
            assertFalse(isSyncableDigestRow(digestRow("priv-feed-id", null), nonPublic))

            seedAntiEntropyDigestParityFixture(env.database.dao())
            val expectedDigest =
                computeMembershipsDigest(
                    listOf(PARITY_COL_ID to "alb-public", PARITY_COL_ID to "alb-cred-url")
                )
            var snapshotFetched = false
            configureServer(cursor = "50")
            val outcome =
                reconcileMembershipsIfNeeded(
                    ctx =
                        ReconcileContext(
                            dao = env.database.dao(),
                            writeLock = env.database.writeLock,
                            serverApi =
                                tailnetServerApi {
                                    snapshotFetched = true
                                    HttpResponse(statusCode = 500, body = "must not fetch")
                                },
                            settings = env.settings.settings.first(),
                            hooks =
                                ReconcileHooks(
                                    onDeltaCatchup = { PullResyncResult(caughtUp = true) },
                                    onFullPullResync = { PullResyncResult(caughtUp = true) },
                                ),
                        ),
                    serverDigest = expectedDigest,
                )
            assertFalse(snapshotFetched)
            assertEquals(0, outcome.prunedCount)
        }

    @Test
    fun `reconcileMembershipsIfNeeded aborts prune when delta catchup is not caught up`() =
        runTest {
            val dao = env.database.dao()
            seedManualCollection(dao, PARITY_COL_ID, listOf("alb-1", "alb-local-extra"))
            val serverPairs = listOf(PARITY_COL_ID to "alb-1", PARITY_COL_ID to "alb-server-only")
            val serverDigest = computeMembershipsDigest(serverPairs)
            configureServer(cursor = "50")

            var deltaCalls = 0
            var fullPullCalls = 0
            val outcome =
                reconcileMembershipsIfNeeded(
                    ctx =
                        ReconcileContext(
                            dao = dao,
                            writeLock = env.database.writeLock,
                            serverApi =
                                tailnetServerApi {
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            """{"sync_seq":55,"digest":"$serverDigest","collections":[{"collection_id":"$PARITY_COL_ID","entry_ids":["alb-1","alb-server-only"]}]}""",
                                    )
                                },
                            settings = env.settings.settings.first(),
                            hooks =
                                ReconcileHooks(
                                    onDeltaCatchup = {
                                        deltaCalls++
                                        PullResyncResult(caughtUp = false, syncSeq = 52L)
                                    },
                                    onFullPullResync = {
                                        fullPullCalls++
                                        PullResyncResult(caughtUp = true, syncSeq = 55L)
                                    },
                                ),
                        ),
                    serverDigest = serverDigest,
                )

            assertEquals(1, deltaCalls)
            assertEquals(0, fullPullCalls)
            assertEquals(0, outcome.prunedCount)
            assertFalse(outcome.ranPullResync)
            assertNotNull(dao.getCollectionEntry(PARITY_COL_ID, "alb-local-extra"))
        }

    @Test
    fun `outbound telemetry normalization malformed or private-scope comparisons and FeedRow canonical URL`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedTelemetryAndComparisonFixture(dao)

                val batch =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = PARITY_PEER_ID,
                                deviceName = "Pixel",
                                sinceSeq = 10L,
                            ),
                    )
                val feedDto =
                    checkNotNull(
                        batch.request.entries.single { it.id == "feed-err-norm" }.feedSource
                    )
                assertNull(feedDto.lastError)
                assertNull(feedDto.lastErrorBy)
                assertEquals(0, feedDto.consecutiveFailures)

                val boardDto = batch.request.boards.single { it.id == "board-err-norm" }
                assertNull(boardDto.lastError)
                assertNull(boardDto.lastErrorBy)
                assertEquals(0, boardDto.consecutiveFailures)

                assertEquals(listOf("comp-valid"), batch.request.comparisons.map { it.id })
                assertEquals(setOf("comp-valid"), batch.sentComparisonHlcById.keys)

                val feedRow =
                    FeedRow(
                        id = "feed-hrw",
                        title = "Example",
                        url = "HTTPS://Example.COM:443/a/../rss.xml",
                    )
                assertEquals("https://example.com/rss.xml", feedRow.toFfiPollableSource().url)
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

private suspend fun seedCleanEntry(dao: RocheDao, id: String, title: String) {
    dao.upsertEntry(
        EntryEntity(
            id = id,
            kind = "album",
            title = title,
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
}

private suspend fun seedManualCollection(dao: RocheDao, colId: String, entryIds: List<String>) {
    dao.upsertEntry(
        EntryEntity(
            id = colId,
            kind = "collection",
            title = "Manual List",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = colId, role = "list"))
    for (entryId in entryIds) {
        seedCleanEntry(dao, id = entryId, title = "Album $entryId")
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = colId,
                entryId = entryId,
                addedAt = PARITY_TS,
                hlc = PARITY_HLC,
                isLocalDirty = false,
            )
        )
    }
}

private suspend fun seedPrivacyFilterFixture(dao: RocheDao) {
    dao.upsertEntry(
        EntryEntity(
            id = "pdf-local-1",
            kind = "article",
            title = "Local PDF",
            url = "${LOCAL_PDF_SCHEME}doc-1.pdf",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertEntry(
        EntryEntity(
            id = "art-priv-media",
            kind = "article",
            title = "Private Media Article",
            url = "https://example.com/ep-1",
            thumbnailUrl = "http://192.168.1.50/thumb.jpg",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertEntryContent(
        EntryContentEntity(
            entryId = "art-priv-media",
            contentType = "audio",
            audioUrl = "http://127.0.0.1:8080/ep-1.mp3",
        )
    )
    seedManualCollection(dao, PARITY_COL_ID, emptyList())
    dao.upsertCollectionGenerator(
        CollectionGeneratorEntity(
            collectionId = PARITY_COL_ID,
            enabled = true,
            currentEntryId = "pdf-local-1",
            drawnAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertEntry(
        EntryEntity(
            id = "dyn-col",
            kind = "collection",
            title = "Dynamic",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
    dao.upsertCollectionSpec(
        CollectionSpecEntity(
            collectionId = "dyn-col",
            role = "list",
            ruleJson = """{"kinds":["article"]}""",
        )
    )
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = "dyn-col",
            entryId = "art-priv-media",
            addedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
    seedPrivacyTombstones(dao)
    seedPrivacyBoards(dao)
}

private suspend fun seedPrivacyTombstones(dao: RocheDao) {
    val tombstones =
        listOf(
            TombstoneEntity(
                TOMBSTONE_ENTITY_ITEM,
                "manual\u0000${LOCAL_PDF_SCHEME}doc-1",
                PARITY_TS,
                PARITY_HLC,
                isLocalDirty = true,
            ),
            TombstoneEntity(
                TOMBSTONE_ENTITY_FEED,
                "http://192.168.1.50/rss.xml",
                PARITY_TS,
                PARITY_HLC,
                isLocalDirty = true,
            ),
            TombstoneEntity(
                TOMBSTONE_ENTITY_FEED,
                "https://box.tail1234.ts.net/rss.xml",
                PARITY_TS,
                PARITY_HLC,
                isLocalDirty = true,
            ),
            TombstoneEntity(
                TOMBSTONE_ENTITY_ITEM,
                "manual\u0000https://user:pass@example.com/secret",
                PARITY_TS,
                PARITY_HLC,
                isLocalDirty = true,
            ),
            TombstoneEntity(
                TOMBSTONE_ENTITY_ITEM,
                "manual\u0000https://example.com/public-ok",
                PARITY_TS,
                PARITY_HLC,
                isLocalDirty = true,
            ),
        )
    tombstones.forEach { dao.upsertTombstone(it) }
}

private suspend fun seedPrivacyBoards(dao: RocheDao) {
    dao.upsertBoard(
        BoardEntity(
            id = "priv-board",
            adapterType = "rss",
            sourceKey = "http://192.168.1.50/board",
            sourceUrl = "http://192.168.1.50/board",
            title = "LAN Board",
            snapshotHlc = PARITY_SNAP_HLC,
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
            isSnapshotDirty = true,
        )
    )
    dao.insertBoardItems(
        listOf(
            BoardItemEntity(
                boardId = "priv-board",
                externalId = "priv-ext",
                rank = 1,
                title = "LAN Item",
                url = "https://example.com/lan-story",
                fetchedAt = PARITY_TS,
            )
        )
    )
    dao.upsertBoardItemState(
        BoardItemStateEntity(
            boardId = "priv-board",
            externalId = "priv-ext",
            seenAt = PARITY_TS,
            lastSeenInSnapshotAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
    seedPublicBoardWithPrivateAndPublicItems(dao)
}

private suspend fun seedPublicBoardWithPrivateAndPublicItems(dao: RocheDao) {
    dao.upsertBoard(
        BoardEntity(
            id = "pub-board",
            adapterType = "hacker_news",
            sourceKey = "top",
            sourceUrl = "https://news.ycombinator.com/",
            title = "HN",
            snapshotHlc = PARITY_SNAP_HLC,
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
            isSnapshotDirty = true,
        )
    )
    dao.insertBoardItems(
        listOf(
            BoardItemEntity(
                boardId = "pub-board",
                externalId = "priv-story",
                rank = 1,
                title = "Private Target",
                url = "http://127.0.0.1/secret",
                fetchedAt = PARITY_TS,
            ),
            BoardItemEntity(
                boardId = "pub-board",
                externalId = "pub-story",
                rank = 2,
                title = "Public Target",
                url = "https://example.com/story",
                fetchedAt = PARITY_TS,
            ),
        )
    )
    dao.upsertBoardItemState(
        BoardItemStateEntity(
            boardId = "pub-board",
            externalId = "pub-story",
            seenAt = PARITY_TS,
            lastSeenInSnapshotAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
}

private suspend fun seedLocalPdfInboxItem(dao: RocheDao, pdfId: String) {
    dao.upsertEntry(
        EntryEntity(
            id = pdfId,
            kind = "article",
            title = "Private Local PDF",
            url = "${LOCAL_PDF_SCHEME}$pdfId.pdf",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
    dao.upsertEntryContent(EntryContentEntity(entryId = pdfId, contentType = "pdf"))
    dao.upsertEntryState(
        EntryStateEntity(
            entryId = pdfId,
            inboxState = "unread",
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
}

private suspend fun seedDirtyFeedAndBoardForTelemetryRace(dao: RocheDao) {
    dao.upsertEntry(
        EntryEntity(
            id = "feed-race",
            kind = "collection",
            title = "Race Feed",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
    dao.upsertFeedSource(
        FeedSourceEntity(
            collectionId = "feed-race",
            feedUrl = "https://example.com/race.xml",
            lastPolledAt = PARITY_TS,
            lastError = "timeout",
            lastErrorBy = PARITY_PEER_ID,
            consecutiveFailures = 2,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertBoard(
        BoardEntity(
            id = "board-race",
            adapterType = "hacker_news",
            sourceKey = "best",
            sourceUrl = "https://news.ycombinator.com/best",
            title = "HN Best",
            lastPolledAt = PARITY_TS,
            lastError = "http 503",
            lastErrorBy = PARITY_PEER_ID,
            consecutiveFailures = 3,
            snapshotHlc = PARITY_SNAP_HLC,
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
}

private fun digestRow(entryId: String, entryUrl: String?): SyncCollectionMembershipDigestRow =
    SyncCollectionMembershipDigestRow(
        collectionId = PARITY_COL_ID,
        entryId = entryId,
        entryUrl = entryUrl,
        isMembershipDirty = false,
        isCollectionDirty = false,
    )

private fun emptyAckRequest(): PeerSyncRequestDto =
    PeerSyncRequestDto(peerId = PARITY_PEER_ID, deviceName = "Pixel", sinceSeq = 0L)

private suspend fun assertFeedDirtyClearGuardedByTelemetry(dao: RocheDao) {
    val wrongPolled =
        SentFeedSourceVersion(
            hlc = PARITY_HLC,
            lastPolledAt = PARITY_TS_OLD,
            lastError = "timeout",
            consecutiveFailures = 2,
        )
    acknowledgeSentAndDeferredRows(
        dao,
        TrackedOutgoingSyncBatch(
            request = emptyAckRequest(),
            sentFeedSourceVersionById = mapOf("feed-race" to wrongPolled),
        ),
    )
    assertEquals(true, dao.getFeedSourceById("feed-race")?.isLocalDirty)

    val wrongError = wrongPolled.copy(lastPolledAt = PARITY_TS, lastError = "")
    acknowledgeSentAndDeferredRows(
        dao,
        TrackedOutgoingSyncBatch(
            request = emptyAckRequest(),
            sentFeedSourceVersionById = mapOf("feed-race" to wrongError),
        ),
    )
    assertEquals(true, dao.getFeedSourceById("feed-race")?.isLocalDirty)

    val wrongFailures = wrongError.copy(lastError = "timeout", consecutiveFailures = 1)
    acknowledgeSentAndDeferredRows(
        dao,
        TrackedOutgoingSyncBatch(
            request = emptyAckRequest(),
            sentFeedSourceVersionById = mapOf("feed-race" to wrongFailures),
        ),
    )
    assertEquals(true, dao.getFeedSourceById("feed-race")?.isLocalDirty)

    val matching = wrongFailures.copy(consecutiveFailures = 2)
    acknowledgeSentAndDeferredRows(
        dao,
        TrackedOutgoingSyncBatch(
            request = emptyAckRequest(),
            sentFeedSourceVersionById = mapOf("feed-race" to matching),
        ),
    )
    assertEquals(false, dao.getFeedSourceById("feed-race")?.isLocalDirty)
}

private suspend fun assertBoardDirtyClearGuardedByTelemetry(dao: RocheDao) {
    val wrongError =
        SentBoardVersion(
            hlc = PARITY_HLC,
            snapshotHlc = PARITY_SNAP_HLC,
            lastPolledAt = PARITY_TS,
            lastError = "",
            consecutiveFailures = 3,
        )
    acknowledgeSentAndDeferredRows(
        dao,
        TrackedOutgoingSyncBatch(
            request = emptyAckRequest(),
            sentBoardVersionById = mapOf("board-race" to wrongError),
        ),
    )
    assertEquals(true, dao.getBoardById("board-race")?.isLocalDirty)

    val wrongFailures = wrongError.copy(lastError = "http 503", consecutiveFailures = 2)
    acknowledgeSentAndDeferredRows(
        dao,
        TrackedOutgoingSyncBatch(
            request = emptyAckRequest(),
            sentBoardVersionById = mapOf("board-race" to wrongFailures),
        ),
    )
    assertEquals(true, dao.getBoardById("board-race")?.isLocalDirty)

    val matching = wrongFailures.copy(consecutiveFailures = 3)
    acknowledgeSentAndDeferredRows(
        dao,
        TrackedOutgoingSyncBatch(
            request = emptyAckRequest(),
            sentBoardVersionById = mapOf("board-race" to matching),
        ),
    )
    assertEquals(false, dao.getBoardById("board-race")?.isLocalDirty)
}

private suspend fun seedAntiEntropyDigestParityFixture(dao: RocheDao) {
    seedManualCollection(dao, PARITY_COL_ID, listOf("alb-public"))
    dao.upsertEntry(
        EntryEntity(
            id = "alb-cred-url",
            kind = "article",
            title = "Credentialed Entry",
            url = "https://user:pass@private.example.com/item",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
    dao.upsertEntry(
        EntryEntity(
            id = "alb-local-pdf",
            kind = "article",
            title = "Local PDF",
            url = "${LOCAL_PDF_SCHEME}digest-1.pdf",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
    dao.upsertEntry(
        EntryEntity(
            id = "priv-feed-member",
            kind = "collection",
            title = "Private LAN Feed",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
    dao.upsertFeedSource(
        FeedSourceEntity(
            collectionId = "priv-feed-member",
            feedUrl = "http://192.168.1.50/rss.xml",
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
    for (memberId in listOf("alb-cred-url", "alb-local-pdf", "priv-feed-member")) {
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = PARITY_COL_ID,
                entryId = memberId,
                addedAt = PARITY_TS,
                hlc = PARITY_HLC,
                isLocalDirty = false,
            )
        )
    }
}

private suspend fun seedTelemetryAndComparisonFixture(dao: RocheDao) {
    seedTelemetryNormalizationFixture(dao)
    seedComparisonFilterFixture(dao)
}

private suspend fun seedTelemetryNormalizationFixture(dao: RocheDao) {
    dao.upsertEntry(
        EntryEntity(
            id = "feed-err-norm",
            kind = "collection",
            title = "Normalized Feed",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = "feed-err-norm", role = "feed"))
    dao.upsertFeedSource(
        FeedSourceEntity(
            collectionId = "feed-err-norm",
            feedUrl = "https://example.com/norm.xml",
            lastError = "   ",
            lastErrorBy = "stale-peer",
            consecutiveFailures = 4,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
    dao.upsertBoard(
        BoardEntity(
            id = "board-err-norm",
            adapterType = "hacker_news",
            sourceKey = "newest",
            sourceUrl = "https://news.ycombinator.com/newest",
            title = "HN Newest",
            lastError = null,
            lastErrorBy = "stale-peer",
            consecutiveFailures = 3,
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = true,
        )
    )
}

private suspend fun seedComparisonFilterFixture(dao: RocheDao) {
    seedCleanEntry(dao, id = "rank-a", title = "Work A")
    seedCleanEntry(dao, id = "rank-b", title = "Work B")
    dao.upsertEntry(
        EntryEntity(
            id = "pdf-scope",
            kind = "article",
            title = "Local PDF Scope",
            url = "${LOCAL_PDF_SCHEME}scope.pdf",
            createdAt = PARITY_TS,
            updatedAt = PARITY_TS,
            hlc = PARITY_HLC,
            isLocalDirty = false,
        )
    )
    dao.insertComparisonsIgnore(
        listOf(
            ComparisonEntity(
                id = "comp-malformed",
                ts = PARITY_TS,
                scopeCollectionId = null,
                orderingJson = "{not-valid-json",
                createdAt = PARITY_TS,
                hlc = PARITY_HLC,
                isLocalDirty = true,
            ),
            ComparisonEntity(
                id = "comp-unsynced-scope",
                ts = PARITY_TS,
                scopeCollectionId = "pdf-scope",
                orderingJson = """[["rank-a"],["rank-b"]]""",
                createdAt = PARITY_TS,
                hlc = PARITY_HLC,
                isLocalDirty = true,
            ),
            ComparisonEntity(
                id = "comp-valid",
                ts = PARITY_TS,
                scopeCollectionId = null,
                orderingJson = """[["rank-a"],["rank-b"]]""",
                createdAt = PARITY_TS,
                hlc = PARITY_HLC,
                isLocalDirty = true,
            ),
        )
    )
}

private fun resetPeerSyncJson(syncSeq: Long, resetReason: String): String =
    """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"$PARITY_HLC","sync_timestamp":"$PARITY_TS","has_more":false,"reset_required":true,"reset_reason":"$resetReason","active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""

private fun okPeerSyncJson(syncSeq: Long): String =
    """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"$PARITY_HLC","sync_timestamp":"$PARITY_TS","has_more":false,"reset_required":false,"active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""
