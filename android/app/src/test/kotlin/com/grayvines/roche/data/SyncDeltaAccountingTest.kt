package com.grayvines.roche.data

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.deterministicBoardId
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.data.local.BoardEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.sync.SyncDelta
import com.grayvines.roche.data.sync.SyncDeltaAccumulator
import com.grayvines.roche.data.sync.SyncPullAppliedChanges
import com.grayvines.roche.data.sync.TrackedOutgoingSyncBatch
import com.grayvines.roche.ui.settings.formatPairingSyncSuffix
import com.grayvines.roche.ui.shell.SYNC_UP_TO_DATE_MESSAGE
import com.grayvines.roche.ui.shell.SyncErrorPolicy
import com.grayvines.roche.ui.shell.formatServerSyncSuccessMessage
import com.grayvines.roche.ui.shell.formatSyncFallbackBanner
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SyncDeltaAccountingTest {
    @TempDir lateinit var tempDir: File

    @Test
    internal fun `incremental sync reports only delta entries and ignores poll-only feed telemetry`() =
        runTest {
            val env = TestRocheEnv(tempDir, "delta_feed_telemetry.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://blog.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                seedCleanFeedWithExistingEntries(dao, feedId, feedUrl, count = 5)
                env.settings.update {
                    it.copy(
                        serverUrl = "https://100.64.0.12:8080",
                        bearerToken = "tok-delta",
                        lastPeerSyncCursor = "10",
                    )
                }

                var phase = 1
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = buildFeedTelemetryAndDeltaTransport(feedId, feedUrl) { phase },
                        networkTierProvider = tailnetNetworkTierProvider { NetworkTier.WIFI },
                    )

                // Phase 1: server sends poll-telemetry-only feed bump (0 new items)
                val pollOnlyOutcome = repo.sync.syncWithLocalFallback().getOrThrow()
                assertEquals(SyncFallbackOutcome.SyncedWithServer(SyncDelta.Empty), pollOnlyOutcome)
                assertEquals(5, dao.countItems())

                // Phase 2: server sends 2 new entries + their feed memberships + feed poll bump
                phase = 2
                val twoEntriesOutcome = repo.sync.syncWithLocalFallback().getOrThrow()
                assertEquals(
                    SyncFallbackOutcome.SyncedWithServer(
                        SyncDelta(entryCount = 2, otherUpdateCount = 0)
                    ),
                    twoEntriesOutcome,
                )
                assertEquals(7, dao.countItems())

                // Phase 3: server sends feed title rename (no new entries) -> 1 non-entry update
                phase = 3
                val feedEditOutcome = repo.sync.syncWithLocalFallback().getOrThrow()
                assertEquals(
                    SyncFallbackOutcome.SyncedWithServer(
                        SyncDelta(entryCount = 0, otherUpdateCount = 1)
                    ),
                    feedEditOutcome,
                )
                assertEquals("Renamed Systems Blog", dao.getFeedById(feedId)?.title)

                // Phase 4: server sends 1 star membership + 1 deletion of existing item -> 2
                // updates
                phase = 4
                val nonEntryOutcome = repo.sync.syncWithLocalFallback().getOrThrow()
                assertEquals(
                    SyncFallbackOutcome.SyncedWithServer(
                        SyncDelta(entryCount = 0, otherUpdateCount = 2)
                    ),
                    nonEntryOutcome,
                )
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `board poll-only update reports empty delta while fresh snapshot reports update`() =
        runTest {
            val env = TestRocheEnv(tempDir, "delta_boards.preferences_pb")
            try {
                val dao = env.database.dao()
                val boardId = deterministicBoardId("hacker_news", "top")
                dao.upsertBoard(
                    BoardEntity(
                        id = boardId,
                        adapterType = "hacker_news",
                        sourceKey = "top",
                        sourceUrl = "https://news.ycombinator.com/",
                        sourceConfigJson = """{"section":"top"}""",
                        title = "Hacker News",
                        createdAt = "2026-06-01T10:00:00Z",
                        updatedAt = "2026-06-01T10:00:00Z",
                        lastPolledAt = "2026-06-01T10:00:00Z",
                        lastPolledBy = "server",
                        snapshotFetchedAt = "2026-06-01T10:00:00Z",
                        snapshotHlc = "001780000001000-0000-server",
                        hlc = "001780000001000-0000-server",
                        isLocalDirty = false,
                    )
                )
                env.settings.update {
                    it.copy(
                        serverUrl = "https://100.64.0.12:8080",
                        bearerToken = "tok-board",
                        lastPeerSyncCursor = "20",
                    )
                }

                var phase = 1
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = buildBoardTelemetryAndSnapshotTransport(boardId) { phase },
                        networkTierProvider = { NetworkTier.OFFLINE },
                    )

                // Phase 1: poll timestamp changed with no new snapshot -> empty delta
                val pollOnly = repo.sync.syncWithServerDelta().getOrThrow()
                assertEquals(SyncDelta.Empty, pollOnly)

                // Phase 2: fresh snapshot items arrived -> 1 update
                phase = 2
                val withSnapshot = repo.sync.syncWithServerDelta().getOrThrow()
                assertEquals(SyncDelta(entryCount = 0, otherUpdateCount = 1), withSnapshot)
            } finally {
                env.close()
            }
        }

    @Test
    internal fun `accumulator deduplicates uploads with applied pulls skips clean context refs and counts pruned memberships`() {
        val acc = SyncDeltaAccumulator()
        acc.recordAcceptedUpload(
            TrackedOutgoingSyncBatch(
                request =
                    PeerSyncRequestDto(
                        peerId = "android-1",
                        sinceSeq = 10L,
                        entries =
                            listOf(
                                SyncEntryRecordDto(id = "e-dirty", kind = "article", title = "Up"),
                                SyncEntryRecordDto(
                                    id = "e-clean-ctx",
                                    kind = "article",
                                    title = "Clean",
                                ),
                            ),
                        collectionEntries =
                            listOf(
                                SyncCollectionEntryDto(
                                    collectionId = STARRED_COLLECTION_ID,
                                    entryId = "e-dirty",
                                    addedAt = "2026-06-01T12:00:00Z",
                                ),
                                SyncCollectionEntryDto(
                                    collectionId = STARRED_COLLECTION_ID,
                                    entryId = "e-clean-ctx",
                                    addedAt = "2026-06-01T12:00:00Z",
                                ),
                            ),
                    ),
                sentEntryHlcById = mapOf("e-dirty" to "001780000001000-0000-android"),
                sentMembershipHlcByKey =
                    mapOf(
                        Pair(STARRED_COLLECTION_ID, "e-dirty") to "001780000001000-0000-android",
                        Pair(STARRED_COLLECTION_ID, "e-clean-ctx") to
                            "001780000001000-0000-android",
                    ),
                isInitialFullSync = false,
            )
        )
        val pulled =
            SyncPullAppliedChanges().apply {
                recordEntry("e-dirty")
                recordEntry("e-pulled-new")
                recordMembership(STARRED_COLLECTION_ID, "e-pulled-new")
                recordDeletion(TOMBSTONE_ENTITY_ITEM, "e-gone")
            }
        acc.mergeAppliedPull(pulled)
        acc.recordPrunedMemberships(listOf("list-1" to "e-pruned"))

        val snap = acc.snapshot()
        assertEquals(2, snap.entryCount)
        assertEquals(3, snap.otherUpdateCount)
        assertTrue(snap.hasChanges)
    }

    @Test
    internal fun `sync banners and pairing suffixes format delta counts with proper singular plural zero and failure states`() {
        assertEquals(SYNC_UP_TO_DATE_MESSAGE, formatServerSyncSuccessMessage(SyncDelta.Empty))
        assertEquals("Synced 1 entry", formatServerSyncSuccessMessage(SyncDelta(entryCount = 1)))
        assertEquals(
            "Synced 1,250 entries",
            formatServerSyncSuccessMessage(SyncDelta(entryCount = 1_250, otherUpdateCount = 9)),
        )
        assertEquals(
            "Synced 1 update",
            formatServerSyncSuccessMessage(SyncDelta(entryCount = 0, otherUpdateCount = 1)),
        )
        assertEquals(
            "Synced 4 updates",
            formatServerSyncSuccessMessage(SyncDelta(entryCount = 0, otherUpdateCount = 4)),
        )

        assertEquals(
            SYNC_UP_TO_DATE_MESSAGE,
            formatSyncFallbackBanner(
                outcome = SyncFallbackOutcome.SyncedWithServer(SyncDelta.Empty),
                hasActiveBoards = false,
                errorPolicy = SyncErrorPolicy.SHOW_BANNER,
            ),
        )
        assertEquals(
            "Synced 3 entries",
            formatSyncFallbackBanner(
                outcome = SyncFallbackOutcome.SyncedWithServer(SyncDelta(entryCount = 3)),
                hasActiveBoards = true,
                errorPolicy = SyncErrorPolicy.SILENT,
            ),
        )

        assertEquals("", formatPairingSyncSuffix(Result.success(SyncDelta.Empty)))
        assertEquals(
            " · Synced 1 entry",
            formatPairingSyncSuffix(Result.success(SyncDelta(entryCount = 1))),
        )
        assertEquals(
            " · Synced 42 entries",
            formatPairingSyncSuffix(Result.success(SyncDelta(entryCount = 42))),
        )
        assertEquals(
            " · Synced 2 updates",
            formatPairingSyncSuffix(
                Result.success(SyncDelta(entryCount = 0, otherUpdateCount = 2))
            ),
        )
        assertEquals(
            " · Initial sync failed (timeout)",
            formatPairingSyncSuffix(Result.failure(IOException("timeout"))),
        )
    }
}

