package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.LOCAL_PDF_SCHEME
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.remote.SyncEntryLinkDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedLinkDto
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.partitionInitialEntryLinks
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.data.sync.splitNonEntrySlicesFor413Retry
import com.grayvines.roche.model.EntryLinkOrigin
import com.grayvines.roche.model.FeedLinkOrigin
import com.grayvines.roche.model.LinkStatus
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SimulcastSyncTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `B1 wire JSON serialization always emits default status, origin, timestamps, and hlc`() {
        val feedJson =
            coreJson.encodeToString(
                SyncFeedLinkDto(
                    feedAId = FEED_POD,
                    feedBId = FEED_YT,
                    status = "linked",
                    origin = "manual",
                    createdAt = "2026-12-01T12:00:00Z",
                    updatedAt = "2026-12-01T12:00:00Z",
                    hlc = "100-0-n1",
                )
            )
        val feedObj = coreJson.parseToJsonElement(feedJson).jsonObject
        assertEquals("linked", feedObj["status"]?.jsonPrimitive?.content)
        assertEquals("manual", feedObj["origin"]?.jsonPrimitive?.content)
        assertEquals("2026-12-01T12:00:00Z", feedObj["created_at"]?.jsonPrimitive?.content)
        assertEquals("100-0-n1", feedObj["hlc"]?.jsonPrimitive?.content)

        val entryJson =
            coreJson.encodeToString(
                SyncEntryLinkDto(
                    entryAId = ENTRY_POD,
                    entryBId = ENTRY_YT,
                    status = "linked",
                    origin = "manual",
                    createdAt = "2026-12-01T12:00:00Z",
                    updatedAt = "2026-12-01T12:00:00Z",
                    hlc = "101-0-n1",
                )
            )
        val entryObj = coreJson.parseToJsonElement(entryJson).jsonObject
        assertEquals("linked", entryObj["status"]?.jsonPrimitive?.content)
        assertEquals("manual", entryObj["origin"]?.jsonPrimitive?.content)
        assertEquals("2026-12-01T12:00:00Z", entryObj["updated_at"]?.jsonPrimitive?.content)
        assertEquals("101-0-n1", entryObj["hlc"]?.jsonPrimitive?.content)
    }

    @Test
    fun `outgoing sync includes dirty simulcast links, splits cleanly on 413, clears dirty on ack, and B5 strips localpdf endpoints`() =
        runTest {
            val env = TestRocheEnv(tempDir, "simulcast_sync_out.preferences_pb")
            try {
                val dao = env.database.dao()
                seedSyncFixtures(dao)
                // Clean localpdf:// entry (isLocalDirty = false) linked via a dirty entry_link!
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = ENTRY_LOCAL_PDF,
                        feedId = null,
                        feedTitle = "arXiv / PDF",
                        title = "Local Private Paper",
                        url = "${LOCAL_PDF_SCHEME}abc123.pdf",
                        contentType = "pdf",
                        entryKind = "paper",
                        inboxState = "none",
                    ),
                    markDirty = false,
                )
                env.repository.simulcast.linkFeeds(
                    feedAId = FEED_POD,
                    feedBId = FEED_YT,
                    staticVideoFeedId = FEED_YT,
                )
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_YT)
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_LOCAL_PDF)

                // Delta sync (sinceSeq > 0): B5 must detect clean localpdf:// endpoint & strip
                // link!
                val tracked =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = "peer-a",
                                deviceName = "Pixel",
                                sinceSeq = 10L,
                            ),
                    )
                assertEquals(1, tracked.request.feedLinks.size)
                assertEquals(1, tracked.request.entryLinks.size)
                assertEquals(FEED_POD, tracked.request.feedLinks.single().feedAId)
                assertEquals(FEED_YT, tracked.request.feedLinks.single().staticVideoFeedId)
                val outEntryLink = tracked.request.entryLinks.single()
                assertEquals(ENTRY_POD, outEntryLink.entryAId)
                assertEquals(ENTRY_YT, outEntryLink.entryBId)
                assertFalse(
                    tracked.request.entryLinks.any {
                        it.entryAId == ENTRY_LOCAL_PDF || it.entryBId == ENTRY_LOCAL_PDF
                    },
                    "localpdf:// link must be stripped from delta sync payload",
                )

                // 413 non-entry slice split drops one non-entry slice while preserving valid
                // request.
                val shrunk = splitNonEntrySlicesFor413Retry(tracked.request)
                assertNotNull(shrunk)
                assertTrue(
                    shrunk!!.feedLinks.size + shrunk.entryLinks.size <
                        tracked.request.feedLinks.size + tracked.request.entryLinks.size
                )

                // Reconciling a server response acknowledging our push clears is_local_dirty.
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = env.database.writeLock,
                    response = PeerSyncResponseDto(serverPeerId = "srv"),
                    sentBatch = tracked,
                )
                assertTrue(dao.getDirtyFeedLinks().isEmpty())
                assertTrue(dao.getDirtyEntryLinks().isEmpty())

                // M1: Initial full sync (sinceSeq == 0, small maxEntries) with a CLEAN localpdf://
                // entry linked via a CLEAN entry_link MUST NEVER leak the localpdf:// link!
                val initialTracked =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = "peer-a",
                                deviceName = "Pixel",
                                sinceSeq = 0L,
                                maxEntries = 1,
                            ),
                    )
                assertFalse(
                    initialTracked.request.entryLinks.any {
                        it.entryAId == ENTRY_LOCAL_PDF || it.entryBId == ENTRY_LOCAL_PDF
                    },
                    "Clean localpdf:// link leaked during initial full sync",
                )

                // M1 (unloaded DB entries partition): clean link to unloaded localpdf:// is dropped
                // (neither loaded nor deferred), while clean link to unloaded syncable entry is
                // deferred (not emitted prematurely without its endpoint).
                val cleanLocalPdfLink =
                    EntryLinkEntity(
                        entryAId = ENTRY_LOCAL_PDF,
                        entryBId = ENTRY_POD,
                        status = LinkStatus.LINKED.wireValue,
                        origin = EntryLinkOrigin.MANUAL.wireValue,
                        createdAt = "2026-12-01T12:00:00Z",
                        updatedAt = "2026-12-01T12:00:00Z",
                        hlc = "100-0-n1",
                        isLocalDirty = false,
                    )
                val cleanUnloadedSyncableLink =
                    EntryLinkEntity(
                        entryAId = ENTRY_POD,
                        entryBId = "entry-unloaded-syncable",
                        status = LinkStatus.LINKED.wireValue,
                        origin = EntryLinkOrigin.MANUAL.wireValue,
                        createdAt = "2026-12-01T12:00:00Z",
                        updatedAt = "2026-12-01T12:00:00Z",
                        hlc = "101-0-n1",
                        isLocalDirty = false,
                    )
                val cleanLoadedLink =
                    EntryLinkEntity(
                        entryAId = ENTRY_POD,
                        entryBId = ENTRY_YT,
                        status = LinkStatus.LINKED.wireValue,
                        origin = EntryLinkOrigin.MANUAL.wireValue,
                        createdAt = "2026-12-01T12:00:00Z",
                        updatedAt = "2026-12-01T12:00:00Z",
                        hlc = "102-0-n1",
                        isLocalDirty = false,
                    )
                val part =
                    partitionInitialEntryLinks(
                        allEntryLinks =
                            listOf(cleanLocalPdfLink, cleanUnloadedSyncableLink, cleanLoadedLink),
                        loadedEntryIds = setOf(ENTRY_POD, ENTRY_YT),
                        unloadedSyncableEntryIds = setOf("entry-unloaded-syncable"),
                    )
                assertEquals(listOf(cleanLoadedLink), part.loaded)
                assertEquals(setOf(ENTRY_POD to "entry-unloaded-syncable"), part.deferredKeys)
            } finally {
                env.close()
            }
        }

    @Test
    fun `incoming sync converges via LWW HLC and M3 sanitized winning incoming clears local dirty`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedSyncFixtures(dao)

                val hlc1 = HlcTimestamp(1_700_000_001_000L, 0, "srv").encode()
                val hlc2 = HlcTimestamp(1_700_000_002_000L, 0, "srv").encode()
                val hlc3 = HlcTimestamp(1_700_000_003_000L, 0, "srv").encode()

                // Seed local dirty links at hlc1, then receive sanitized incoming at hlc2!
                dao.upsertFeedLink(
                    FeedLinkEntity(
                        feedAId = FEED_POD,
                        feedBId = FEED_YT,
                        status = LinkStatus.LINKED.wireValue,
                        origin = FeedLinkOrigin.MANUAL.wireValue,
                        staticVideoFeedId = FEED_YT,
                        createdAt = "2026-12-01T12:00:00Z",
                        updatedAt = "2026-12-01T12:00:00Z",
                        hlc = hlc1,
                        isLocalDirty = true,
                    )
                )
                dao.upsertEntryLink(
                    EntryLinkEntity(
                        entryAId = ENTRY_POD,
                        entryBId = ENTRY_YT,
                        status = LinkStatus.LINKED.wireValue,
                        origin = EntryLinkOrigin.MANUAL.wireValue,
                        confidence = 0.5,
                        createdAt = "2026-12-01T12:00:00Z",
                        updatedAt = "2026-12-01T12:00:00Z",
                        hlc = hlc1,
                        isLocalDirty = true,
                    )
                )

                // M3: Incoming wins at hlc2 with invalid staticVideoFeedId (sanitized to null) and
                // out-of-range confidence (1.5 clamped to 1.0) -> MUST clear isLocalDirty = false!
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            feedLinks =
                                listOf(
                                    SyncFeedLinkDto(
                                        feedAId = FEED_YT,
                                        feedBId = FEED_POD,
                                        status = LinkStatus.LINKED.wireValue,
                                        origin = FeedLinkOrigin.MANUAL.wireValue,
                                        staticVideoFeedId = "non-member-feed",
                                        createdAt = "2026-12-01T12:00:00Z",
                                        updatedAt = "2026-12-01T12:05:00Z",
                                        hlc = hlc2,
                                    )
                                ),
                            entryLinks =
                                listOf(
                                    SyncEntryLinkDto(
                                        entryAId = ENTRY_YT,
                                        entryBId = ENTRY_POD,
                                        status = LinkStatus.LINKED.wireValue,
                                        origin = EntryLinkOrigin.AUTO_MATCH.wireValue,
                                        confidence = 1.5,
                                        createdAt = "2026-12-01T12:00:00Z",
                                        updatedAt = "2026-12-01T12:05:00Z",
                                        hlc = hlc2,
                                    )
                                ),
                        ),
                )
                val mergedFeed = dao.getFeedLink(FEED_POD, FEED_YT)!!
                assertNull(mergedFeed.staticVideoFeedId)
                assertFalse(mergedFeed.isLocalDirty)
                val mergedEntry = dao.getEntryLink(ENTRY_POD, ENTRY_YT)!!
                assertEquals(1.0, mergedEntry.confidence)
                assertFalse(mergedEntry.isLocalDirty)

                // Incoming REJECTED at hlc3 wins; stale LINKED at hlc1 must NOT overwrite it.
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            entryLinks =
                                listOf(
                                    SyncEntryLinkDto(
                                        entryAId = ENTRY_POD,
                                        entryBId = ENTRY_YT,
                                        status = LinkStatus.REJECTED.wireValue,
                                        origin = EntryLinkOrigin.MANUAL.wireValue,
                                        createdAt = "2026-12-01T12:00:00Z",
                                        updatedAt = "2026-12-01T12:10:00Z",
                                        hlc = hlc3,
                                    )
                                ),
                        ),
                )
                assertEquals(
                    LinkStatus.REJECTED.wireValue,
                    dao.getEntryLink(ENTRY_POD, ENTRY_YT)?.status,
                )

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            entryLinks =
                                listOf(
                                    SyncEntryLinkDto(
                                        entryAId = ENTRY_POD,
                                        entryBId = ENTRY_YT,
                                        status = LinkStatus.LINKED.wireValue,
                                        origin = EntryLinkOrigin.MANUAL.wireValue,
                                        createdAt = "2026-12-01T12:00:00Z",
                                        updatedAt = "2026-12-01T12:00:00Z",
                                        hlc = hlc1,
                                    )
                                ),
                        ),
                )
                assertEquals(
                    LinkStatus.REJECTED.wireValue,
                    dao.getEntryLink(ENTRY_POD, ENTRY_YT)?.status,
                )
            }
        }

    @Test
    fun `M2 link-only page follows redirects, B6 synced consumed log prunes linked podcast from Up Next`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedSyncFixtures(dao)
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = ENTRY_DUP,
                        feedId = FEED_YT,
                        feedTitle = "Sync YouTube",
                        title = "Duplicate Video Copy",
                        url = "https://www.youtube.com/watch?v=dup12345678",
                        contentType = "video",
                        entryKind = "video",
                    ),
                    markDirty = false,
                )

                // Queue Podcast into Audio Up Next at an older HLC.
                managed.database.inWriteTx {
                    dao.enqueueAudioEntryInTx(ENTRY_POD, nodeId = "peer-a")
                }
                assertEquals(listOf(ENTRY_POD), dao.getAudioQueueEntryIds())

                // Page 1: Server merges ENTRY_DUP -> ENTRY_YT.
                val hlcMerge = HlcTimestamp(1_900_000_005_000L, 0, "srv").encode()
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = ENTRY_DUP,
                                        kind = "video",
                                        title = "Duplicate Video Copy",
                                        mergedIntoId = ENTRY_YT,
                                        hlc = hlcMerge,
                                    )
                                ),
                        ),
                )

                // Page 2 (M2 + B6): Link-only + consumed-log page (`entries = emptyList()`!)
                // referencing ENTRY_DUP <-> ENTRY_POD AND consuming ENTRY_YT!
                val hlcConsume = HlcTimestamp(1_900_000_010_000L, 0, "srv").encode()
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            entryLinks =
                                listOf(
                                    SyncEntryLinkDto(
                                        entryAId = ENTRY_POD,
                                        entryBId = ENTRY_DUP,
                                        status = LinkStatus.LINKED.wireValue,
                                        origin = EntryLinkOrigin.MANUAL.wireValue,
                                        createdAt = "2026-12-01T12:00:00Z",
                                        updatedAt = "2026-12-01T12:10:00Z",
                                        hlc = hlcConsume,
                                    )
                                ),
                            consumptionLog =
                                listOf(
                                    SyncConsumptionLogDto(
                                        id = "log-yt-consumed",
                                        entryId = ENTRY_YT,
                                        ts = "2026-12-01T12:10:00Z",
                                        status = "consumed",
                                        createdAt = "2026-12-01T12:10:00Z",
                                        hlc = hlcConsume,
                                    )
                                ),
                        ),
                )

                // M2: Link redirected cleanly from ENTRY_DUP to ENTRY_YT!
                assertNull(dao.getEntryLink(ENTRY_POD, ENTRY_DUP))
                val redirected = dao.getEntryLink(ENTRY_POD, ENTRY_YT)
                assertNotNull(redirected)
                assertEquals(LinkStatus.LINKED.wireValue, redirected!!.status)
                // B6: Synced consumed log on YT pruned linked Podcast from Audio Up Next!
                assertTrue(dao.getAudioQueueEntryIds().isEmpty())
            }
        }

    private suspend fun seedSyncFixtures(dao: RocheDao) {
        dao.upsertFeed(
            FeedRow(
                id = FEED_POD,
                title = "Sync Podcast",
                url = "https://sync-pod.example.com/feed.xml",
                feedType = "podcast",
            ),
            markDirty = false,
        )
        dao.upsertFeed(
            FeedRow(
                id = FEED_YT,
                title = "Sync YouTube",
                url = "https://www.youtube.com/feeds/videos.xml?channel_id=UC_SYNC",
                feedType = "youtube",
            ),
            markDirty = false,
        )
        dao.upsertItem(
            testSimulcastItemRow(
                id = ENTRY_POD,
                feedId = FEED_POD,
                feedTitle = "Sync Podcast",
                title = "Sync Episode",
                url = "https://sync-pod.example.com/ep-1",
                audioUrl = "https://cdn.sync-pod.example.com/ep-1.mp3",
                contentType = "audio",
                entryKind = "podcast_episode",
                publishedAt = "2026-12-01T10:00:00Z",
            ),
            markDirty = false,
        )
        dao.upsertItem(
            testSimulcastItemRow(
                id = ENTRY_YT,
                feedId = FEED_YT,
                feedTitle = "Sync YouTube",
                title = "Sync Video",
                url = "https://www.youtube.com/watch?v=abc12345678",
                contentType = "video",
                entryKind = "video",
                publishedAt = "2026-12-01T10:05:00Z",
            ),
            markDirty = false,
        )
    }

    private companion object {
        const val FEED_POD = "feed-a-pod"
        const val FEED_YT = "feed-b-yt"
        const val ENTRY_POD = "entry-a-pod"
        const val ENTRY_YT = "entry-b-yt"
        const val ENTRY_DUP = "entry-c-dup"
        const val ENTRY_LOCAL_PDF = "entry-d-local-pdf"
    }
}
