package com.grayvines.roche.data

import androidx.lifecycle.viewModelScope
import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.data.feeds.buildLocalOpmlXml
import com.grayvines.roche.data.feeds.importOpmlOutlinesInDao
import com.grayvines.roche.data.feeds.parseOpmlDocument
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.ItemTagRow
import com.grayvines.roche.data.local.MIGRATION_21_22
import com.grayvines.roche.data.local.MIGRATION_22_23
import com.grayvines.roche.data.local.MIGRATION_23_24
import com.grayvines.roche.data.local.MIGRATION_24_25
import com.grayvines.roche.data.local.MIGRATION_25_26
import com.grayvines.roche.data.local.MIGRATION_26_27
import com.grayvines.roche.data.local.MIGRATION_27_28
import com.grayvines.roche.data.local.MIGRATION_28_29
import com.grayvines.roche.data.local.MIGRATION_29_30
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TagRow
import com.grayvines.roche.data.local.insertItemTag
import com.grayvines.roche.data.local.updateFeedActiveGraph
import com.grayvines.roche.data.local.updateFeedShowInInboxGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertTag
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.ui.inbox.buildInboxScopeBuckets
import com.grayvines.roche.ui.inbox.hasEntriesInCurrentInboxScope
import com.grayvines.roche.ui.shell.InboxUiState
import com.grayvines.roche.ui.shell.MainAction
import com.grayvines.roche.ui.shell.MainScreenSlices
import com.grayvines.roche.ui.shell.MainViewModel
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class FeedShowInInboxTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `MIGRATION_21_22 adds showInInbox defaulting existing feeds to true and persists false`() =
        runTest {
            val dbFile = File(tempDir, "migration_21_22.db")
            seedV21DatabaseOnDisk(dbFile)

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val migratedDb =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(BundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addMigrations(
                        MIGRATION_21_22,
                        MIGRATION_22_23,
                        MIGRATION_23_24,
                        MIGRATION_24_25,
                        MIGRATION_25_26,
                        MIGRATION_26_27,
                        MIGRATION_27_28,
                        MIGRATION_28_29,
                        MIGRATION_29_30,
                    )
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                val dao = migratedDb.dao()
                val legacyFeed = dao.getFeedById("feed-v21")
                assertNotNull(legacyFeed)
                assertTrue(legacyFeed!!.showInInbox)
                assertTrue(dao.getFeedSourceById("feed-v21")!!.showInInbox)

                dao.upsertFeed(
                    FeedRow(
                        id = "feed-v22-hidden",
                        title = "Hidden V22 Feed",
                        url = "https://hidden-v22.example.com/rss.xml",
                        feedType = "rss",
                        showInInbox = false,
                    )
                )
                val insertedHidden = dao.getFeedById("feed-v22-hidden")
                assertNotNull(insertedHidden)
                assertFalse(insertedHidden!!.showInInbox)
                assertFalse(dao.getFeedSourceById("feed-v22-hidden")!!.showInInbox)

                val feedsStampBefore = dao.getRepositoryStamp().feedsStamp
                assertTrue(
                    dao.updateFeedShowInInboxGraph(
                        feedId = "feed-v21",
                        showInInbox = false,
                        markDirty = true,
                        nodeId = "test-peer",
                    )
                )
                assertFalse(dao.getFeedById("feed-v21")!!.showInInbox)
                assertTrue(dao.getRepositoryStamp().feedsStamp > feedsStampBefore)
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                migratedDb.close()
            }
        }

    @Test
    fun `hidden feed excluded from unscoped inbox and counts but visible in feed, tag, multi-feed, and cache invalidates`() =
        runTest {
            val env = TestRocheEnv(tempDir, "show_in_inbox_projections.preferences_pb")
            try {
                val dao = env.database.dao()
                seedVisibleHiddenAndMultiFeedGraph(dao)

                val initialSnap = env.repository.loadTestWorkspaceSnapshot()
                assertProjectionForHiddenFeed(initialSnap)

                val hiddenFeed = initialSnap.feeds.single { it.id == FEED_HIDDEN_ID }
                val onlyHiddenEntries = initialSnap.entries.filter { it.id == ITEM_HIDDEN_ID }
                assertFalse(hasEntriesInCurrentInboxScope(onlyHiddenEntries, null, null))
                assertTrue(hasEntriesInCurrentInboxScope(onlyHiddenEntries, hiddenFeed, null))
                assertTrue(hasEntriesInCurrentInboxScope(onlyHiddenEntries, null, "tech"))

                // Toggling showInInbox immediately propagates via feedsStamp.
                assertTrue(env.repository.feeds.setFeedShowInInbox(FEED_HIDDEN_ID, true).isSuccess)
                val shownSnap =
                    env.repository.observeTestWorkspaceSnapshot().first { snap ->
                        snap.feeds.single { it.id == FEED_HIDDEN_ID }.showInInbox
                    }
                val unhiddenEntry = shownSnap.entries.single { it.id == ITEM_HIDDEN_ID }
                assertTrue(unhiddenEntry.feedShowsInInbox)
                assertTrue(unhiddenEntry.visibleInFeedInbox)
                assertEquals(3, shownSnap.entries.count { it.visibleInFeedInbox && it.isNew })

                assertTrue(env.repository.feeds.setFeedShowInInbox(FEED_HIDDEN_ID, false).isSuccess)
                val rehiddenSnap =
                    env.repository.observeTestWorkspaceSnapshot().first { snap ->
                        !snap.feeds.single { it.id == FEED_HIDDEN_ID }.showInInbox
                    }
                val rehiddenEntry = rehiddenSnap.entries.single { it.id == ITEM_HIDDEN_ID }
                assertFalse(rehiddenEntry.feedShowsInInbox)
                assertFalse(rehiddenEntry.visibleInFeedInbox)
            } finally {
                env.close()
            }
        }

    @Test
    fun `MainViewModel shell unread count excludes hidden feeds and SetFeedShowInInbox updates state`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            val env =
                TestRocheEnv(
                    tempDir,
                    "show_in_inbox_vm.preferences_pb",
                    dispatchers = testDispatchers(testDispatcher),
                )
            var vm: MainViewModel? = null
            try {
                seedVisibleHiddenAndMultiFeedGraph(env.database.dao())
                val model =
                    MainViewModel(repository = env.repository, settingsRepository = env.settings)
                vm = model
                val shellJob = collectInBackground(model.shellState)
                advanceUntilIdle()
                val loadedShell = model.shellState.first { !it.isInitialLoading }
                assertEquals(2, loadedShell.inboxUnreadCount)

                model.dispatch(MainAction.SetFeedShowInInbox(FEED_HIDDEN_ID, showInInbox = true))
                advanceUntilIdle()
                val updatedShell =
                    model.shellState.first {
                        it.inboxUnreadCount == 3 && it.statusBanner == "Showing feed in Inbox"
                    }
                assertEquals(3, updatedShell.inboxUnreadCount)
                assertEquals("Showing feed in Inbox", updatedShell.statusBanner)

                model.dispatch(MainAction.SetFeedShowInInbox(FEED_HIDDEN_ID, showInInbox = false))
                advanceUntilIdle()
                val hiddenShell =
                    model.shellState.first {
                        it.inboxUnreadCount == 2 && it.statusBanner == "Hidden from Inbox"
                    }
                assertEquals(2, hiddenShell.inboxUnreadCount)
                assertEquals("Hidden from Inbox", hiddenShell.statusBanner)
                shellJob.cancel()
            } finally {
                vm?.playerController?.releaseController()
                vm?.let { runBlocking { it.viewModelScopeJob()?.cancelAndJoin() } }
                env.close()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `batch dismiss allUnread excludes hidden feeds while feed-scoped and explicit IDs dismiss hidden feeds`() =
        runTest {
            val env = TestRocheEnv(tempDir, "show_in_inbox_batch_dismiss.preferences_pb")
            try {
                val dao = env.database.dao()
                seedVisibleHiddenAndMultiFeedGraph(dao)

                val inboxSnapshots =
                    env.repository.inbox
                        .archiveBatchWithOutcome(
                            entryIds = emptyList(),
                            feedId = null,
                            allUnread = true,
                        )
                        .snapshots
                assertEquals(
                    setOf(ITEM_VISIBLE_ID, ITEM_MULTI_ID),
                    inboxSnapshots.map { it.itemId }.toSet(),
                )
                assertEquals("archived", dao.getItemById(ITEM_VISIBLE_ID)!!.status)
                assertEquals("archived", dao.getItemById(ITEM_MULTI_ID)!!.status)
                assertEquals("unread", dao.getItemById(ITEM_HIDDEN_ID)!!.status)

                val feedScopedSnapshots =
                    env.repository.inbox
                        .archiveBatchWithOutcome(
                            entryIds = emptyList(),
                            feedId = FEED_HIDDEN_ID,
                            allUnread = false,
                        )
                        .snapshots
                assertEquals(listOf(ITEM_HIDDEN_ID), feedScopedSnapshots.map { it.itemId })
                assertEquals("archived", dao.getItemById(ITEM_HIDDEN_ID)!!.status)

                env.repository.inbox.restoreArchiveSnapshots(feedScopedSnapshots)
                assertEquals("unread", dao.getItemById(ITEM_HIDDEN_ID)!!.status)

                val explicitSnapshots =
                    env.repository.inbox
                        .archiveBatchWithOutcome(
                            entryIds = listOf(ITEM_HIDDEN_ID),
                            feedId = null,
                            allUnread = false,
                        )
                        .snapshots
                assertEquals(listOf(ITEM_HIDDEN_ID), explicitSnapshots.map { it.itemId })
                assertEquals("archived", dao.getItemById(ITEM_HIDDEN_ID)!!.status)
            } finally {
                env.close()
            }
        }

    @Test
    fun `peer sync LWW propagates show_in_inbox and legacy peer omitting show_in_inbox preserves local false`() =
        runTest {
            ManagedTestDatabase().use { peerA ->
                ManagedTestDatabase().use { peerB ->
                    val daoA = peerA.database.dao()
                    val daoB = peerB.database.dao()
                    val feedUrl = "https://sync-inbox.example.com/rss.xml"
                    val feedId = deterministicFeedId(feedUrl)
                    val hlc1 = HlcTimestamp.create(1_800_000_000_000L, 1, "peerA").encode()
                    val hlcLegacyNewer =
                        HlcTimestamp.create(2_500_000_000_000L, 1, "legacyPeer").encode()
                    val hlcStale = HlcTimestamp.create(1_700_000_000_000L, 1, "oldPeer").encode()
                    val hlcModernNewer =
                        HlcTimestamp.create(3_000_000_000_000L, 1, "peerA").encode()

                    daoA.upsertFeed(
                        FeedRow(
                            id = feedId,
                            title = "Synced Feed",
                            url = feedUrl,
                            feedType = "rss",
                            showInInbox = false,
                        ),
                        markDirty = true,
                        hlcOverride = hlc1,
                    )
                    val outgoing =
                        buildTrackedPeerSyncRequest(
                            dao = daoA,
                            config = PeerSyncRequestConfig(peerId = "peerA", deviceName = "Pixel"),
                        )
                    val outFeedDto =
                        outgoing.request.entries.single { it.id == feedId }.feedSource!!
                    assertEquals(false, outFeedDto.showInInbox)
                    val encodedObj =
                        coreJson.parseToJsonElement(
                            coreJson.encodeToString(SyncFeedSourceDto.serializer(), outFeedDto)
                        ) as JsonObject
                    assertEquals(false, encodedObj["show_in_inbox"]?.jsonPrimitive?.booleanOrNull)

                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            PeerSyncResponseDto(
                                serverPeerId = "srv",
                                entries = outgoing.request.entries,
                            ),
                    )
                    assertFalse(daoB.getFeedSourceById(feedId)!!.showInInbox)

                    // Legacy peer omits show_in_inbox even with a newer HLC: local false survives.
                    val legacyFeedDto =
                        coreJson.decodeFromString(
                            SyncFeedSourceDto.serializer(),
                            """{"feed_url":"$feedUrl","source_type":"rss","feed_title":"Synced Feed","poll_interval":60,"hlc":"$hlcLegacyNewer"}""",
                        )
                    assertNull(legacyFeedDto.showInInbox)
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            buildFeedSyncResponse(
                                feedId,
                                "Synced Feed",
                                hlcLegacyNewer,
                                legacyFeedDto,
                            ),
                    )
                    val afterLegacy = daoB.getFeedSourceById(feedId)!!
                    assertFalse(afterLegacy.showInInbox)
                    assertEquals(60, afterLegacy.pollInterval)

                    // Stale modern peer sending show_in_inbox = true loses to newer local HLC.
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            buildFeedSyncResponse(
                                feedId,
                                "Synced Feed",
                                hlcStale,
                                SyncFeedSourceDto(
                                    feedUrl = feedUrl,
                                    sourceType = "rss",
                                    feedTitle = "Synced Feed",
                                    hlc = hlcStale,
                                    showInInbox = true,
                                ),
                            ),
                    )
                    assertFalse(daoB.getFeedSourceById(feedId)!!.showInInbox)

                    // Newer modern peer sending show_in_inbox = true wins via LWW.
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            buildFeedSyncResponse(
                                feedId,
                                "Synced Feed",
                                hlcModernNewer,
                                SyncFeedSourceDto(
                                    feedUrl = feedUrl,
                                    sourceType = "rss",
                                    feedTitle = "Synced Feed",
                                    hlc = hlcModernNewer,
                                    showInInbox = true,
                                ),
                            ),
                    )
                    assertTrue(daoB.getFeedSourceById(feedId)!!.showInInbox)

                    // Outbound sync also explicitly emits show_in_inbox = true (never omitted).
                    val outgoingTrue =
                        buildTrackedPeerSyncRequest(
                            dao = daoB,
                            config = PeerSyncRequestConfig(peerId = "peerB", deviceName = "Pixel"),
                        )
                    val outTrueFeedDto =
                        outgoingTrue.request.entries.single { it.id == feedId }.feedSource!!
                    assertEquals(true, outTrueFeedDto.showInInbox)
                    val encodedTrueObj =
                        coreJson.parseToJsonElement(
                            coreJson.encodeToString(SyncFeedSourceDto.serializer(), outTrueFeedDto)
                        ) as JsonObject
                    assertEquals(
                        true,
                        encodedTrueObj["show_in_inbox"]?.jsonPrimitive?.booleanOrNull,
                    )
                }
            }
        }

    @Test
    fun `OPML round-trip and feed subscription preserve showInInbox false`() = runTest {
        val env = TestRocheEnv(tempDir, "show_in_inbox_opml.preferences_pb")
        try {
            val shownUrl = "https://shown-opml.example.com/feed.xml"
            val hiddenUrl = "https://hidden-opml.example.com/feed.xml"
            val exportedXml =
                buildLocalOpmlXml(
                    listOf(
                        FeedRow(
                            id = deterministicFeedId(shownUrl),
                            title = "Shown Blog",
                            url = shownUrl,
                            feedType = "rss",
                            showInInbox = true,
                        ),
                        FeedRow(
                            id = deterministicFeedId(hiddenUrl),
                            title = "Hidden Blog",
                            url = hiddenUrl,
                            feedType = "rss",
                            showInInbox = false,
                        ),
                    )
                )
            assertTrue(exportedXml.contains("""rocheShowInInbox="false""""))

            val parsed = parseOpmlDocument(exportedXml)
            assertEquals(2, parsed.size)
            assertTrue(parsed.single { it.xmlUrl == shownUrl }.showInInbox)
            assertFalse(parsed.single { it.xmlUrl == hiddenUrl }.showInInbox)

            val dao = env.database.dao()
            assertEquals(2, importOpmlOutlinesInDao(dao, parsed, nodeId = "test-peer"))
            assertTrue(dao.getFeedById(deterministicFeedId(shownUrl))!!.showInInbox)
            assertFalse(dao.getFeedById(deterministicFeedId(hiddenUrl))!!.showInInbox)

            // Reactivating an archived feed via OPML with rocheShowInInbox="false" sets false.
            val shownId = deterministicFeedId(shownUrl)
            dao.updateFeedActiveGraph(
                shownId,
                isActive = false,
                markDirty = true,
                nodeId = "test-peer",
            )
            val rehideXml =
                """<?xml version="1.0" encoding="UTF-8"?><opml version="2.0"><body>""" +
                    """<outline text="Shown Blog" xmlUrl="$shownUrl" rocheShowInInbox="false" />""" +
                    """</body></opml>"""
            assertEquals(
                1,
                importOpmlOutlinesInDao(dao, parseOpmlDocument(rehideXml), nodeId = "test-peer"),
            )
            val reactivated = dao.getFeedById(shownId)!!
            assertTrue(reactivated.isActive)
            assertFalse(reactivated.showInInbox)

            // Direct feed subscription with showInInbox = false stores false.
            val subUrl = "https://direct-hidden.example.com/rss.xml"
            val rssXml =
                """<?xml version="1.0"?><rss version="2.0"><channel><title>Direct Hidden</title></channel></rss>"""
            val subRepo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(statusCode = 200, body = rssXml) },
                )
            val subResult =
                subRepo.feeds.discoverAndSubscribeFeed(inputUrl = subUrl, showInInbox = false)
            assertTrue(subResult.isSuccess)
            assertFalse(dao.getFeedById(deterministicFeedId(subUrl))!!.showInInbox)
        } finally {
            env.close()
        }
    }

    @Test
    fun `reactivating or re-subscribing a hidden feed respects explicit showInInbox vs null`() =
        runTest {
            val env = TestRocheEnv(tempDir, "show_in_inbox_reactivate.preferences_pb")
            try {
                val dao = env.database.dao()
                val feedUrl = "https://reactivate-hidden.example.com/rss.xml"
                val feedId = deterministicFeedId(feedUrl)
                val rssXml =
                    """<?xml version="1.0"?><rss version="2.0"><channel><title>Reactivate Feed</title></channel></rss>"""
                val repo =
                    mockRepository(
                        database = env.database,
                        settings = env.settings,
                        transport = { HttpResponse(statusCode = 200, body = rssXml) },
                    )
                assertTrue(
                    repo.feeds.discoverAndSubscribeFeed(feedUrl, showInInbox = false).isSuccess
                )
                assertFalse(dao.getFeedById(feedId)!!.showInInbox)

                // Pause hidden feed, then reactivate without toggle (showInInbox = null): stays
                // false.
                dao.updateFeedActiveGraph(feedId, isActive = false, markDirty = true)
                assertTrue(
                    repo.feeds.discoverAndSubscribeFeed(feedUrl, showInInbox = null).isSuccess
                )
                val afterNullReactivate = dao.getFeedById(feedId)!!
                assertTrue(afterNullReactivate.isActive)
                assertFalse(afterNullReactivate.showInInbox)

                // Pause hidden feed again, then reactivate with explicit showInInbox = true:
                // becomes true.
                dao.updateFeedActiveGraph(feedId, isActive = false, markDirty = true)
                assertTrue(
                    repo.feeds.discoverAndSubscribeFeed(feedUrl, showInInbox = true).isSuccess
                )
                val afterTrueReactivate = dao.getFeedById(feedId)!!
                assertTrue(afterTrueReactivate.isActive)
                assertTrue(afterTrueReactivate.showInInbox)

                // Re-subscribing an active feed with explicit false hides it; null preserves false.
                assertTrue(
                    repo.feeds.discoverAndSubscribeFeed(feedUrl, showInInbox = false).isSuccess
                )
                assertFalse(dao.getFeedById(feedId)!!.showInInbox)
                assertTrue(
                    repo.feeds.discoverAndSubscribeFeed(feedUrl, showInInbox = null).isSuccess
                )
                assertFalse(dao.getFeedById(feedId)!!.showInInbox)
                assertTrue(
                    repo.feeds.discoverAndSubscribeFeed(feedUrl, showInInbox = true).isSuccess
                )
                assertTrue(dao.getFeedById(feedId)!!.showInInbox)
            } finally {
                env.close()
            }
        }

    private fun assertProjectionForHiddenFeed(snap: TestWorkspaceSnapshot) {
        val visibleFeed = snap.feeds.single { it.id == FEED_VISIBLE_ID }
        val hiddenFeed = snap.feeds.single { it.id == FEED_HIDDEN_ID }
        assertTrue(visibleFeed.showInInbox)
        assertFalse(hiddenFeed.showInInbox)
        assertEquals(1, visibleFeed.unreadCount)
        assertEquals(2, hiddenFeed.unreadCount)

        val visibleEntry = snap.entries.single { it.id == ITEM_VISIBLE_ID }
        val hiddenEntry = snap.entries.single { it.id == ITEM_HIDDEN_ID }
        val multiEntry = snap.entries.single { it.id == ITEM_MULTI_ID }
        assertTrue(visibleEntry.inFeedInbox && visibleEntry.visibleInFeedInbox)
        assertTrue(hiddenEntry.inFeedInbox)
        assertFalse(hiddenEntry.feedShowsInInbox)
        assertFalse(hiddenEntry.visibleInFeedInbox)
        assertEquals(FEED_HIDDEN_ID, multiEntry.feedId)
        assertTrue(multiEntry.inFeedInbox)
        assertTrue(multiEntry.feedShowsInInbox)
        assertTrue(multiEntry.visibleInFeedInbox)

        val unscopedFiltered =
            snap.entries.filter { matchesScope(it, InboxFilter.UNREAD, null, null) }
        assertEquals(setOf(ITEM_VISIBLE_ID, ITEM_MULTI_ID), unscopedFiltered.map { it.id }.toSet())
        val hiddenFeedFiltered =
            snap.entries.filter { matchesScope(it, InboxFilter.UNREAD, null, FEED_HIDDEN_ID) }
        assertEquals(setOf(ITEM_HIDDEN_ID, ITEM_MULTI_ID), hiddenFeedFiltered.map { it.id }.toSet())
        val tagFiltered = snap.entries.filter { matchesScope(it, InboxFilter.UNREAD, "tech", null) }
        assertEquals(setOf(ITEM_VISIBLE_ID, ITEM_HIDDEN_ID), tagFiltered.map { it.id }.toSet())

        val buckets = buildInboxScopeBuckets(snap.entries, InboxFilter.UNREAD)
        assertEquals(
            setOf(ITEM_VISIBLE_ID, ITEM_MULTI_ID),
            buckets.unscopedEntries.map { it.id }.toSet(),
        )
        assertEquals(
            setOf(ITEM_HIDDEN_ID, ITEM_MULTI_ID),
            buckets.entriesByFeedId[FEED_HIDDEN_ID].orEmpty().map { it.id }.toSet(),
        )
        assertEquals(
            setOf(ITEM_VISIBLE_ID, ITEM_HIDDEN_ID),
            buckets.entriesByTag["tech"].orEmpty().map { it.id }.toSet(),
        )

        val staticSlices =
            MainScreenSlices.fromStatic(
                inboxState = InboxUiState(isInitialLoading = false, allEntries = snap.entries)
            )
        assertEquals(2, staticSlices.shellState.value.inboxUnreadCount)
    }

    private suspend fun seedVisibleHiddenAndMultiFeedGraph(dao: RocheDao) {
        dao.upsertFeed(
            FeedRow(
                id = FEED_VISIBLE_ID,
                title = "Visible Feed",
                url = "https://visible.example.com/rss.xml",
                feedType = "rss",
                showInInbox = true,
            )
        )
        dao.upsertFeed(
            FeedRow(
                id = FEED_HIDDEN_ID,
                title = "Hidden Feed",
                url = "https://hidden.example.com/rss.xml",
                feedType = "rss",
                showInInbox = false,
            )
        )
        dao.upsertTag(TagRow(id = "tag-tech", name = "tech"))
        dao.upsertItem(
            sampleItem(
                id = ITEM_VISIBLE_ID,
                feedId = FEED_VISIBLE_ID,
                feedTitle = "Visible Feed",
                url = "https://visible.example.com/post-1",
                createdAt = "2026-06-01T10:00:00Z",
            )
        )
        dao.upsertItem(
            sampleItem(
                id = ITEM_HIDDEN_ID,
                feedId = FEED_HIDDEN_ID,
                feedTitle = "Hidden Feed",
                url = "https://hidden.example.com/post-1",
                createdAt = "2026-06-01T11:00:00Z",
            )
        )
        dao.upsertItem(
            sampleItem(
                id = ITEM_MULTI_ID,
                feedId = FEED_HIDDEN_ID,
                feedTitle = "Hidden Feed",
                url = "https://shared.example.com/multi-post",
                createdAt = "2026-06-01T09:00:00Z",
            )
        )
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = FEED_VISIBLE_ID,
                entryId = ITEM_MULTI_ID,
                addedAt = "2026-06-01T12:00:00Z",
            )
        )
        dao.insertItemTag(ItemTagRow(itemId = ITEM_VISIBLE_ID, tagId = "tag-tech"))
        dao.insertItemTag(ItemTagRow(itemId = ITEM_HIDDEN_ID, tagId = "tag-tech"))
    }

    private fun sampleItem(
        id: String,
        feedId: String,
        feedTitle: String,
        url: String,
        createdAt: String,
    ): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = feedId,
            feedTitle = feedTitle,
            title = "Title $id",
            url = url,
            author = "Author",
            summary = "Summary",
            contentText = null,
            contentHtml = null,
            contentType = "article",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = createdAt,
            createdAt = createdAt,
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
        )

    private fun buildFeedSyncResponse(
        feedId: String,
        title: String,
        hlc: String,
        feedSource: SyncFeedSourceDto,
    ): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "srv",
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = feedId,
                        kind = "publication",
                        title = title,
                        hlc = hlc,
                        feedSource = feedSource,
                    )
                ),
        )

    private fun seedV21DatabaseOnDisk(dbFile: File) {
        val schemaFile = resolveSchemaV21File()
        val root = coreJson.parseToJsonElement(schemaFile.readText()).jsonObject
        val database = root["database"]!!.jsonObject
        val entities = database["entities"]!!.jsonArray
        val setupQueries = database["setupQueries"]!!.jsonArray

        BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
            for (entityEl in entities) {
                val entity = entityEl.jsonObject
                val tableName = entity["tableName"]!!.jsonPrimitive.content
                val createSql =
                    entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", tableName)
                conn.execSQL(createSql)
                val indices = entity["indices"] as? JsonArray
                indices?.forEach { idxEl ->
                    val idxSql =
                        idxEl.jsonObject["createSql"]!!
                            .jsonPrimitive
                            .content
                            .replace("\${TABLE_NAME}", tableName)
                    conn.execSQL(idxSql)
                }
                val triggers = entity["contentSyncTriggers"] as? JsonArray
                triggers?.forEach { trigEl -> conn.execSQL(trigEl.jsonPrimitive.content) }
            }
            for (setupEl in setupQueries) {
                conn.execSQL(setupEl.jsonPrimitive.content)
            }
            conn.execSQL("PRAGMA user_version = 21")
            conn.execSQL(
                "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `metadataJson`, " +
                    "`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`) VALUES " +
                    "('feed-v21', 'publication', 'Legacy V21 Feed', '[]', 'https://v21.example.com/', " +
                    "'{}', '2026-06-01T00:00:00Z', '2026-06-01T00:00:00Z', '001-0-n', 0)"
            )
            conn.execSQL(
                "INSERT INTO `collection_specs` (`collectionId`, `role`) VALUES ('feed-v21', 'feed')"
            )
            conn.execSQL(
                "INSERT INTO `feed_sources` (`collectionId`, `feedUrl`, `sourceType`, `feedTitle`, " +
                    "`pollInterval`, `isActive`, `consecutiveFailures`, `autoDownloadEpisodes`, " +
                    "`skipIntroSecs`, `skipEndingSecs`, `newEpisodesAction`, `includeFilter`, " +
                    "`excludeFilter`, `hlc`, `isLocalDirty`, `includeShorts`, `fetchFullContent`) VALUES " +
                    "('feed-v21', 'https://v21.example.com/rss.xml', 'rss', 'Legacy V21 Feed', " +
                    "30, 1, 0, 0, 0, 0, 'inbox', '', '', '001-0-n', 0, 0, 0)"
            )
        }
    }

    private fun resolveSchemaV21File(): File {
        val candidates =
            listOf(
                File("schemas/com.grayvines.roche.data.local.RocheDatabase/21.json"),
                File("app/schemas/com.grayvines.roche.data.local.RocheDatabase/21.json"),
                File("android/app/schemas/com.grayvines.roche.data.local.RocheDatabase/21.json"),
            )
        return candidates.firstOrNull(File::isFile)
            ?: error("Could not locate 21.json schema from ${File("").absolutePath}")
    }

    private fun MainViewModel.viewModelScopeJob(): Job? = viewModelScope.coroutineContext[Job]

    private companion object {
        private const val FEED_VISIBLE_ID = "feed-visible"
        private const val FEED_HIDDEN_ID = "feed-hidden"
        private const val ITEM_VISIBLE_ID = "item-visible"
        private const val ITEM_HIDDEN_ID = "item-hidden"
        private const val ITEM_MULTI_ID = "item-multi"
    }
}
