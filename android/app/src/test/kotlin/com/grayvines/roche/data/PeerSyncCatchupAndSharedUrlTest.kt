package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.deterministicFeedGuidItemId
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.feedGuidIdentifierValue
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncRequestDto
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SYNC_READ_TIMEOUT_MS
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.buildRedirectedRequest
import com.grayvines.roche.data.sync.IncompleteSyncException
import com.grayvines.roche.data.sync.MAX_DELTA_CONTINUATION_PAGES
import com.grayvines.roche.data.sync.PeerSyncCoordinator
import com.grayvines.roche.data.sync.SyncCycleOutcome
import com.grayvines.roche.data.sync.computeMembershipsDigest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.data.sync.runPostDrainReconcile
import com.grayvines.roche.model.EntryIdentifierDto
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PeerSyncCatchupAndSharedUrlTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "peer_sync_catchup_test.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `syncPeer and fetchMembershipSnapshot request extended sync read timeout`() = runTest {
        val observedTimeouts = ArrayList<Pair<String, Long?>>()
        val api = tailnetServerApi { req: HttpRequest ->
            observedTimeouts.add(req.url to req.readTimeoutMs)
            val body =
                if (req.url.endsWith("/api/v1/sync/collection-memberships")) {
                    """{"sync_seq":1,"digest":"${"0".repeat(SHA256_HEX_LEN)}","collections":[]}"""
                } else {
                    """{"server_peer_id":"server","sync_seq":1,"server_hlc":"001795100000001-0000-server","sync_timestamp":"2026-12-16T10:00:00Z","has_more":false,"active_peers":[]}"""
                }
            HttpResponse(statusCode = 200, body = body)
        }

        api.syncPeer(
            serverUrl = TEST_SERVER_URL,
            token = TEST_TOKEN,
            request = PeerSyncRequestDto(peerId = "android-timeout-test"),
        )
        api.fetchMembershipSnapshot(serverUrl = TEST_SERVER_URL, token = TEST_TOKEN)

        assertEquals(2, observedTimeouts.size)
        assertTrue(observedTimeouts.all { it.second == SYNC_READ_TIMEOUT_MS })
        assertTrue(SYNC_READ_TIMEOUT_MS >= MIN_EXPECTED_SYNC_TIMEOUT_MS)
        assertTrue(MAX_DELTA_CONTINUATION_PAGES >= MIN_EXPECTED_CONTINUATION_PAGES)
    }

    @Test
    fun `buildRedirectedRequest preserves readTimeoutMs on same-origin and strips cross-origin`() {
        val initial =
            HttpRequest(
                method = "GET",
                url = "$TEST_SERVER_URL/api/v1/sync/collection-memberships",
                readTimeoutMs = SYNC_READ_TIMEOUT_MS,
            )
        val sameOrigin =
            buildRedirectedRequest(
                currentRequest = initial,
                statusCode = HTTP_REDIRECT_FOUND,
                nextUrl = "$TEST_SERVER_URL/v2/memberships",
            )
        val crossOrigin =
            buildRedirectedRequest(
                currentRequest = initial,
                statusCode = HTTP_REDIRECT_FOUND,
                nextUrl = "https://other.example.com/memberships",
            )

        assertEquals(SYNC_READ_TIMEOUT_MS, sameOrigin.readTimeoutMs)
        assertNull(crossOrigin.readTimeoutMs)
    }

    @Test
    fun `aborted continuation pull throws IncompleteSyncException and resets multi-page flag`() =
        runTest {
            val flagTransitions = ArrayList<Boolean>()
            var callCount = 0
            val coordinator =
                PeerSyncCoordinator(
                    dao = env.database.dao(),
                    writeLock = env.database.writeLock,
                    serverApi =
                        tailnetServerApi {
                            callCount += 1
                            val body =
                                if (callCount == 1) {
                                    """{"server_peer_id":"server","sync_seq":10,"server_hlc":"001795100000010-0000-server","sync_timestamp":"2026-12-16T10:00:00Z","has_more":true,"active_peers":[]}"""
                                } else {
                                    """{"server_peer_id":"server","sync_seq":10,"server_hlc":"001795100000010-0000-server","sync_timestamp":"2026-12-16T10:00:00Z","has_more":true,"active_peers":[]}"""
                                }
                            HttpResponse(statusCode = 200, body = body)
                        },
                    catalogStore = env.repository.catalog,
                    onSyncCursorUpdated = { cursor ->
                        env.settings.update { it.copy(lastPeerSyncCursor = cursor) }
                    },
                    onMultiPagePullActiveChanged = { active -> flagTransitions.add(active) },
                )
            configureTestServer(cursor = "0")

            val err = runCatching {
                coordinator.syncAndCooperativePoll(env.settings.settings.first())
            }
                .exceptionOrNull()

            assertTrue(err is IncompleteSyncException)
            assertEquals("10", env.settings.settings.first().lastPeerSyncCursor)
            assertEquals(listOf(true, false), flagTransitions)
        }

    @Test
    fun `runBackgroundPeerSyncAndPoll skips local feed fallback on IncompleteSyncException`() =
        runTest {
            val feedUrl = "https://bg-fallback-check.example.com/rss.xml"
            seedSingleFeed(feedUrl)
            configureTestServer(cursor = "0")
            var localFeedFetchCount = 0
            var syncCalls = 0
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { req ->
                        if (req.url == feedUrl) {
                            localFeedFetchCount += 1
                            HttpResponse(statusCode = 200, body = "<rss/>")
                        } else {
                            syncCalls += 1
                            val body =
                                if (syncCalls == 1) {
                                    """{"server_peer_id":"server","sync_seq":5,"server_hlc":"001795100000005-0000-server","sync_timestamp":"2026-12-16T10:00:00Z","has_more":true,"active_peers":[]}"""
                                } else {
                                    """{"server_peer_id":"server","sync_seq":5,"server_hlc":"001795100000005-0000-server","sync_timestamp":"2026-12-16T10:00:00Z","has_more":true,"active_peers":[]}"""
                                }
                            HttpResponse(statusCode = 200, body = body)
                        }
                    },
                )

            val result = repo.sync.runBackgroundPeerSyncAndPoll()

            assertTrue(result.exceptionOrNull() is IncompleteSyncException)
            assertEquals(0, localFeedFetchCount)
        }

    @Test
    fun `runPostDrainReconcile propagates pullIncomplete from anti-entropy resync`() = runTest {
        configureTestServer(cursor = "10")
        val settings = env.settings.settings.first()
        val digest = computeMembershipsDigest(listOf("starred" to "missing-ep"))
        val snapshotApi = tailnetServerApi {
            HttpResponse(
                statusCode = 200,
                body =
                    """{"sync_seq":20,"digest":"$digest","collections":[{"collection_id":"starred","entry_ids":["missing-ep"]}]}""",
            )
        }
        val outcome =
            runPostDrainReconcile(
                dao = env.database.dao(),
                writeLock = env.database.writeLock,
                serverApi = snapshotApi,
                settings = settings,
                serverDigest = digest,
                runPull = { curSettings, _, _ ->
                    SyncCycleOutcome(
                        settings = curSettings,
                        latestPeers = emptyList(),
                        caughtUp = false,
                        incompleteReason = "Sync failed: test pull incomplete",
                    )
                },
            )

        assertTrue(outcome.pullIncomplete)
    }

    @Test
    fun `WorkspaceSnapshotStream still emits initial snapshot during active multi-page pull`() =
        runTest {
            configureTestServer(cursor = "0")
            val page2Entered = CompletableDeferred<Unit>()
            val releasePage2 = CompletableDeferred<Unit>()
            var calls = 0
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = {
                        calls += 1
                        if (calls == 1) {
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"server_peer_id":"server","sync_seq":1,"server_hlc":"001795100000001-0000-server","sync_timestamp":"2026-12-16T10:00:00Z","has_more":true,"active_peers":[],"entries":[{"id":"ep-page-1","kind":"podcast_episode","title":"Page 1","created_at":"2026-12-16T10:00:00Z","hlc":"001795100000001-0000-server","state":{"inbox_state":"unread","hlc":"001795100000001-0000-server"}}]}""",
                            )
                        } else {
                            page2Entered.complete(Unit)
                            releasePage2.await()
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"server_peer_id":"server","sync_seq":2,"server_hlc":"001795100000002-0000-server","sync_timestamp":"2026-12-16T10:00:00Z","has_more":false,"active_peers":[],"entries":[{"id":"ep-page-2","kind":"podcast_episode","title":"Page 2","created_at":"2026-12-16T10:00:00Z","hlc":"001795100000002-0000-server","state":{"inbox_state":"unread","hlc":"001795100000002-0000-server"}}]}""",
                            )
                        }
                    },
                )

            val syncJob = async { repo.sync.syncWithServer() }
            page2Entered.await()
            assertTrue(repo.sync.isMultiPagePullActive.value)

            // Cold-start collector must NOT suspend waiting for page 2.
            val coldSnap = repo.snapshotStream.snapshot.first()
            assertNotNull(coldSnap)

            releasePage2.complete(Unit)
            assertTrue(syncJob.await().isSuccess)
            assertFalse(repo.sync.isMultiPagePullActive.value)
            assertEquals(2, repo.snapshotStream.snapshot.first().entries.size)
        }

    @Test
    fun `reconcilePeerSyncResponse keeps shared-URL podcast episodes distinct by feed_guid`() =
        runTest {
            val dao = env.database.dao()
            val feedUrl = "https://shared-pod.example.com/rss.xml"
            val sharedUrl = "https://shared-pod.example.com/"
            val feedId = deterministicFeedId(feedUrl)
            val ep1Id = deterministicFeedGuidItemId(feedUrl, "ep-guid-1")
            val ep2Id = deterministicFeedGuidItemId(feedUrl, "ep-guid-2")
            val hlc = HlcTimestamp.create(1_796_000_000_000L, 0, "server").encode()

            reconcileSharedUrlPair(feedId, feedUrl, sharedUrl, ep1Id, ep2Id, hlc)

            assertEquals(2, dao.countItems())
            assertEquals("Episode One", dao.getEntryById(ep1Id)?.title)
            assertEquals("Episode Two", dao.getEntryById(ep2Id)?.title)
        }

    @Test
    fun `reconcilePeerSyncResponse prioritizes feed_guid over url and handles multi-guid entries`() =
        runTest {
            val dao = env.database.dao()
            val feedUrl = "https://shared-pod.example.com/rss.xml"
            val sharedUrl = "https://shared-pod.example.com/"
            val legacyUrl = "https://legacy-shared.example.com"
            val feedId = deterministicFeedId(feedUrl)
            val ep1Id = deterministicFeedGuidItemId(feedUrl, "ep-guid-1")
            val ep2Id = deterministicFeedGuidItemId(feedUrl, "ep-guid-2")
            val hlc = HlcTimestamp.create(1_796_000_000_000L, 0, "server").encode()

            reconcileSharedUrlPair(feedId, feedUrl, sharedUrl, ep1Id, ep2Id, hlc)
            seedLegacyUrlAndMultiGuidAlias(feedId, ep2Id, legacyUrl, hlc)

            val newerHlc = HlcTimestamp.create(1_796_000_005_000L, 0, "server").encode()
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 21L,
                        serverHlc = newerHlc,
                        syncTimestamp = TEST_TS,
                        hasMore = false,
                        entries =
                            listOf(
                                buildSharedUrlEpisodeDto(
                                    id = "remote-unseen-id",
                                    feedId = feedId,
                                    guid = "ep-guid-2",
                                    title = "Episode Two Renamed",
                                    sharedUrl = legacyUrl,
                                    audioUrl = "https://cdn.example.com/2.mp3",
                                    hlc = newerHlc,
                                    includeLeadingUrlIdent = true,
                                )
                            ),
                    ),
            )

            assertEquals("Episode Two Renamed", dao.getEntryById(ep2Id)?.title)
            assertEquals("Legacy", dao.getEntryById("legacy-guidless")?.title)
            assertNull(dao.getEntryById("remote-unseen-id"))
        }

    private suspend fun reconcileSharedUrlPair(
        feedId: String,
        feedUrl: String,
        sharedUrl: String,
        ep1Id: String,
        ep2Id: String,
        hlc: String,
    ) {
        reconcilePeerSyncResponse(
            dao = env.database.dao(),
            writeLock = env.database.writeLock,
            catalogStore = env.repository.catalog,
            response =
                PeerSyncResponseDto(
                    serverPeerId = "server",
                    syncSeq = 20L,
                    serverHlc = hlc,
                    syncTimestamp = TEST_TS,
                    hasMore = false,
                    entries =
                        listOf(
                            buildPodcastFeedDto(feedId, feedUrl, sharedUrl, hlc),
                            buildSharedUrlEpisodeDto(
                                id = ep1Id,
                                feedId = feedId,
                                guid = "ep-guid-1",
                                title = "Episode One",
                                sharedUrl = sharedUrl,
                                audioUrl = "https://cdn.example.com/1.mp3",
                                hlc = hlc,
                            ),
                            buildSharedUrlEpisodeDto(
                                id = ep2Id,
                                feedId = feedId,
                                guid = "ep-guid-2",
                                title = "Episode Two",
                                sharedUrl = sharedUrl,
                                audioUrl = "https://cdn.example.com/2.mp3",
                                hlc = hlc,
                            ),
                        ),
                    collectionEntries =
                        listOf(
                            SyncCollectionEntryDto(feedId, ep1Id, null, TEST_TS, hlc),
                            SyncCollectionEntryDto(feedId, ep2Id, null, TEST_TS, hlc),
                        ),
                ),
        )
    }

    private suspend fun seedLegacyUrlAndMultiGuidAlias(
        feedId: String,
        ep2Id: String,
        legacyUrl: String,
        hlc: String,
    ) {
        val dao = env.database.dao()
        env.database.inWriteTx {
            dao.upsertEntry(
                EntryEntity(
                    id = "legacy-guidless",
                    kind = "podcast_episode",
                    title = "Legacy",
                    url = legacyUrl,
                    createdAt = TEST_TS,
                    updatedAt = TEST_TS,
                    hlc = hlc,
                )
            )
            dao.insertEntryIdentifiersIgnore(
                listOf(
                    EntryIdentifierEntity("url", legacyUrl, "legacy-guidless"),
                    EntryIdentifierEntity(
                        SCHEME_FEED_GUID,
                        checkNotNull(feedGuidIdentifierValue(feedId, "ep-guid-2-alias")),
                        ep2Id,
                    ),
                )
            )
        }
    }

    @Test
    fun `IncompleteSyncException is not misclassified as server unreachable`() {
        val err = IncompleteSyncException("Sync incomplete")
        assertThrows(IncompleteSyncException::class.java) { throw err }
        assertEquals(false, isServerUnreachableFailure(err))
        assertEquals(false, isAuthFailure(err))
    }

    private suspend fun configureTestServer(cursor: String) {
        env.settings.update {
            it.copy(
                serverUrl = TEST_SERVER_URL,
                bearerToken = TEST_TOKEN,
                peerId = "android-catchup-peer",
                deviceName = "Pixel",
                lastPeerSyncCursor = cursor,
            )
        }
    }

    private suspend fun seedSingleFeed(feedUrl: String) {
        val feedId = deterministicFeedId(feedUrl)
        val hlc = HlcTimestamp.create(1_795_000_000_000L, 0, "server").encode()
        env.database.inWriteTx {
            env.database
                .dao()
                .upsertEntry(
                    EntryEntity(
                        id = feedId,
                        kind = "podcast",
                        title = "Test Feed",
                        createdAt = TEST_TS,
                        updatedAt = TEST_TS,
                        hlc = hlc,
                    )
                )
            env.database
                .dao()
                .upsertFeedSource(
                    FeedSourceEntity(
                        collectionId = feedId,
                        feedUrl = feedUrl,
                        sourceType = "podcast",
                        feedTitle = "Test Feed",
                        isActive = true,
                        hlc = hlc,
                    )
                )
        }
    }

    private fun buildPodcastFeedDto(
        feedId: String,
        feedUrl: String,
        siteUrl: String,
        hlc: String,
    ): SyncEntryRecordDto =
        SyncEntryRecordDto(
            id = feedId,
            kind = "podcast",
            title = "Shared Link Podcast",
            url = siteUrl,
            createdAt = TEST_TS,
            updatedAt = TEST_TS,
            hlc = hlc,
            collectionSpec = SyncCollectionSpecDto(role = "feed"),
            feedSource =
                SyncFeedSourceDto(
                    feedUrl = feedUrl,
                    sourceType = "podcast",
                    feedTitle = "Shared Link Podcast",
                    siteUrl = siteUrl,
                    hlc = hlc,
                ),
        )

    private fun buildSharedUrlEpisodeDto(
        id: String,
        feedId: String,
        guid: String,
        title: String,
        sharedUrl: String,
        audioUrl: String,
        hlc: String,
        includeLeadingUrlIdent: Boolean = false,
    ): SyncEntryRecordDto {
        val idents = buildList {
            if (includeLeadingUrlIdent) {
                add(EntryIdentifierDto(scheme = "url", value = sharedUrl))
            }
            add(
                EntryIdentifierDto(
                    scheme = SCHEME_FEED_GUID,
                    value = checkNotNull(feedGuidIdentifierValue(feedId, guid)),
                )
            )
        }
        return SyncEntryRecordDto(
            id = id,
            kind = "podcast_episode",
            title = title,
            url = sharedUrl,
            publishedAt = TEST_TS,
            createdAt = TEST_TS,
            updatedAt = TEST_TS,
            hlc = hlc,
            identifiers = idents,
            content =
                SyncEntryContentDto(
                    contentType = "audio",
                    contentHtml = "<p>$title</p>",
                    audioUrl = audioUrl,
                    duration = TEST_DURATION_SECS,
                ),
            state = SyncEntryStateDto(inboxState = "unread", hlc = hlc),
        )
    }

    private companion object {
        private const val TEST_SERVER_URL = "https://roche.tail123.ts.net"
        private const val TEST_TOKEN = "tok"
        private const val TEST_TS = "2026-12-16T10:00:00Z"
        private const val SHA256_HEX_LEN = 64
        private const val MIN_EXPECTED_SYNC_TIMEOUT_MS = 60_000L
        private const val MIN_EXPECTED_CONTINUATION_PAGES = 1_000
        private const val TEST_DURATION_SECS = 1_800L
        private const val HTTP_REDIRECT_FOUND = 302
    }
}