private suspend fun seedCleanFeedWithExistingEntries(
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
                id = "existing-$idx",
                feedId = feedId,
                feedUrl = feedUrl,
                feedTitle = "Systems Blog",
                title = "Existing Post $idx",
                url = "https://blog.example.com/existing-$idx",
                author = null,
                summary = "Summary $idx",
                contentText = null,
                contentHtml = null,
                contentType = "article",
                status = "dismissed",
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = "2026-06-01T0$idx:00:00Z",
                createdAt = "2026-06-01T0$idx:00:00Z",
                readProgress = 1.0,
                thumbnailMediaId = null,
                duration = null,
            ),
            markDirty = false,
        )
    }
}

private fun buildFeedTelemetryAndDeltaTransport(
    feedId: String,
    feedUrl: String,
    phaseProvider: () -> Int,
): HttpTransport {
    val baseHlcMs = System.currentTimeMillis() + 5_000L
    return HttpTransport { request ->
        if (request.method != "POST" || !request.url.endsWith("/api/v1/sync/peer")) {
            HttpResponse(statusCode = 404, body = "{}")
        } else {
            val phase = phaseProvider()
            val seq = 10 + phase
            val hlc = (baseHlcMs + phase * 1_000L).toString().padStart(15, '0') + "-0000-server"
            val body =
                when (phase) {
                    1 ->
                        """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$hlc","sync_timestamp":"2026-06-01T11:00:00Z","active_peers":[],""" +
                            """"entries":[{"id":"$feedId","kind":"feed","title":"Systems Blog","url":"https://blog.example.com","hlc":"$hlc","feed_source":{"feed_url":"$feedUrl","source_type":"rss","feed_title":"Systems Blog","poll_interval":30,"is_active":true,"last_polled_at":"2099-01-01T11:00:00Z","last_polled_by":"server","hlc":"$hlc"}}],""" +
                            """"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""
                    2 ->
                        """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$hlc","sync_timestamp":"2026-06-01T11:30:00Z","active_peers":[],""" +
                            """"entries":[{"id":"$feedId","kind":"feed","title":"Systems Blog","url":"https://blog.example.com","hlc":"$hlc","feed_source":{"feed_url":"$feedUrl","source_type":"rss","feed_title":"Systems Blog","poll_interval":30,"is_active":true,"last_polled_at":"2099-01-01T11:30:00Z","last_polled_by":"server","hlc":"$hlc"}},""" +
                            """{"id":"new-1","kind":"article","title":"New 1","url":"https://blog.example.com/new-1","created_at":"2026-06-01T11:30:00Z","hlc":"$hlc","content":{"content_type":"article"},"state":{"inbox_state":"unread","hlc":"$hlc"}},""" +
                            """{"id":"new-2","kind":"article","title":"New 2","url":"https://blog.example.com/new-2","created_at":"2026-06-01T11:30:00Z","hlc":"$hlc","content":{"content_type":"article"},"state":{"inbox_state":"unread","hlc":"$hlc"}}],""" +
                            """"collection_entries":[{"collection_id":"$feedId","entry_id":"new-1","added_at":"2026-06-01T11:30:00Z","hlc":"$hlc"},{"collection_id":"$feedId","entry_id":"new-2","added_at":"2026-06-01T11:30:00Z","hlc":"$hlc"}],""" +
                            """"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""
                    3 ->
                        """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$hlc","sync_timestamp":"2026-06-01T12:00:00Z","active_peers":[],""" +
                            """"entries":[{"id":"$feedId","kind":"feed","title":"Renamed Systems Blog","url":"https://blog.example.com","hlc":"$hlc","feed_source":{"feed_url":"$feedUrl","source_type":"rss","feed_title":"Renamed Systems Blog","poll_interval":30,"is_active":true,"last_polled_at":"2099-01-01T12:00:00Z","last_polled_by":"server","hlc":"$hlc"}}],""" +
                            """"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[]}"""
                    else ->
                        """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$hlc","sync_timestamp":"2026-06-01T12:30:00Z","active_peers":[],""" +
                            """"entries":[],"collection_entries":[{"collection_id":"$STARRED_COLLECTION_ID","entry_id":"existing-1","added_at":"2026-06-01T12:30:00Z","hlc":"$hlc"}],""" +
                            """"collection_generators":[],"consumption_log":[],"comparisons":[],""" +
                            """"tombstones":[{"entity_type":"item","natural_key":"$feedUrl\u0000https://blog.example.com/existing-2","deleted_at":"2026-06-01T12:30:00Z","hlc":"$hlc"}]}"""
                }
            HttpResponse(statusCode = 200, body = body)
        }
    }
}

