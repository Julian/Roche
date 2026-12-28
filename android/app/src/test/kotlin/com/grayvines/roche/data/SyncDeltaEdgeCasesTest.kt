package com.grayvines.roche.data

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.data.boards.LocalBoardPoller
import com.grayvines.roche.data.boards.createOrReactivateBoardInTx
import com.grayvines.roche.data.boards.updateBoardConfigInTx
import com.grayvines.roche.data.feeds.LocalFeedPoller
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.updateFeedThumbnailIfMissingInTx
import com.grayvines.roche.data.local.updateFeedTitleGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertTags
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PublicWebFetcher
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.sync.FLAG_POLL_ONLY_DIRTY_SOURCES
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.SyncDelta
import com.grayvines.roche.model.BoardAdapterType
import com.grayvines.roche.model.BoardOrderMode
import com.grayvines.roche.model.ConsumptionStatus
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SyncDeltaEdgeCasesTest {
    @TempDir lateinit var tempDir: File

    @Test
    internal fun `outbound tag diary log and ranking on clean entries count as updates not entries`() =
        runTest {
            val env = TestRocheEnv(tempDir, "delta_outbound_clean_refs.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://blog.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                seedCleanEntries(dao, feedId, feedUrl, count = 3)
                dao.upsertTags(listOf(TagRow(id = deterministicTagId("systems"), name = "systems")))
                dao.upsertEntry(
                    EntryEntity(
                        id = "book-1",
                        kind = "book",
                        title = "Designing Data-Intensive Applications",
                        createdAt = "2026-06-01T00:00:00Z",
                        updatedAt = "2026-06-01T00:00:00Z",
                        hlc = "001780000000000-0000-server",
                        isLocalDirty = false,
                    )
                )
                env.settings.update {
                    it.copy(
                        serverUrl = "https://100.64.0.12:8080",
                        bearerToken = "tok-out",
                        lastPeerSyncCursor = "10",
                    )
                }
                var seq = 10L
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = emptyAckSyncTransport { ++seq },
                        networkTierProvider = { NetworkTier.OFFLINE },
                    )

                // 1. Tagging a clean entry with an existing clean tag bundles both for FK but
                // reports 1 update, 0 entries
                repo.inbox.toggleTagOnItem("clean-1", "systems")
                assertEquals(
                    SyncDelta(entryCount = 0, otherUpdateCount = 1),
                    repo.sync.syncWithServerDelta().getOrThrow(),
                )

                // 2. Logging consumption on a clean catalog book bundles book-1 for FK but reports
                // 1 update, 0 entries
                repo.catalog.logExistingEntry(
                    entryId = "book-1",
                    status = ConsumptionStatus.CONSUMED,
                    notes = "Great read",
                )
                assertEquals(
                    SyncDelta(entryCount = 0, otherUpdateCount = 1),
                    repo.sync.syncWithServerDelta().getOrThrow(),
                )

                // 3. Ranking 2 clean entries reports 1 update, 0 entries
                repo.catalog.recordComparison(
                    ordering = listOf(listOf("clean-1"), listOf("book-1")),
                    scopeCollectionId = null,
                )
                assertEquals(
                    SyncDelta(entryCount = 0, otherUpdateCount = 1),
                    repo.sync.syncWithServerDelta().getOrThrow(),
                )

                // 4. Starring an inbox entry updates its interactionUpdatedAt state, reporting 1
                // entry without double-counting the STARRED membership
                repo.inbox.toggleStar("clean-3")
                assertEquals(
                    SyncDelta(entryCount = 1, otherUpdateCount = 0),
                    repo.sync.syncWithServerDelta().getOrThrow(),
                )
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `outbound feed and snapshotless board edits report updates even with omit_unchanged_echo`() =
        runTest {
            val env = TestRocheEnv(tempDir, "delta_outbound_sources.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://blog.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                seedCleanEntries(dao, feedId, feedUrl, count = 1)
                env.settings.update {
                    it.copy(
                        serverUrl = "https://100.64.0.12:8080",
                        bearerToken = "tok-src",
                        lastPeerSyncCursor = "15",
                    )
                }
                var seq = 15L
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = emptyAckSyncTransport { ++seq },
                        networkTierProvider = { NetworkTier.OFFLINE },
                    )

                // 1. Renaming a feed locally with omit_unchanged_echo (server returns empty delta)
                dao.updateFeedTitleGraph(feedId = feedId, cleanTitle = "My Renamed Feed")
                assertEquals(
                    SyncDelta(entryCount = 0, otherUpdateCount = 1),
                    repo.sync.syncWithServerDelta().getOrThrow(),
                )

                // 2. Creating a snapshotless board locally with omit_unchanged_echo
                dao.createOrReactivateBoardInTx(
                    adapterType = BoardAdapterType.HACKER_NEWS,
                    sourceKey = "top",
                    sourceUrl = "https://news.ycombinator.com/",
                    sourceConfigJson = """{"section":"top"}""",
                    title = "Hacker News",
                    defaultTitle = "Hacker News",
                    orderMode = BoardOrderMode.RANKED.wireValue,
                    pollInterval = 30,
                )
                assertEquals(
                    SyncDelta(entryCount = 0, otherUpdateCount = 1),
                    repo.sync.syncWithServerDelta().getOrThrow(),
                )
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `suppressed tombstones redirect stubs and seq-0 resync of unchanged rows report only real changes`() =
        runTest {
            val env = TestRocheEnv(tempDir, "delta_resync_and_suppressed.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://blog.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                seedCleanEntries(dao, feedId, feedUrl, count = 2)
                val highHlc =
                    (System.currentTimeMillis() + 60_000L).toString().padStart(15, '0') +
                        "-0000-android"
                dao.upsertTombstone(
                    TombstoneEntity(
                        entityType = TOMBSTONE_ENTITY_ITEM,
                        naturalKey = itemNaturalKey(feedUrl, "https://blog.example.com/tombstoned"),
                        deletedAt = "2026-06-01T12:00:00Z",
                        hlc = highHlc,
                        isLocalDirty = false,
                    )
                )
                env.settings.update {
                    it.copy(
                        serverUrl = "https://100.64.0.12:8080",
                        bearerToken = "tok-resync",
                        lastPeerSyncCursor = "50",
                    )
                }

                // Server forces reset_required -> re-streams 2 unchanged entries + 1 suppressed
                // entry
                // + 1 redirect stub + 1 genuinely new entry => only the 1 new entry is counted!
                var calls = 0
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = buildResetResyncEdgeCaseTransport(feedId, feedUrl) { ++calls },
                        networkTierProvider = { NetworkTier.OFFLINE },
                    )

                val delta = repo.sync.syncWithServerDelta().getOrThrow()
                assertEquals(SyncDelta(entryCount = 1, otherUpdateCount = 0), delta)
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `cross-page remap deduplicates membership and trackDelta false skips accumulation`() =
        runTest {
            val env = TestRocheEnv(tempDir, "delta_cross_page_remap.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://blog.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                seedCleanEntries(dao, feedId, feedUrl, count = 1)
                env.settings.update {
                    it.copy(
                        serverUrl = "https://100.64.0.12:8080",
                        bearerToken = "tok-remap",
                        lastPeerSyncCursor = "20",
                    )
                }

                // Page 1 updates "clean-1" and persists redirect stub "server-dup-1" -> "clean-1";
                // Page 2 attaches STARRED membership referencing "server-dup-1".
                // Page 2 resolves "server-dup-1" -> "clean-1" via MergeRedirectIndex, writes the
                // STARRED membership on "clean-1", and deduplicates against Page 1's entryIds.
                val transport = buildCrossPageRemapTransport(feedId)
                val coordinator =
                    PeerSyncCoordinator(
                        dao = dao,
                        serverApi = RocheServerApi(vpnCheck = { true }, transport = transport),
                        writeLock = env.database.writeLock,
                        networkTier = NetworkTier.OFFLINE,
                        catalogStore = env.repository.catalog,
                        onSyncCursorUpdated = { cursor ->
                            env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                        },
                    )
                val trackedResult =
                    coordinator.syncAndCooperativePoll(
                        currentSettings = env.settings.settings.first(),
                        includeCooperativePoll = false,
                        trackDelta = true,
                    )
                assertEquals(SyncDelta(entryCount = 1, otherUpdateCount = 0), trackedResult?.delta)
                assertTrue(
                    dao.getMembershipsByEntryIds(listOf("clean-1")).any {
                        it.collectionId == STARRED_COLLECTION_ID
                    }
                )

                // Verify trackDelta = false returns SyncDelta.Empty even when records arrive
                val untrackedResult =
                    PeerSyncCoordinator(
                            dao = dao,
                            serverApi =
                                RocheServerApi(
                                    vpnCheck = { true },
                                    transport =
                                        singleNewArticleTransport(
                                            feedId = feedId,
                                            entryId = "untracked-new",
                                            seq = 25L,
                                        ),
                                ),
                            writeLock = env.database.writeLock,
                            networkTier = NetworkTier.OFFLINE,
                            catalogStore = env.repository.catalog,
                        )
                        .syncAndCooperativePoll(
                            currentSettings = env.settings.settings.first(),
                            includeCooperativePoll = false,
                            trackDelta = false,
                        )
                assertEquals(SyncDelta.Empty, untrackedResult?.delta)
                assertEquals("Untracked New", dao.getEntryById("untracked-new")?.title)
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `cooperative poll post-poll push ignores poll-only feed telemetry and counts rescued items`() =
        runTest {
            val env = TestRocheEnv(tempDir, "delta_coop_poll.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://blog.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                // Seed a due feed (lastPolled in past) whose RSS returns no new items vs 1 new item
                dao.upsertFeed(
                    FeedRow(
                        id = feedId,
                        title = "Coop Blog",
                        url = feedUrl,
                        siteUrl = "https://blog.example.com",
                        feedType = "rss",
                        lastPolled = "2020-01-01T00:00:00Z",
                        isLocalDirty = false,
                    ),
                    hlcOverride = "001780000000000-0000-server",
                )
                env.settings.update {
                    it.copy(
                        serverUrl = "https://100.64.0.12:8080",
                        bearerToken = "tok-coop",
                        lastPeerSyncCursor = "30",
                    )
                }

                var seq = 30L
                val emptyFeedTransport = HttpTransport { req ->
                    when {
                        req.method == "POST" && req.url.endsWith("/api/v1/sync/peer") -> {
                            seq += 1L
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"00178000000${seq}000-0000-server","sync_timestamp":"2026-06-01T12:00:00Z","active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}""",
                            )
                        }
                        req.method == "GET" && req.url == feedUrl -> {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Coop Blog</title><link>https://blog.example.com</link></channel></rss>""",
                            )
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "{}")
                        }
                    }
                }
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = emptyFeedTransport,
                        networkTierProvider = tailnetNetworkTierProvider { NetworkTier.WIFI },
                    )

                // Cooperative poll ran and pushed feed lastPolledAt telemetry, 0 new items -> empty
                // delta
                assertEquals(SyncDelta.Empty, repo.sync.syncWithServerDelta().getOrThrow())

                // Also verify board-only poll failure isn't counted when board snapshot is null
                val boardId = deterministicBoardId("hacker_news", "best")
                dao.upsertBoard(
                    BoardEntity(
                        id = boardId,
                        adapterType = "hacker_news",
                        sourceKey = "best",
                        sourceUrl = "https://news.ycombinator.com/best",
                        sourceConfigJson = """{"section":"best"}""",
                        title = "Hacker News · Best",
                        createdAt = "2026-06-01T10:00:00Z",
                        updatedAt = "2026-06-01T10:00:00Z",
                        lastPolledAt = "2020-01-01T00:00:00Z",
                        hlc = "001780000000000-0000-server",
                        isLocalDirty = false,
                    )
                )
                assertEquals(SyncDelta.Empty, repo.sync.syncWithServerDelta().getOrThrow())
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `offline poll telemetry stays silent on later sync while feed entry-only and config edits count`() =
        runTest {
            val env = TestRocheEnv(tempDir, "delta_offline_poll_telemetry.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://blog.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                val boardId = deterministicBoardId("hacker_news", "top")
                dao.upsertFeed(
                    FeedRow(
                        id = feedId,
                        title = "Offline Blog",
                        url = feedUrl,
                        siteUrl = "https://blog.example.com",
                        feedType = "rss",
                        lastPolled = "2020-01-01T00:00:00Z",
                        isLocalDirty = false,
                    ),
                    hlcOverride = "001780000000000-0000-server",
                )
                val board =
                    BoardEntity(
                        id = boardId,
                        adapterType = "hacker_news",
                        sourceKey = "top",
                        sourceUrl = "https://news.ycombinator.com/",
                        sourceConfigJson = """{"section":"top"}""",
                        title = "Hacker News",
                        createdAt = "2026-06-01T10:00:00Z",
                        updatedAt = "2026-06-01T10:00:00Z",
                        lastPolledAt = "2020-01-01T00:00:00Z",
                        hlc = "001780000000000-0000-server",
                        isLocalDirty = false,
                    )
                dao.upsertBoard(board)
                env.settings.update {
                    it.copy(
                        serverUrl = "https://100.64.0.12:8080",
                        bearerToken = "tok-offline-poll",
                        lastPeerSyncCursor = "40",
                    )
                }

                val offlineWebFetcher =
                    PublicWebFetcher(
                        HttpTransport { req ->
                            if (req.url == feedUrl) {
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Offline Blog</title><link>https://blog.example.com</link></channel></rss>""",
                                )
                            } else {
                                HttpResponse(statusCode = 500, body = "err")
                            }
                        }
                    )

                // 1. Offline feed poll (0 new items) + offline board poll failure
                LocalFeedPoller.pollFeed(
                    dao = dao,
                    publicWebFetcher = offlineWebFetcher,
                    feed = dao.getFeedById(feedId)!!,
                    localPeerId = "android-test",
                    writeLock = env.database.writeLock,
                )
                LocalBoardPoller.pollBoard(
                    dao = dao,
                    publicWebFetcher = offlineWebFetcher,
                    board = board,
                    localPeerId = "android-test",
                    writeLock = env.database.writeLock,
                )
                assertNotNull(dao.getLocalSyncFlag(FLAG_POLL_ONLY_DIRTY_SOURCES))

                var seq = 40L
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = emptyAckSyncTransport { ++seq },
                        networkTierProvider = { NetworkTier.OFFLINE },
                    )

                // Non-post-poll manual sync suppresses offline poll-only telemetry & clears flag
                assertEquals(SyncDelta.Empty, repo.sync.syncWithServerDelta().getOrThrow())
                assertNull(dao.getLocalSyncFlag(FLAG_POLL_ONLY_DIRTY_SOURCES))

                // 2. Feed Entry-only edit (thumbnail only; feed_sources.isLocalDirty stays false)
                assertTrue(
                    dao.updateFeedThumbnailIfMissingInTx(
                        feedId = feedId,
                        thumbnailUrl = "https://blog.example.com/icon.png",
                        nowIso = "2026-06-02T00:00:00Z",
                    )
                )
                assertEquals(
                    SyncDelta(entryCount = 0, otherUpdateCount = 1),
                    repo.sync.syncWithServerDelta().getOrThrow(),
                )

                // 3. Offline poll followed by real config edits on feed and board counts both
                LocalFeedPoller.pollFeed(
                    dao = dao,
                    publicWebFetcher = offlineWebFetcher,
                    feed = dao.getFeedById(feedId)!!,
                    localPeerId = "android-test",
                    writeLock = env.database.writeLock,
                )
                LocalBoardPoller.pollBoard(
                    dao = dao,
                    publicWebFetcher = offlineWebFetcher,
                    board = dao.getBoardById(boardId)!!,
                    localPeerId = "android-test",
                    writeLock = env.database.writeLock,
                )
                dao.updateFeedTitleGraph(feedId = feedId, cleanTitle = "Renamed Offline Blog")
                dao.updateBoardConfigInTx(boardId = boardId, title = "HN Top")
                assertEquals(
                    SyncDelta(entryCount = 0, otherUpdateCount = 2),
                    repo.sync.syncWithServerDelta().getOrThrow(),
                )
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `pull HLC-only bumps on existing memberships and entry links report empty delta`() =
        runTest {
            val env = TestRocheEnv(tempDir, "delta_hlc_only_edges.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://blog.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                seedCleanEntries(dao, feedId, feedUrl, count = 2)
                val baseHlc = "001780000000000-0000-server"
                dao.upsertCollectionEntries(
                    listOf(
                        CollectionEntryEntity(
                            collectionId = STARRED_COLLECTION_ID,
                            entryId = "clean-1",
                            position = 1.0,
                            addedAt = "2026-06-01T01:00:00Z",
                            hlc = baseHlc,
                            isLocalDirty = false,
                        )
                    )
                )
                dao.upsertEntryLinks(
                    listOf(
                        EntryLinkEntity(
                            entryAId = "clean-1",
                            entryBId = "clean-2",
                            status = "linked",
                            origin = "manual",
                            confidence = 1.0,
                            createdAt = "2026-06-01T01:00:00Z",
                            updatedAt = "2026-06-01T01:00:00Z",
                            hlc = baseHlc,
                            isLocalDirty = false,
                        )
                    )
                )
                env.settings.update {
                    it.copy(
                        serverUrl = "https://100.64.0.12:8080",
                        bearerToken = "tok-edges",
                        lastPeerSyncCursor = "60",
                    )
                }
                val higherHlc =
                    (System.currentTimeMillis() + 5_000L).toString().padStart(15, '0') +
                        "-0000-server"
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport =
                            HttpTransport { req ->
                                if (
                                    req.method != "POST" || !req.url.endsWith("/api/v1/sync/peer")
                                ) {
                                    HttpResponse(statusCode = 404, body = "{}")
                                } else {
                                    HttpResponse(
                                        statusCode = 200,
                                        body =
                                            """{"server_peer_id":"server","sync_seq":61,"server_hlc":"$higherHlc","sync_timestamp":"2026-06-01T12:00:00Z","active_peers":[],""" +
                                                """"entries":[],""" +
                                                """"collection_entries":[{"collection_id":"$STARRED_COLLECTION_ID","entry_id":"clean-1","position":1.0,"added_at":"2026-06-01T01:00:00Z","hlc":"$higherHlc"}],""" +
                                                """"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[],""" +
                                                """"entry_links":[{"entry_a_id":"clean-1","entry_b_id":"clean-2","status":"linked","origin":"manual","confidence":1.0,"created_at":"2026-06-01T01:00:00Z","updated_at":"2026-06-01T12:00:00Z","hlc":"$higherHlc"}]}""",
                                    )
                                }
                            },
                        networkTierProvider = { NetworkTier.OFFLINE },
                    )
                assertEquals(SyncDelta.Empty, repo.sync.syncWithServerDelta().getOrThrow())
            } finally {
                env.close()
            }
        }
}

private suspend fun seedCleanEntries(
    dao: RocheDao,
    feedId: String,
    feedUrl: String,
    count: Int,
) {
    dao.upsertFeed(
        FeedRow(
            id = feedId,
            title = "Systems Blog",
            url = feedUrl,
            siteUrl = "https://blog.example.com",
            feedType = "rss",
            lastPolled = "2099-01-01T10:00:00Z",
            isLocalDirty = false,
        ),
        hlcOverride = "001780000000000-0000-server",
    )
    for (idx in 1..count) {
        dao.upsertItem(
            InboxItemRow(
                id = "clean-$idx",
                feedId = feedId,
                feedUrl = feedUrl,
                feedTitle = "Systems Blog",
                title = "Clean Post $idx",
                url = "https://blog.example.com/clean-$idx",
                author = null,
                summary = "Summary $idx",
                contentText = null,
                contentHtml = null,
                contentType = "article",
                status = "unread",
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2026-06-01T0$idx:00:00Z",
                createdAt = "2026-06-01T0$idx:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = null,
            ),
            markDirty = false,
            hlcOverride = "001780000000000-0000-server",
        )
    }
}

private fun emptyAckSyncTransport(nextSeq: () -> Long): HttpTransport = HttpTransport { request ->
    if (request.method != "POST" || !request.url.endsWith("/api/v1/sync/peer")) {
        HttpResponse(statusCode = 404, body = "{}")
    } else {
        val seq = nextSeq()
        HttpResponse(
            statusCode = 200,
            body =
                """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"00178000000${seq}000-0000-server","sync_timestamp":"2026-06-01T12:00:00Z","active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}""",
        )
    }
}

private fun buildResetResyncEdgeCaseTransport(
    feedId: String,
    feedUrl: String,
    nextCall: () -> Int,
): HttpTransport {
    val olderHlc = "001780000000000-0000-server"
    val newerHlc =
        (System.currentTimeMillis() + 5_000L).toString().padStart(15, '0') + "-0000-server"
    return HttpTransport { request ->
        if (request.method != "POST" || !request.url.endsWith("/api/v1/sync/peer")) {
            HttpResponse(statusCode = 404, body = "{}")
        } else {
            val call = nextCall()
            val body =
                if (call == 1) {
                    """{"server_peer_id":"server","sync_seq":51,"server_hlc":"$newerHlc","sync_timestamp":"2026-06-01T12:00:00Z","reset_required":true,"reset_reason":"cursor_pruned","active_peers":[],"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""
                } else {
                    """{"server_peer_id":"server","sync_seq":51,"server_hlc":"$newerHlc","sync_timestamp":"2026-06-01T12:00:00Z","active_peers":[],""" +
                        """"entries":[{"id":"$feedId","kind":"feed","title":"Systems Blog","url":"https://blog.example.com","hlc":"$olderHlc","feed_source":{"feed_url":"$feedUrl","source_type":"rss","feed_title":"Systems Blog","poll_interval":30,"is_active":true,"last_polled_at":"2099-01-01T10:00:00Z","hlc":"$olderHlc"}},""" +
                        """{"id":"clean-1","kind":"article","title":"Clean Post 1","url":"https://blog.example.com/clean-1","summary":"Summary 1","published_at":"2026-06-01T01:00:00Z","created_at":"2026-06-01T01:00:00Z","hlc":"$olderHlc","content":{"content_type":"article"},"state":{"inbox_state":"unread","progress":0.0,"hlc":"$olderHlc"}},""" +
                        """{"id":"clean-2","kind":"article","title":"Clean Post 2","url":"https://blog.example.com/clean-2","summary":"Summary 2","published_at":"2026-06-01T02:00:00Z","created_at":"2026-06-01T02:00:00Z","hlc":"$olderHlc","content":{"content_type":"article"},"state":{"inbox_state":"unread","progress":0.0,"hlc":"$olderHlc"}},""" +
                        """{"id":"suppressed-1","kind":"article","title":"Suppressed","url":"https://blog.example.com/tombstoned","created_at":"2026-06-01T03:00:00Z","hlc":"$olderHlc","content":{"content_type":"article"},"state":{"inbox_state":"unread","hlc":"$olderHlc"}},""" +
                        """{"id":"stub-dup","kind":"article","title":"Dup Stub","url":"https://blog.example.com/dup","merged_into_id":"clean-1","created_at":"2026-06-01T03:00:00Z","hlc":"$olderHlc"},""" +
                        """{"id":"brand-new","kind":"article","title":"Brand New","url":"https://blog.example.com/brand-new","created_at":"2026-06-01T12:00:00Z","hlc":"$newerHlc","content":{"content_type":"article"},"state":{"inbox_state":"unread","hlc":"$newerHlc"}}],""" +
                        """"collection_entries":[{"collection_id":"$feedId","entry_id":"clean-1","added_at":"2026-06-01T01:00:00Z","hlc":"$olderHlc"},{"collection_id":"$feedId","entry_id":"clean-2","added_at":"2026-06-01T02:00:00Z","hlc":"$olderHlc"},{"collection_id":"$feedId","entry_id":"suppressed-1","added_at":"2026-06-01T03:00:00Z","hlc":"$olderHlc"},{"collection_id":"$feedId","entry_id":"brand-new","added_at":"2026-06-01T12:00:00Z","hlc":"$newerHlc"}],""" +
                        """"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""
                }
            HttpResponse(statusCode = 200, body = body)
        }
    }
}

private fun buildCrossPageRemapTransport(feedId: String): HttpTransport {
    val newerHlc =
        (System.currentTimeMillis() + 5_000L).toString().padStart(15, '0') + "-0000-server"
    return HttpTransport { request ->
        if (request.method != "POST" || !request.url.endsWith("/api/v1/sync/peer")) {
            HttpResponse(statusCode = 404, body = "{}")
        } else {
            val isPage1 = request.body.orEmpty().contains(""""since_seq":20""")
            val body =
                if (isPage1) {
                    """{"server_peer_id":"server","sync_seq":21,"server_hlc":"$newerHlc","sync_timestamp":"2026-06-01T12:00:00Z","has_more":true,"active_peers":[],""" +
                        """"entries":[{"id":"clean-1","kind":"article","title":"Updated Clean Post 1","url":"https://blog.example.com/clean-1","created_at":"2026-06-01T01:00:00Z","hlc":"$newerHlc","content":{"content_type":"article"},"state":{"inbox_state":"unread","hlc":"$newerHlc"}},""" +
                        """{"id":"server-dup-1","kind":"article","title":"Dup Stub","url":"https://blog.example.com/dup-1","merged_into_id":"clean-1","created_at":"2026-06-01T01:00:00Z","hlc":"$newerHlc"}],""" +
                        """"collection_entries":[{"collection_id":"$feedId","entry_id":"clean-1","added_at":"2026-06-01T01:00:00Z","hlc":"$newerHlc"}],""" +
                        """"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""
                } else {
                    """{"server_peer_id":"server","sync_seq":22,"server_hlc":"$newerHlc","sync_timestamp":"2026-06-01T12:01:00Z","has_more":false,"active_peers":[],""" +
                        """"entries":[],"collection_entries":[{"collection_id":"$STARRED_COLLECTION_ID","entry_id":"server-dup-1","added_at":"2026-06-01T12:01:00Z","hlc":"$newerHlc"}],""" +
                        """"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""
                }
            HttpResponse(statusCode = 200, body = body)
        }
    }
}

private fun singleNewArticleTransport(
    feedId: String,
    entryId: String,
    seq: Long,
): HttpTransport {
    val newerHlc =
        (System.currentTimeMillis() + 8_000L).toString().padStart(15, '0') + "-0000-server"
    return HttpTransport { request ->
        if (request.method != "POST" || !request.url.endsWith("/api/v1/sync/peer")) {
            HttpResponse(statusCode = 404, body = "{}")
        } else {
            HttpResponse(
                statusCode = 200,
                body =
                    """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$newerHlc","sync_timestamp":"2026-06-01T12:05:00Z","active_peers":[],""" +
                        """"entries":[{"id":"$entryId","kind":"article","title":"Untracked New","url":"https://blog.example.com/$entryId","created_at":"2026-06-01T12:05:00Z","hlc":"$newerHlc","content":{"content_type":"article"},"state":{"inbox_state":"unread","hlc":"$newerHlc"}}],""" +
                        """"collection_entries":[{"collection_id":"$feedId","entry_id":"$entryId","added_at":"2026-06-01T12:05:00Z","hlc":"$newerHlc"}],""" +
                        """"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}""",
            )
        }
    }
}
