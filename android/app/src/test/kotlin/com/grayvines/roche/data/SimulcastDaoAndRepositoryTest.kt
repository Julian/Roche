package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryLinkEntity
import com.grayvines.roche.data.local.FeedLinkEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.MIGRATION_25_26
import com.grayvines.roche.data.local.MIGRATION_26_27
import com.grayvines.roche.data.local.MIGRATION_27_28
import com.grayvines.roche.data.local.MIGRATION_28_29
import com.grayvines.roche.data.local.MIGRATION_29_30
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.deleteFeedPreservingHistory
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.rewriteLinksForMergedEntry
import com.grayvines.roche.data.local.updateFeedShowInInboxGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.EntryLinkOrigin
import com.grayvines.roche.model.FeedLinkOrigin
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.LinkStatus
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SimulcastDaoAndRepositoryTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `MIGRATION_25_26 creates simulcast link tables, feed_sources FKs, and narrowed triggers`() =
        runTest {
            val dbFile = File(tempDir, "migration_25_26.db")
            seedV25DatabaseOnDisk(dbFile)

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addMigrations(
                        MIGRATION_25_26,
                        MIGRATION_26_27,
                        MIGRATION_27_28,
                        MIGRATION_28_29,
                        MIGRATION_29_30,
                    )
                    .addCallback(RocheDatabase.schemaCallback())
                    .build()
            try {
                val dao = db.dao()
                seedPodcastAndYoutubeFixtures(dao, podcastShowInInbox = true)
                val stampBefore = dao.getRepositoryStamp()

                dao.upsertFeedLink(
                    FeedLinkEntity(
                        feedAId = FEED_POD,
                        feedBId = FEED_YT,
                        status = LinkStatus.LINKED.wireValue,
                        origin = FeedLinkOrigin.MANUAL.wireValue,
                        staticVideoFeedId = FEED_YT,
                        createdAt = "2026-12-01T12:00:00Z",
                        updatedAt = "2026-12-01T12:00:00Z",
                        hlc = "1000-0-n1",
                        isLocalDirty = true,
                    )
                )
                val stampAfterFeedInsert = dao.getRepositoryStamp()
                assertTrue(stampAfterFeedInsert.feedLinksStamp > stampBefore.feedLinksStamp)

                // Clearing only is_local_dirty must NOT bump table_revisions.
                dao.markFeedLinksCleanByCompositeKeys(
                    listOf("$FEED_POD\u001F$FEED_YT\u001F1000-0-n1")
                )
                assertEquals(
                    stampAfterFeedInsert.feedLinksStamp,
                    dao.getRepositoryStamp().feedLinksStamp,
                )

                dao.upsertEntryLink(
                    EntryLinkEntity(
                        entryAId = ENTRY_POD,
                        entryBId = ENTRY_YT,
                        status = LinkStatus.LINKED.wireValue,
                        origin = EntryLinkOrigin.MANUAL.wireValue,
                        confidence = 1.0,
                        createdAt = "2026-12-01T12:00:00Z",
                        updatedAt = "2026-12-01T12:00:00Z",
                        hlc = "1001-0-n1",
                        isLocalDirty = true,
                    )
                )
                val stampAfterEntryInsert = dao.getRepositoryStamp()
                assertTrue(stampAfterEntryInsert.entryLinksStamp > stampBefore.entryLinksStamp)

                dao.markEntryLinksCleanByCompositeKeys(
                    listOf("$ENTRY_POD\u001F$ENTRY_YT\u001F1001-0-n1")
                )
                assertEquals(
                    stampAfterEntryInsert.entryLinksStamp,
                    dao.getRepositoryStamp().entryLinksStamp,
                )
                assertTrue(dao.getDirtyFeedLinks().isEmpty())
                assertTrue(dao.getDirtyEntryLinks().isEmpty())
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }
        }

    @Test
    fun `linkEntries performs 3-way clique closure, symmetric unlink, non-destructive split, and BFS cap`() =
        runTest {
            val env = TestRocheEnv(tempDir, "simulcast_clique.preferences_pb")
            try {
                val dao = env.database.dao()
                seedThreeWayFixtures(dao)

                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_YT)
                env.repository.simulcast.linkEntries(ENTRY_YT, ENTRY_ART)

                val podSiblings =
                    dao.getLinkedSiblingsForEntry(ENTRY_POD).mapTo(HashSet()) { it.siblingId }
                assertEquals(setOf(ENTRY_YT, ENTRY_ART), podSiblings)
                val artSiblings =
                    dao.getLinkedSiblingsForEntry(ENTRY_ART).mapTo(HashSet()) { it.siblingId }
                assertEquals(setOf(ENTRY_POD, ENTRY_YT), artSiblings)

                // M4: Unlinking YT from POD in a 3-node clique cleanly removes YT from ALL peers.
                assertTrue(env.repository.simulcast.unlinkEntryPair(ENTRY_POD, ENTRY_YT))
                assertTrue(dao.getLinkedSiblingsForEntry(ENTRY_YT).isEmpty())
                assertEquals(
                    listOf(ENTRY_ART),
                    dao.getLinkedSiblingsForEntry(ENTRY_POD).map { it.siblingId },
                )
                assertEquals(
                    LinkStatus.REJECTED.wireValue,
                    dao.getEntryLink(ENTRY_POD, ENTRY_YT)?.status,
                )
                assertEquals(
                    LinkStatus.REJECTED.wireValue,
                    dao.getEntryLink(ENTRY_ART, ENTRY_YT)?.status,
                )

                // Auto-origin link cannot override an explicit rejection.
                assertThrows(IllegalStateException::class.java) {
                    runBlocking {
                        env.repository.simulcast.linkEntries(
                            ENTRY_POD,
                            ENTRY_YT,
                            origin = EntryLinkOrigin.AUTO_MATCH,
                        )
                    }
                }

                // Linking YT with ART manually must NOT override rejected POD <-> YT during
                // closure.
                env.repository.simulcast.linkEntries(ENTRY_YT, ENTRY_ART)
                assertEquals(
                    LinkStatus.REJECTED.wireValue,
                    dao.getEntryLink(ENTRY_POD, ENTRY_YT)?.status,
                )

                // Split YT from group cleanly rejects incident active edges.
                assertEquals(1, env.repository.simulcast.splitEntryFromGroup(ENTRY_YT))
                assertTrue(dao.getLinkedSiblingsForEntry(ENTRY_YT).isEmpty())

                // B8: Bounded connected-component BFS cap rejects joining 2-hop chains beyond 6.
                seedExtraArticles(dao, count = 5)
                // Build a 4-node chain (raw non-clique edges) + 3-node chain = 7 > MAX(6).
                dao.upsertEntryLinks(
                    listOf(
                        rawLinkedEdge("extra-1", "extra-2"),
                        rawLinkedEdge("extra-2", "extra-3"),
                        rawLinkedEdge("extra-3", "extra-4"),
                    )
                )
                env.repository.simulcast.linkEntries(ENTRY_POD, "extra-5")
                // Now {POD, ART, extra-5} (size 3) + {extra-1..extra-4} (size 4) = 7 > 6!
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { env.repository.simulcast.linkEntries(ENTRY_POD, "extra-1") }
                }
            } finally {
                env.close()
            }
        }

    @Test
    fun `global inbox dedup, format filters (all 5), Q2 suppression, manual Want, and soft-delete exclusion`() =
        runTest {
            val env = TestRocheEnv(tempDir, "simulcast_inbox_sql.preferences_pb")
            try {
                val dao = env.database.dao()
                seedFourWayFixtures(dao, podcastShowInInbox = true)
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_YT)
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_ART)
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_PAPER)

                // Global Inbox shows ONLY the highest-priority primary (podcast_episode).
                assertEquals(listOf(ENTRY_POD), dao.getVisibleUnreadInboxIds("all", 50))
                assertEquals(1, dao.countVisibleUnreadInboxItems())

                // B4: ALL 5 format capability filters match via linked siblings in SQL AND
                // in-memory!
                assertEquals(listOf(ENTRY_POD), dao.getVisibleUnreadInboxIds("videos", 50))
                assertEquals(listOf(ENTRY_POD), dao.getVisibleUnreadInboxIds("podcasts", 50))
                assertEquals(listOf(ENTRY_POD), dao.getVisibleUnreadInboxIds("audio", 50))
                assertEquals(listOf(ENTRY_POD), dao.getVisibleUnreadInboxIds("articles", 50))
                assertEquals(listOf(ENTRY_POD), dao.getVisibleUnreadInboxIds("papers", 50))

                val hydrated = dao.loadAllPreviewItemsForTest().associateBy { it.id }
                val podPreview = hydrated[ENTRY_POD]!!
                val ytPreview = hydrated[ENTRY_YT]!!
                assertEquals(3, podPreview.linkedCount)
                assertFalse(podPreview.hasLinkedAudio)
                assertTrue(podPreview.hasLinkedVideo)
                assertTrue(podPreview.hasLinkedArticle)
                assertTrue(podPreview.hasLinkedPaper)
                assertFalse(podPreview.isShadowedInGlobalInbox)
                assertTrue(ytPreview.hasLinkedAudio)
                assertTrue(ytPreview.hasLinkedPodcast)
                assertTrue(ytPreview.isShadowedInGlobalInbox)

                val podEntry = toInboxEntry(podPreview, emptyList())
                assertTrue(podEntry.hasDualAudioVideoFormat)
                assertTrue(matchesInboxFormatFilter(podEntry, InboxFormatFilter.VIDEOS))
                assertTrue(matchesInboxFormatFilter(podEntry, InboxFormatFilter.ARTICLES))
                assertTrue(matchesInboxFormatFilter(podEntry, InboxFormatFilter.PAPERS))
                assertTrue(matchesInboxFormatFilter(podEntry, InboxFormatFilter.PODCASTS))

                // Per-feed view does NOT shadow YouTube or Article!
                assertEquals(
                    listOf(ENTRY_YT),
                    dao.getFeedScopedInboxIds(FEED_YT, "unread", "all", 50),
                )
                assertEquals(
                    listOf(ENTRY_ART),
                    dao.getFeedScopedInboxIds(FEED_ART, "unread", "all", 50),
                )
                val feedStats = dao.getFeedStats().associateBy { it.id }
                assertEquals(1, feedStats[FEED_YT]?.unreadCount)
                assertEquals(1, feedStats[FEED_ART]?.unreadCount)
                assertEquals(1, feedStats[FEED_POD]?.unreadCount)
            } finally {
                env.close()
            }
        }

    @Test
    fun `B3 Q2 hidden podcast suppresses YT, manual Want does NOT shadow YT, soft-deleted sibling is excluded`() =
        runTest {
            val env = TestRocheEnv(tempDir, "simulcast_b3_q2.preferences_pb")
            try {
                val dao = env.database.dao()
                seedPodcastAndYoutubeFixtures(dao, podcastShowInInbox = false)
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_YT)

                // Q2: Hidden podcast (inboxState = 'unread', live feed source) suppresses YT in
                // Global Inbox.
                assertTrue(dao.getVisibleUnreadInboxIds("all", 50).isEmpty())
                assertEquals(0, dao.countVisibleUnreadInboxItems())
                assertEquals(
                    listOf(ENTRY_YT),
                    dao.getFeedScopedInboxIds(FEED_YT, "unread", "all", 50),
                )

                // Soft-delete podcast -> YT is immediately unshadowed and linkedCount drops to 0!
                val podState = dao.getEntryStateById(ENTRY_POD)!!
                dao.upsertEntryState(podState.copy(inboxState = "deleted"))
                assertEquals(listOf(ENTRY_YT), dao.getVisibleUnreadInboxIds("all", 50))
                assertEquals(1, dao.countVisibleUnreadInboxItems())
                assertEquals(0, dao.getItemById(ENTRY_YT)!!.linkedCount)
                assertTrue(dao.getLinkedSiblingsForEntry(ENTRY_YT).isEmpty())

                // B3: Manually saved Want article (inboxState = 'none', no feed source) linked to
                // YT
                // has lower rank (article=1 < video=3), but MUST NOT shadow YT in Global Inbox!
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "manual-want-article",
                        feedId = null,
                        feedTitle = "Saved Link",
                        title = "Manual Saved Companion",
                        url = "https://manual.example.com/companion",
                        contentType = "article",
                        entryKind = "article",
                        inboxState = "none",
                    ),
                    markDirty = false,
                )
                env.repository.simulcast.linkEntries("manual-want-article", ENTRY_YT)
                assertEquals(listOf(ENTRY_YT), dao.getVisibleUnreadInboxIds("all", 50))
                assertEquals(1, dao.countVisibleUnreadInboxItems())
            } finally {
                env.close()
            }
        }

    @Test
    fun `M6 starred YouTube is not hidden by unstarred podcast and in-progress deduplicates linked siblings`() =
        runTest {
            val env = TestRocheEnv(tempDir, "simulcast_m6.preferences_pb")
            try {
                val dao = env.database.dao()
                seedPodcastAndYoutubeFixtures(dao, podcastShowInInbox = true)
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_YT)

                // Star ONLY the YouTube video (higher-rank podcast is NOT starred).
                env.repository.inbox.toggleStar(ENTRY_YT, targetFavorite = true)
                assertEquals(listOf(ENTRY_YT), dao.getVisibleStarredInboxIds("all", 50))
                // N2: Dismiss All on Global Starred must also include the visible starred YouTube!
                assertEquals(
                    listOf(ENTRY_YT),
                    findMatchingUnreadIdsInDao(
                        dao = dao,
                        filter = InboxFilter.STARRED,
                        formatFilter = InboxFormatFilter.ALL,
                        selectedFeedId = null,
                        selectedTag = null,
                        searchQuery = "",
                        optimisticFavorites = emptyMap(),
                    ),
                )

                // Star the podcast too -> Starred deduplicates to the primary (podcast).
                env.repository.inbox.toggleStar(ENTRY_POD, targetFavorite = true)
                assertEquals(listOf(ENTRY_POD), dao.getVisibleStarredInboxIds("all", 50))
                assertNotNull(dao.getCollectionEntry(STARRED_COLLECTION_ID, ENTRY_YT))

                // Set both Podcast (newer interaction) and YouTube to partial progress -> only 1
                // in-progress!
                dao.upsertEntryState(
                    dao.getEntryStateById(ENTRY_POD)!!.copy(
                        progress = 0.45,
                        interactionUpdatedAt = "2026-12-03T12:00:00Z",
                    )
                )
                dao.upsertEntryState(
                    dao.getEntryStateById(ENTRY_YT)!!.copy(
                        progress = 0.30,
                        interactionUpdatedAt = "2026-12-03T10:00:00Z",
                    )
                )
                assertEquals(listOf(ENTRY_POD), dao.getInProgressReaderEntryIds(20))
            } finally {
                env.close()
            }
        }

    @Test
    fun `group triage Finish evicts Up Next without duplicate logs, Unfinish restores, Dismiss is non-destructive`() =
        runTest {
            val env = TestRocheEnv(tempDir, "simulcast_triage.preferences_pb")
            try {
                val dao = env.database.dao()
                seedPodcastAndYoutubeFixtures(dao, podcastShowInInbox = true)
                env.repository.simulcast.linkEntries(ENTRY_POD, ENTRY_YT)

                env.repository.catalog.ensureSystemSeeded()
                env.database.inWriteTx {
                    dao.enqueueAudioEntryInTx(ENTRY_POD, nodeId = "test-peer")
                    dao.upsertCollectionEntry(
                        CollectionEntryEntity(
                            collectionId = WANT_TO_READ_COLLECTION_ID,
                            entryId = ENTRY_YT,
                            position = 1.0,
                            addedAt = "2026-12-01T10:00:00Z",
                            hlc = "100-0-test",
                            isLocalDirty = false,
                        )
                    )
                }
                assertTrue(ENTRY_POD in dao.getAudioQueueEntryIds())
                assertNotNull(dao.getCollectionEntry(WANT_TO_READ_COLLECTION_ID, ENTRY_YT))

                // Finishing YT finishes the group and evicts Podcast from Up Next + YT from Want!
                val firstResult = env.repository.inbox.markFeedItemFinished(ENTRY_YT)
                assertNotNull(firstResult)
                assertTrue(dao.getAudioQueueEntryIds().isEmpty())
                assertNull(dao.getCollectionEntry(WANT_TO_READ_COLLECTION_ID, ENTRY_YT))
                assertTrue(dao.getItemById(ENTRY_POD)!!.isFinished)
                assertTrue(dao.getItemById(ENTRY_YT)!!.isFinished)
                assertEquals(listOf(ENTRY_POD), dao.getVisibleFinishedInboxIds("all", 50))
                assertEquals(0, dao.countVisibleUnreadInboxItems())

                // Calling Finish again on Podcast must NOT create a duplicate consumed log!
                assertNotNull(env.repository.inbox.markFeedItemFinished(ENTRY_POD))
                val consumedLogs = dao.getConsumedLogsForEntries(listOf(ENTRY_POD, ENTRY_YT))
                assertEquals(1, consumedLogs.size)

                // N3: Restoring status with wasFinished=true when a sibling already has a consumed
                // log must NOT synthesize a duplicate consumed log.
                env.repository.inbox.restoreStatus(
                    itemId = ENTRY_POD,
                    status = ItemStatus.ARCHIVED,
                    wasFinished = true,
                    previousProgress = 1.0,
                )
                assertEquals(1, dao.getConsumedLogsForEntries(listOf(ENTRY_POD, ENTRY_YT)).size)

                // Unfinish from Podcast side clears group consumed state.
                assertTrue(env.repository.inbox.unfinishFeedItem(ENTRY_POD))
                assertFalse(dao.getItemById(ENTRY_POD)!!.isFinished)
                assertFalse(dao.getItemById(ENTRY_YT)!!.isFinished)
                assertEquals(1, dao.countVisibleUnreadInboxItems())

                // Dismiss YouTube ONLY: Podcast's own entry_state stays unread; splitting restores
                // Podcast!
                assertNotNull(
                    env.repository.inbox.setArchiveStateWithSnapshot(ENTRY_YT, archived = true)
                )
                assertEquals(ItemStatus.ARCHIVED.wireValue, dao.getItemById(ENTRY_POD)!!.status)
                assertEquals(ItemStatus.ARCHIVED.wireValue, dao.getItemById(ENTRY_YT)!!.status)
                assertEquals("unread", dao.getEntryStateById(ENTRY_POD)!!.inboxState)
                assertEquals("dismissed", dao.getEntryStateById(ENTRY_YT)!!.inboxState)
                assertEquals(0, dao.countVisibleUnreadInboxItems())

                // Mark New from Podcast side clears dismissed across the group!
                assertNotNull(
                    env.repository.inbox.setArchiveStateWithSnapshot(ENTRY_POD, archived = false)
                )
                assertEquals("unread", dao.getEntryStateById(ENTRY_YT)!!.inboxState)
                assertEquals(1, dao.countVisibleUnreadInboxItems())

                // Dismiss YouTube again, then Split -> Podcast immediately becomes New again!
                assertNotNull(
                    env.repository.inbox.setArchiveStateWithSnapshot(ENTRY_YT, archived = true)
                )
                env.repository.simulcast.splitEntryFromGroup(ENTRY_YT)
                assertEquals(ItemStatus.UNREAD.wireValue, dao.getItemById(ENTRY_POD)!!.status)
                assertEquals(ItemStatus.ARCHIVED.wireValue, dao.getItemById(ENTRY_YT)!!.status)
                assertEquals(listOf(ENTRY_POD), dao.getVisibleUnreadInboxIds("all", 50))
                assertFalse(
                    matchesInboxFilter(
                        toInboxEntry(dao.getItemById(ENTRY_YT)!!, emptyList()),
                        InboxFilter.UNREAD,
                    )
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `M1 feed link CRUD, deleteFeedPreservingHistory cleans feed_links, and rewriteLinksForMergedEntry`() =
        runTest {
            val env = TestRocheEnv(tempDir, "simulcast_feed_links.preferences_pb")
            try {
                val dao = env.database.dao()
                seedThreeWayFixtures(dao)

                val created =
                    env.repository.simulcast.linkFeeds(
                        feedAId = FEED_YT,
                        feedBId = FEED_POD,
                        staticVideoFeedId = FEED_YT,
                    )
                assertEquals(FEED_POD, created.feedAId)
                assertEquals(FEED_YT, created.feedBId)
                assertEquals(FEED_YT, created.staticVideoFeedId)
                assertEquals(
                    1,
                    env.repository.simulcast.loadFeedLinksOverview(emptyList()).links.size,
                )

                // B1: Updating feed_sources via upsertFeedSource / upsertFeed /
                // updateFeedShowInInboxGraph MUST NOT cascade-delete or null out feed_links!
                val podSource = dao.getFeedSourceById(FEED_POD)!!
                val ytSource = dao.getFeedSourceById(FEED_YT)!!
                dao.upsertFeedSource(podSource.copy(lastPolledAt = "2026-12-02T01:00:00Z"))
                dao.upsertFeedSource(ytSource.copy(lastPolledAt = "2026-12-02T01:05:00Z"))
                dao.upsertFeed(
                    FeedRow(
                        id = FEED_YT,
                        title = "Tech Talk YouTube Renamed",
                        url = "https://www.youtube.com/feeds/videos.xml?channel_id=UC_SIMULCAST",
                        feedType = "youtube",
                        showInInbox = true,
                    ),
                    markDirty = false,
                )
                assertTrue(
                    dao.updateFeedShowInInboxGraph(
                        feedId = FEED_POD,
                        showInInbox = false,
                        markDirty = true,
                        nodeId = "test-peer",
                    )
                )
                val preservedLink = dao.getFeedLink(FEED_POD, FEED_YT)
                assertNotNull(preservedLink, "feed_links row was cascade-deleted on feed update!")
                assertEquals(LinkStatus.LINKED.wireValue, preservedLink!!.status)
                assertEquals(FEED_YT, preservedLink.staticVideoFeedId)

                val updated =
                    env.repository.simulcast.updateFeedLink(
                        feedAId = FEED_POD,
                        feedBId = FEED_YT,
                        staticVideoFeedId = null,
                    )
                assertNull(updated.staticVideoFeedId)

                // M1: Give FEED_POD catalog history so deleteFeedPreservingHistory preserves its
                // entries row, and verify feed_links are STILL cleaned up with zero orphans!
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-feed-history",
                        entryId = FEED_POD,
                        ts = "2026-12-01T12:00:00Z",
                        status = "consumed",
                        notes = null,
                        createdAt = "2026-12-01T12:00:00Z",
                        hlc = "100-0-test",
                        isLocalDirty = false,
                    )
                )
                env.database.inWriteTx {
                    dao.deleteFeedPreservingHistory(feedId = FEED_POD, recordTombstones = false)
                }
                assertNotNull(dao.getEntryById(FEED_POD))
                assertNull(dao.getFeedSourceById(FEED_POD))
                assertTrue(dao.getAllFeedLinks().isEmpty())

                // Link ENTRY_ART <-> ENTRY_YT, then simulate merging ENTRY_YT into a live
                // canonical video entry (`entry-z-canon`).
                dao.upsertItem(
                    testSimulcastItemRow(
                        id = "entry-z-canon",
                        feedId = FEED_YT,
                        feedTitle = "Tech Talk YouTube",
                        title = "Episode 42 Canonical Video",
                        url = "https://www.youtube.com/watch?v=canon123456",
                        contentType = "video",
                        entryKind = "video",
                    ),
                    markDirty = false,
                )
                env.repository.simulcast.linkEntries(ENTRY_ART, ENTRY_YT)
                dao.rewriteLinksForMergedEntry(
                    dupId = ENTRY_YT,
                    canonId = "entry-z-canon",
                    nowIso = "2026-12-02T00:00:00Z",
                )
                assertNull(dao.getEntryLink(ENTRY_ART, ENTRY_YT))
                val rewritten = dao.getEntryLink(ENTRY_ART, "entry-z-canon")
                assertNotNull(rewritten)
                assertEquals(LinkStatus.LINKED.wireValue, rewritten!!.status)
            } finally {
                env.close()
            }
        }

    private fun rawLinkedEdge(a: String, b: String): EntryLinkEntity {
        val (first, second) = if (a < b) a to b else b to a
        return EntryLinkEntity(
            entryAId = first,
            entryBId = second,
            status = LinkStatus.LINKED.wireValue,
            origin = EntryLinkOrigin.MANUAL.wireValue,
            confidence = null,
            createdAt = "2026-12-01T10:00:00Z",
            updatedAt = "2026-12-01T10:00:00Z",
            hlc = "100-0-raw",
            isLocalDirty = false,
        )
    }

    private suspend fun seedExtraArticles(dao: RocheDao, count: Int) {
        for (i in 1..count) {
            dao.upsertItem(
                testSimulcastItemRow(
                    id = "extra-$i",
                    feedId = FEED_ART,
                    feedTitle = "Tech Talk Blog",
                    title = "Extra Article $i",
                    url = "https://techtalk.example.com/extra-$i",
                    contentType = "article",
                    entryKind = "article",
                ),
                markDirty = false,
            )
        }
    }

    private suspend fun seedPodcastAndYoutubeFixtures(
        dao: RocheDao,
        podcastShowInInbox: Boolean = true,
    ) {
        dao.upsertFeed(
            FeedRow(
                id = FEED_POD,
                title = "Tech Talk Podcast",
                url = "https://techtalk.example.com/feed.xml",
                feedType = "podcast",
                showInInbox = podcastShowInInbox,
            ),
            markDirty = false,
        )
        dao.upsertFeed(
            FeedRow(
                id = FEED_YT,
                title = "Tech Talk YouTube",
                url = "https://www.youtube.com/feeds/videos.xml?channel_id=UC_SIMULCAST",
                feedType = "youtube",
                showInInbox = true,
            ),
            markDirty = false,
        )
        dao.upsertItem(
            testSimulcastItemRow(
                id = ENTRY_POD,
                feedId = FEED_POD,
                feedTitle = "Tech Talk Podcast",
                title = "Episode 42: SQLite Sync",
                url = "https://techtalk.example.com/ep-42",
                audioUrl = "https://cdn.techtalk.example.com/ep-42.mp3",
                duration = "52:00",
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
                feedTitle = "Tech Talk YouTube",
                title = "Episode 42: SQLite Sync (Video)",
                url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                duration = "52:00",
                contentType = "video",
                entryKind = "video",
                publishedAt = "2026-12-01T10:05:00Z",
            ),
            markDirty = false,
        )
    }

    private suspend fun seedThreeWayFixtures(
        dao: RocheDao,
        podcastShowInInbox: Boolean = true,
    ) {
        seedPodcastAndYoutubeFixtures(dao, podcastShowInInbox = podcastShowInInbox)
        dao.upsertFeed(
            FeedRow(
                id = FEED_ART,
                title = "Tech Talk Blog",
                url = "https://techtalk.example.com/blog.xml",
                feedType = "rss",
                showInInbox = true,
            ),
            markDirty = false,
        )
        dao.upsertItem(
            testSimulcastItemRow(
                id = ENTRY_ART,
                feedId = FEED_ART,
                feedTitle = "Tech Talk Blog",
                title = "Episode 42 Transcript",
                url = "https://techtalk.example.com/blog/ep-42",
                contentType = "article",
                entryKind = "article",
                publishedAt = "2026-12-01T11:00:00Z",
            ),
            markDirty = false,
        )
    }

    private suspend fun seedFourWayFixtures(
        dao: RocheDao,
        podcastShowInInbox: Boolean = true,
    ) {
        seedThreeWayFixtures(dao, podcastShowInInbox = podcastShowInInbox)
        dao.upsertFeed(
            FeedRow(
                id = FEED_PAPER,
                title = "Tech Talk Preprints",
                url = "https://techtalk.example.com/papers.xml",
                feedType = "rss",
                showInInbox = true,
            ),
            markDirty = false,
        )
        dao.upsertItem(
            testSimulcastItemRow(
                id = ENTRY_PAPER,
                feedId = FEED_PAPER,
                feedTitle = "Tech Talk Preprints",
                title = "Episode 42 Paper PDF",
                url = "https://arxiv.org/abs/2612.00042",
                contentType = "pdf",
                entryKind = "paper",
                publishedAt = "2026-12-01T11:30:00Z",
            ),
            markDirty = false,
        )
    }

    private fun seedV25DatabaseOnDisk(dbFile: File) {
        val schemaJson = coreJson.parseToJsonElement(resolveSchemaV25File().readText()).jsonObject
        val databaseObj = schemaJson["database"]!!.jsonObject
        val entities = databaseObj["entities"]!!.jsonArray
        val setupQueries = databaseObj["setupQueries"]!!.jsonArray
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
            conn.execSQL("PRAGMA user_version = 25")
        }
    }

    private fun resolveSchemaV25File(): File {
        val candidates =
            listOf(
                File("schemas/com.grayvines.roche.data.local.RocheDatabase/25.json"),
                File("app/schemas/com.grayvines.roche.data.local.RocheDatabase/25.json"),
                File("android/app/schemas/com.grayvines.roche.data.local.RocheDatabase/25.json"),
            )
        return candidates.firstOrNull(File::isFile)
            ?: error("Could not locate 25.json schema from ${File("").absolutePath}")
    }

    private companion object {
        const val FEED_ART = "feed-a-blog"
        const val FEED_POD = "feed-b-pod"
        const val FEED_YT = "feed-c-yt"
        const val FEED_PAPER = "feed-d-paper"
        const val ENTRY_ART = "entry-a-blog"
        const val ENTRY_POD = "entry-b-pod"
        const val ENTRY_YT = "entry-c-yt"
        const val ENTRY_PAPER = "entry-d-paper"
    }
}