private fun buildBoardTelemetryAndSnapshotTransport(
    boardId: String,
    phaseProvider: () -> Int,
): HttpTransport {
    val baseHlcMs = System.currentTimeMillis() + 5_000L
    return HttpTransport { request ->
        if (request.method != "POST" || !request.url.endsWith("/api/v1/sync/peer")) {
            HttpResponse(statusCode = 404, body = "{}")
        } else {
            val phase = phaseProvider()
            val seq = 20 + phase
            val hlc = (baseHlcMs + phase * 1_000L).toString().padStart(15, '0') + "-0000-server"
            val body =
                if (phase == 1) {
                    """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$hlc","sync_timestamp":"2026-06-01T11:00:00Z","active_peers":[],""" +
                        """"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[],""" +
                        """"boards":[{"id":"$boardId","adapter_type":"hacker_news","source_key":"top","source_url":"https://news.ycombinator.com/","title":"Hacker News","order_mode":"ranked","poll_interval":30,"is_active":true,"last_polled_at":"2026-06-01T11:00:00Z","last_polled_by":"server","snapshot_fetched_at":"2026-06-01T10:00:00Z","snapshot_hlc":"001780000001000-0000-server","hlc":"$hlc"}]}"""
                } else {
                    """{"server_peer_id":"server","sync_seq":$seq,"server_hlc":"$hlc","sync_timestamp":"2026-06-01T11:30:00Z","active_peers":[],""" +
                        """"entries":[],"collection_entries":[],"collection_generators":[],"consumption_log":[],"comparisons":[],"tombstones":[],""" +
                        """"boards":[{"id":"$boardId","adapter_type":"hacker_news","source_key":"top","source_url":"https://news.ycombinator.com/","title":"Hacker News","order_mode":"ranked","poll_interval":30,"is_active":true,"last_polled_at":"2026-06-01T11:30:00Z","last_polled_by":"server","snapshot_fetched_at":"2026-06-01T11:30:00Z","snapshot_hlc":"$hlc","hlc":"$hlc","snapshot_items":[{"external_id":"story-1","rank":1,"title":"Fresh Story","url":"https://example.com/story-1","fetched_at":"2026-06-01T11:30:00Z"}]}]}"""
                }
            HttpResponse(statusCode = 200, body = body)
        }
    }
}
