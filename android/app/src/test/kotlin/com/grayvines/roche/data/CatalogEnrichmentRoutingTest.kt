package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import com.grayvines.roche.data.catalog.UpsertCatalogEntryInput
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.remote.NetworkTier
import com.grayvines.roche.data.sync.NetworkTierProvider
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.ui.ranking.RankSessionFeatureModel
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainCatalogActionsDelegate
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogEnrichmentRoutingTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "enrich_routing_settings.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `forceRefresh true routes to refresh-metadata and bypasses server backoff`() = runTest {
        env.settings.update {
            it.copy(serverUrl = "https://100.64.0.12:8080", bearerToken = "tok-refresh")
        }
        val called = mutableListOf<String>()
        val transport = HttpTransport { request ->
            called.add("${request.method} ${request.url}")
            when {
                request.url.endsWith("/api/v1/catalog/entries/book-1/refresh-metadata") ->
                    HttpResponse(statusCode = 200, body = """{"enriched":true}""")
                request.url.endsWith("/api/v1/sync/peer") ->
                    HttpResponse(statusCode = 200, body = bookSyncResponseJson("book-1", "Dune"))
                else -> HttpResponse(statusCode = 404, body = "{}")
            }
        }
        val repo =
            mockRepository(
                database = env.database,
                settings = env.settings,
                transport = transport,
                networkTierProvider = tailnetNetworkTierProvider { NetworkTier.OFFLINE },
            )

        // Put server connectivity into backoff so automatic requests are blocked.
        repo.sync.recordServerTransportFailure()
        val currentSettings = env.settings.settings.first()
        assertFalse(repo.sync.canAttemptServerAutoRequest(currentSettings))

        // Manual refresh must reset/bypass backoff and hit /refresh-metadata.
        val outcome =
            repo.feeds.enrichCatalogEntryDetailed("book-1", forceRefresh = true).getOrThrow()
        assertTrue(outcome.enriched)
        assertFalse(outcome.shouldRetryAutoEnrich)
        assertTrue(
            "POST https://100.64.0.12:8080/api/v1/catalog/entries/book-1/refresh-metadata" in called
        )
        assertTrue("POST https://100.64.0.12:8080/api/v1/sync/peer" in called)
        assertTrue(repo.sync.canAttemptServerAutoRequest(currentSettings))
    }

    @Test
    fun `forceRefresh retries after syncWithServer on 404 and falls back to enrich on 405`() =
        runTest {
            env.settings.update {
                it.copy(serverUrl = "https://100.64.0.12:8080", bearerToken = "tok-fallback")
            }
            val called = mutableListOf<String>()
            var book1RefreshAttempts = 0
            val transport = HttpTransport { request ->
                called.add("${request.method} ${request.url}")
                when {
                    request.url.endsWith("/api/v1/catalog/entries/book-1/refresh-metadata") ->
                        if (++book1RefreshAttempts == 1) {
                            HttpResponse(statusCode = 404, body = """{"title":"Not Found"}""")
                        } else {
                            HttpResponse(statusCode = 200, body = """{"enriched":true}""")
                        }
                    request.url.endsWith("/api/v1/catalog/entries/book-2/refresh-metadata") ->
                        HttpResponse(statusCode = 405, body = """{"title":"Method Not Allowed"}""")
                    request.url.endsWith("/api/v1/catalog/entries/book-2/enrich") ->
                        HttpResponse(statusCode = 200, body = """{"enriched":true}""")
                    request.url.endsWith("/api/v1/sync/peer") ->
                        HttpResponse(
                            statusCode = 200,
                            body =
                                if (book1RefreshAttempts >= 2 && called.none { "book-2" in it }) {
                                    bookSyncResponseJson("book-1", "Dune")
                                } else if (called.any { "book-2" in it }) {
                                    bookSyncResponseJson("book-2", "Hyperion")
                                } else {
                                    emptySyncResponseJson()
                                },
                        )
                    else -> HttpResponse(statusCode = 404, body = "{}")
                }
            }
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = transport,
                    networkTierProvider = tailnetNetworkTierProvider { NetworkTier.OFFLINE },
                )

            // 1. Newly quick-logged local entry gets 404 -> syncWithServer pushes -> retry
            // succeeds.
            val retryOutcome =
                repo.feeds.enrichCatalogEntryDetailed("book-1", forceRefresh = true).getOrThrow()
            assertTrue(retryOutcome.enriched)
            assertEquals(
                listOf(
                    "POST https://100.64.0.12:8080/api/v1/catalog/entries/book-1/refresh-metadata",
                    "POST https://100.64.0.12:8080/api/v1/sync/peer",
                    "POST https://100.64.0.12:8080/api/v1/catalog/entries/book-1/refresh-metadata",
                    "POST https://100.64.0.12:8080/api/v1/sync/peer",
                ),
                called,
            )

            // 2. Older server returns 405 on /refresh-metadata -> falls back directly to /enrich.
            called.clear()
            val fallbackOutcome =
                repo.feeds.enrichCatalogEntryDetailed("book-2", forceRefresh = true).getOrThrow()
            assertTrue(fallbackOutcome.enriched)
            assertEquals(
                listOf(
                    "POST https://100.64.0.12:8080/api/v1/catalog/entries/book-2/refresh-metadata",
                    "POST https://100.64.0.12:8080/api/v1/catalog/entries/book-2/enrich",
                    "POST https://100.64.0.12:8080/api/v1/sync/peer",
                ),
                called,
            )
        }

    @Test
    fun `auto-enrich does not poison session cache when offline, in backoff, or unreachable`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val called = mutableListOf<String>()
            var transportMode = "io_error"
            var targetEntryId = ""
            val transport = HttpTransport { request ->
                called.add("${request.method} ${request.url}")
                when {
                    request.url.endsWith("/api/v1/catalog/entries/$targetEntryId/enrich") ->
                        if (transportMode == "io_error") {
                            throw IOException("Tailnet unreachable")
                        } else {
                            HttpResponse(statusCode = 200, body = """{"enriched":true}""")
                        }
                    request.url.endsWith("/api/v1/sync/peer") ->
                        HttpResponse(statusCode = 200, body = emptySyncResponseJson())
                    else -> HttpResponse(statusCode = 404, body = "{}")
                }
            }
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = transport,
                    networkTierProvider = tailnetNetworkTierProvider { NetworkTier.OFFLINE },
                )
            val entryId =
                repo.catalog.logEntry(
                    input =
                        UpsertCatalogEntryInput(
                            id = "book-auto",
                            kind = EntryKind.BOOK,
                            title = "Dune",
                            creators = listOf("Frank Herbert"),
                        ),
                    status = ConsumptionStatus.CONSUMED,
                )
            targetEntryId = entryId

            val vm = MainViewModel(repository = repo, settingsRepository = env.settings)
            val delegate =
                MainCatalogActionsDelegate(
                    host = vm,
                    rankSessionFeature =
                        RankSessionFeatureModel(
                            scope = vm.viewModelScope,
                            catalog = repo.catalog,
                            settingsRepository = env.settings,
                            onShowStatusMessage = {},
                        ),
                )
            try {
                // 1. Offline (no bearer token): skipped without poisoning attempt cache.
                delegate.execute(
                    MainAction.RefreshCatalogEntryMetadata(entryId, forceRefresh = false)
                )
                assertTrue(called.isEmpty())

                // Configure server + token, then enter backoff: still skipped without poisoning.
                env.settings.update {
                    it.copy(serverUrl = "https://100.64.0.12:8080", bearerToken = "tok-auto")
                }
                repo.sync.recordServerTransportFailure()
                delegate.execute(
                    MainAction.RefreshCatalogEntryMetadata(entryId, forceRefresh = false)
                )
                assertTrue(called.isEmpty())

                // 2. Transport error while online: attempts /enrich, fails, and releases cache
                // entry.
                repo.sync.resetServerBackoff()
                transportMode = "io_error"
                delegate.execute(
                    MainAction.RefreshCatalogEntryMetadata(entryId, forceRefresh = false)
                )
                assertEquals(
                    listOf("POST https://100.64.0.12:8080/api/v1/catalog/entries/$entryId/enrich"),
                    called,
                )

                // 3. Reconnect online: re-opening auto-enriches cleanly via /enrich.
                called.clear()
                repo.sync.resetServerBackoff()
                transportMode = "ok"
                delegate.execute(
                    MainAction.RefreshCatalogEntryMetadata(entryId, forceRefresh = false)
                )
                assertEquals(
                    listOf(
                        "POST https://100.64.0.12:8080/api/v1/catalog/entries/$entryId/enrich",
                        "POST https://100.64.0.12:8080/api/v1/sync/peer",
                    ),
                    called,
                )

                // 4. Subsequent open in the same session after completed response is deduplicated.
                called.clear()
                delegate.execute(
                    MainAction.RefreshCatalogEntryMetadata(entryId, forceRefresh = false)
                )
                assertTrue(called.isEmpty())
            } finally {
                vm.playerController.releaseController()
                runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `forceRefresh true propagates 5xx, auth, sync, and VPN errors instead of hiding them`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            env.settings.update {
                it.copy(serverUrl = "https://100.64.0.12:8080", bearerToken = "tok-manual")
            }
            var mode = "server_500"
            val transport = HttpTransport { request ->
                when {
                    request.url.endsWith("/api/v1/catalog/entries/book-err/refresh-metadata") ->
                        if (mode == "server_500") {
                            HttpResponse(
                                statusCode = 500,
                                body = """{"title":"Internal Error","detail":"Upstream failed"}""",
                            )
                        } else {
                            HttpResponse(statusCode = 200, body = """{"enriched":true}""")
                        }
                    request.url.endsWith("/api/v1/sync/peer") ->
                        if (mode == "sync_401") {
                            HttpResponse(
                                statusCode = 401,
                                body = """{"title":"Unauthorized","detail":"Token revoked"}""",
                            )
                        } else {
                            HttpResponse(statusCode = 200, body = emptySyncResponseJson())
                        }
                    else -> HttpResponse(statusCode = 404, body = "{}")
                }
            }
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = transport,
                    networkTierProvider = tailnetNetworkTierProvider { NetworkTier.OFFLINE },
                )
            val vm = MainViewModel(repository = repo, settingsRepository = env.settings)
            val delegate =
                MainCatalogActionsDelegate(
                    host = vm,
                    rankSessionFeature =
                        RankSessionFeatureModel(
                            scope = vm.viewModelScope,
                            catalog = repo.catalog,
                            settingsRepository = env.settings,
                            onShowStatusMessage = {},
                        ),
                )
            try {
                // 1. Server 500 -> Result.failure + statusBanner shows "Refresh failed (...)".
                val serverErrResult =
                    repo.feeds.enrichCatalogEntryDetailed("book-err", forceRefresh = true)
                assertTrue(serverErrResult.isFailure)

                delegate.execute(
                    MainAction.RefreshCatalogEntryMetadata("book-err", forceRefresh = true)
                )
                val banner = vm.currentTransientState().statusBanner.orEmpty()
                assertTrue(
                    banner.startsWith("Refresh failed"),
                    "Expected Refresh failed banner, got: $banner",
                )
                assertFalse("book-err" in vm.currentTransientState().enrichingCatalogEntryIds)
                assertFalse(
                    "book-err" in vm.currentTransientState().manualRefreshingCatalogEntryIds
                )

                // 2. Post-enrich sync 401 -> Result.failure.
                mode = "sync_401"
                val syncErrResult =
                    repo.feeds.enrichCatalogEntryDetailed("book-err", forceRefresh = true)
                assertTrue(syncErrResult.isFailure)
            } finally {
                vm.playerController.releaseController()
                runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                Dispatchers.resetMain()
            }

            // 3. Tailnet server configured but VPN inactive -> Result.failure (IOException).
            val noVpnRepo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = transport,
                    networkTierProvider =
                        object : NetworkTierProvider {
                            override fun currentNetworkTier(): NetworkTier = NetworkTier.WIFI

                            override fun isVpnTransportActive(): Boolean = false
                        },
                )
            val noVpnResult =
                noVpnRepo.feeds.enrichCatalogEntryDetailed("book-err", forceRefresh = true)
            assertTrue(noVpnResult.isFailure)
            assertTrue(noVpnResult.exceptionOrNull() is IOException)
        }

    @Test
    fun `manual refresh reports no additional metadata when sync yields no visible changes`() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            env.settings.update {
                it.copy(serverUrl = "https://100.64.0.12:8080", bearerToken = "tok-noop")
            }
            var syncSeq = 1
            val transport = HttpTransport { request ->
                when {
                    request.url.endsWith("/api/v1/catalog/entries/book-noop/refresh-metadata") ->
                        HttpResponse(statusCode = 200, body = "{}")
                    request.url.endsWith("/api/v1/sync/peer") ->
                        HttpResponse(
                            statusCode = 200,
                            body = mediaArtAttemptOnlySyncResponseJson("book-noop", ++syncSeq),
                        )
                    else -> HttpResponse(statusCode = 404, body = "{}")
                }
            }
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = transport,
                    networkTierProvider = tailnetNetworkTierProvider { NetworkTier.OFFLINE },
                )
            repo.catalog.upsertEntry(
                UpsertCatalogEntryInput(
                    id = "book-noop",
                    kind = EntryKind.BOOK,
                    title = "Obscure Book",
                )
            )
            val vm = MainViewModel(repository = repo, settingsRepository = env.settings)
            val delegate =
                MainCatalogActionsDelegate(
                    host = vm,
                    rankSessionFeature =
                        RankSessionFeatureModel(
                            scope = vm.viewModelScope,
                            catalog = repo.catalog,
                            settingsRepository = env.settings,
                            onShowStatusMessage = {},
                        ),
                )
            try {
                val outcome =
                    repo.feeds
                        .enrichCatalogEntryDetailed("book-noop", forceRefresh = true)
                        .getOrThrow()
                assertFalse(outcome.enriched)
                assertFalse(outcome.shouldRetryAutoEnrich)

                delegate.execute(
                    MainAction.RefreshCatalogEntryMetadata("book-noop", forceRefresh = true)
                )
                assertEquals(
                    "No additional metadata found",
                    vm.currentTransientState().statusBanner,
                )
            } finally {
                vm.playerController.releaseController()
                runBlocking { vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `artist refresh ignores unrelated substring albums and detects linked child album cover backfill`() =
        runTest {
            env.settings.update {
                it.copy(serverUrl = "https://100.64.0.12:8080", bearerToken = "tok-artist")
            }
            var mode = "unrelated_album"
            var syncSeq = 1
            val transport = HttpTransport { request ->
                when {
                    request.url.endsWith("/api/v1/catalog/entries/artist-can/refresh-metadata") ->
                        HttpResponse(statusCode = 200, body = "{}")
                    request.url.endsWith("/api/v1/sync/peer") ->
                        HttpResponse(
                            statusCode = 200,
                            body =
                                if (mode == "unrelated_album") {
                                    albumCoverSyncResponseJson(
                                        id = "alb-unrelated",
                                        title = "Tomb of the Mutilated",
                                        creatorsJson = """["Cannibal Corpse"]""",
                                        thumb = "https://cdn.example.com/unrelated.jpg",
                                        syncSeq = ++syncSeq,
                                    )
                                } else {
                                    albumCoverSyncResponseJson(
                                        id = "alb-linked",
                                        title = "Tago Mago",
                                        creatorsJson = "[]",
                                        thumb = "https://cdn.example.com/tago-mago.jpg",
                                        syncSeq = ++syncSeq,
                                    )
                                },
                        )
                    else -> HttpResponse(statusCode = 404, body = "{}")
                }
            }
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = transport,
                    networkTierProvider = tailnetNetworkTierProvider { NetworkTier.OFFLINE },
                )
            val dao = env.database.dao()
            env.database.inWriteTx {
                dao.upsertEntries(
                    listOf(
                        com.grayvines.roche.data.local.EntryEntity(
                            id = "artist-can",
                            kind = EntryKind.ARTIST.wireValue,
                            title = "Can",
                            createdAt = "2026-10-18T12:00:00Z",
                            updatedAt = "2026-10-18T12:00:00Z",
                            hlc = "001780000000100-0000-android",
                        ),
                        com.grayvines.roche.data.local.EntryEntity(
                            id = "alb-unrelated",
                            kind = EntryKind.ALBUM.wireValue,
                            title = "Tomb of the Mutilated",
                            creatorsJson = """["Cannibal Corpse"]""",
                            createdAt = "2026-10-18T12:00:00Z",
                            updatedAt = "2026-10-18T12:00:00Z",
                            hlc = "001780000000100-0000-android",
                        ),
                        com.grayvines.roche.data.local.EntryEntity(
                            id = "alb-linked",
                            kind = EntryKind.ALBUM.wireValue,
                            title = "Tago Mago",
                            creatorsJson = "[]",
                            createdAt = "2026-10-18T12:00:00Z",
                            updatedAt = "2026-10-18T12:00:00Z",
                            hlc = "001780000000100-0000-android",
                        ),
                    )
                )
                dao.upsertCollectionEntry(
                    com.grayvines.roche.data.local.CollectionEntryEntity(
                        collectionId = "artist-can",
                        entryId = "alb-linked",
                        addedAt = "2026-10-18T12:00:00Z",
                        hlc = "001780000000100-0000-android",
                    )
                )
            }

            // Unrelated substring-matching album ("Cannibal Corpse" contains "Can") must NOT count.
            mode = "unrelated_album"
            val unrelatedOutcome =
                repo.feeds
                    .enrichCatalogEntryDetailed("artist-can", forceRefresh = true)
                    .getOrThrow()
            assertFalse(unrelatedOutcome.enriched)

            // Child album linked via collection_entries (even with empty creatorsJson) MUST count.
            mode = "linked_album"
            val linkedOutcome =
                repo.feeds
                    .enrichCatalogEntryDetailed("artist-can", forceRefresh = true)
                    .getOrThrow()
            assertTrue(linkedOutcome.enriched)
        }

    private fun albumCoverSyncResponseJson(
        id: String,
        title: String,
        creatorsJson: String,
        thumb: String,
        syncSeq: Int,
    ): String =
        """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"00178000000${syncSeq}000-0000-server",""" +
            """"sync_timestamp":"2026-10-18T12:00:00Z","active_peers":[],""" +
            """"entries":[{"id":"$id","kind":"album","title":"$title","creators":$creatorsJson,""" +
            """"thumbnail_url":"$thumb","hlc":"00178000000${syncSeq}000-0000-server"}],""" +
            """"collection_entries":[],"collection_generators":[],"consumption_log":[],""" +
            """"comparisons":[],"tombstones":[]}"""

    private fun mediaArtAttemptOnlySyncResponseJson(id: String, syncSeq: Int): String =
        """{"server_peer_id":"server","sync_seq":$syncSeq,"server_hlc":"00178000000${syncSeq}000-0000-server",""" +
            """"sync_timestamp":"2026-10-18T12:00:00Z","active_peers":[],""" +
            """"entries":[{"id":"$id","kind":"book","title":"Obscure Book",""" +
            """"metadata":{"media_art_attempted_at":"2026-10-18T12:00:00Z"},""" +
            """"hlc":"00178000000${syncSeq}000-0000-server"}],""" +
            """"collection_entries":[],"collection_generators":[],"consumption_log":[],""" +
            """"comparisons":[],"tombstones":[]}"""

    private fun bookSyncResponseJson(id: String, title: String): String =
        """{"server_peer_id":"server","sync_seq":1,"server_hlc":"001780000001000-0000-server",""" +
            """"sync_timestamp":"2026-10-18T12:00:00Z","active_peers":[],""" +
            """"entries":[{"id":"$id","kind":"book","title":"$title",""" +
            """"thumbnail_url":"https://covers.openlibrary.org/b/id/8231990-L.jpg",""" +
            """"hlc":"001780000001000-0000-server"}],""" +
            """"collection_entries":[],"collection_generators":[],"consumption_log":[],""" +
            """"comparisons":[],"tombstones":[]}"""

    private fun emptySyncResponseJson(): String =
        """{"server_peer_id":"server","sync_seq":1,"server_hlc":"001780000001000-0000-server",""" +
            """"sync_timestamp":"2026-10-18T12:00:00Z","active_peers":[],"entries":[],""" +
            """"collection_entries":[],"collection_generators":[],"consumption_log":[],""" +
            """"comparisons":[],"tombstones":[]}"""
}
