package com.grayvines.roche.data

import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.TOMBSTONE_ENTITY_FEED
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.deterministicItemId
import com.grayvines.roche.core.feedNaturalKey
import com.grayvines.roche.data.feeds.commitAntennaPodBackupWithOutcome
import com.grayvines.roche.data.feeds.previewAntennaPodBackup
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryContentPreviewRow
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RepositoryStampRow
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.model.FeedType
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AntennaPodDryRunRollbackTest {
    @TempDir lateinit var tempDir: File

    private data class RoomDbStateSnapshot(
        val feedSources: List<FeedSourceEntity>,
        val entries: List<EntryEntity>,
        val entryIdentifiers: List<EntryIdentifierEntity>,
        val entryStates: List<EntryStateEntity>,
        val entryContents: List<EntryContentPreviewRow>,
        val consumedEntryIds: List<String>,
        val collectionSpecs: List<CollectionSpecEntity>,
        val collectionEntries: List<CollectionEntryEntity>,
        val tombstones: List<TombstoneEntity>,
        val localHlc: String?,
        val repositoryStamp: RepositoryStampRow,
        val entryFtsHits: Int,
        val contentFtsHits: Int,
    )

    private suspend fun snapshotRoomDbState(dao: RocheDao): RoomDbStateSnapshot {
        val entries = dao.getAllEntries().sortedBy { it.id }
        val entryIds = entries.map { it.id }
        val identifiers =
            if (entryIds.isEmpty()) emptyList() else dao.getIdentifiersForEntries(entryIds)
        return RoomDbStateSnapshot(
            feedSources = dao.getAllFeedSources().sortedBy { it.collectionId },
            entries = entries,
            entryIdentifiers = identifiers,
            entryStates = dao.getAllEntryStates().sortedBy { it.entryId },
            entryContents = dao.getAllEntryContentPreviews().sortedBy { it.entryId },
            consumedEntryIds =
                if (entryIds.isEmpty()) {
                    emptyList()
                } else {
                    dao.getConsumedEntryIdsIn(entryIds).sorted()
                },
            collectionSpecs = dao.getAllCollectionSpecs().sortedBy { it.collectionId },
            collectionEntries =
                dao.getAllCollectionEntries()
                    .sortedWith(compareBy({ it.collectionId }, { it.entryId })),
            tombstones =
                dao.getAllTombstones().sortedWith(compareBy({ it.entityType }, { it.naturalKey })),
            localHlc = dao.getLocalSyncFlag(FLAG_LOCAL_HLC),
            repositoryStamp = dao.getRepositoryStamp(),
            entryFtsHits = dao.searchEntryFtsSnippets("archived*").size,
            contentFtsHits = dao.searchContentFtsSnippets("notes*").size,
        )
    }

    @Test
    fun `preview rolls back all Room tables HLC clock and FTS index with exact commit parity`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                val backup = buildFullRichAntennaPodFixture(File(tempDir, "rollback-parity.db"))
                env.repository.catalog.ensureSystemSeeded()

                // Seed pre-existing feed (placeholder title -> healed on import), queued episode
                // (finished by backup -> pruned in-tx), and a deleted-feed tombstone (cleared
                // in-tx) so dry-run exercises every insert, update, and delete code path.
                val techFeedUrl = "https://tech.example.com/feed.xml"
                val techFeedId = deterministicFeedId(techFeedUrl)
                val ep104Id = deterministicItemId(techFeedUrl, "https://tech.example.com/ep104")
                dao.upsertFeed(
                    FeedRow(
                        id = techFeedId,
                        title = techFeedUrl,
                        url = techFeedUrl,
                        feedType = FeedType.PODCAST.wireValue,
                    ),
                    markDirty = false,
                )
                dao.upsertItem(
                    InboxItemRow(
                        id = ep104Id,
                        feedId = techFeedId,
                        feedTitle = techFeedUrl,
                        title = "Ep 104 Finished",
                        url = "https://tech.example.com/ep104",
                        author = null,
                        summary = null,
                        contentText = null,
                        contentHtml = null,
                        contentType = "audio",
                        status = "unread",
                        isFavorite = false,
                        isCachedOffline = false,
                        publishedAt = "2025-06-15T00:00:00.000Z",
                        createdAt = "2025-06-15T00:00:00.000Z",
                        readProgress = 0.0,
                        thumbnailMediaId = null,
                        duration = "10:00",
                        audioUrl = "https://cdn.tech.example.com/ep104.mp3",
                    ),
                    markDirty = false,
                )
                env.repository.audioQueue.enqueue(ep104Id, AudioQueuePlacement.END)
                val archivedFeedUrl = "https://archived.example.com/rss.xml"
                dao.upsertTombstone(
                    TombstoneEntity(
                        entityType = TOMBSTONE_ENTITY_FEED,
                        naturalKey = feedNaturalKey(archivedFeedUrl),
                        deletedAt = "2025-06-01T00:00:00.000Z",
                        hlc = "001700000000000-0000-seed",
                        isLocalDirty = true,
                    )
                )

                // Pin FLAG_LOCAL_HLC to a past timestamp so any leaked tickInTx would jump it.
                dao.deleteLocalSyncFlag(FLAG_LOCAL_HLC)
                val beforeHlc =
                    PersistedHlcClock.tick(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        nodeId = TEST_NODE_ID,
                        nowMs = BASE_HLC_MS,
                    )
                val before = snapshotRoomDbState(dao)
                assertEquals(beforeHlc, before.localHlc)
                assertEquals(0, before.entryFtsHits)
                assertEquals(0, before.contentFtsHits)

                val preview1 = previewAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS)
                assertTrue(preview1.dryRun)
                assertEquals(3, preview1.feedsCreated)
                assertEquals(1, preview1.feedsMatched)
                assertEquals(1, preview1.feedsUpdated)
                assertEquals(7, preview1.episodesCreated)
                assertEquals(1, preview1.episodesUpdated)
                assertEquals(3, preview1.finishedLogged)
                assertEquals(2, preview1.favoritesAdded)
                assertEquals(2, preview1.chaptersImported)
                assertEquals(3, preview1.queueItemsRestored)
                assertEquals(before, snapshotRoomDbState(dao))

                // Repeated previews stay identical and leave the database completely untouched.
                val preview2 = previewAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS)
                assertEquals(preview1, preview2)
                assertEquals(before, snapshotRoomDbState(dao))

                // Next real HLC tick at BASE_HLC_MS increments counter 0 -> 1 without any jump.
                val nextHlcAfterPreview =
                    PersistedHlcClock.tick(
                        dao = dao,
                        writeLock = env.database.writeLock,
                        nodeId = TEST_NODE_ID,
                        nowMs = BASE_HLC_MS,
                    )
                val parsedNext = HlcTimestamp.parse(nextHlcAfterPreview)!!
                assertEquals(BASE_HLC_MS, parsedNext.wallMs)
                assertEquals(1, parsedNext.counter)

                // Subsequent commit matches dry-run report identically and persists changes.
                val committed =
                    commitAntennaPodBackupWithOutcome(
                        database = env.database,
                        backupFile = backup,
                        nodeId = TEST_NODE_ID,
                        nowMs = FIXED_NOW_MS,
                    )
                assertTrue(committed.mutated)
                assertEquals(preview1.copy(dryRun = false), committed.report)
                assertTrue(dao.getLocalSyncFlag(FLAG_LOCAL_HLC)!! > nextHlcAfterPreview)
                assertTrue(dao.searchEntryFtsSnippets("archived*").isNotEmpty())
                assertTrue(dao.searchContentFtsSnippets("notes*").isNotEmpty())
            } finally {
                env.close()
            }
        }

    @Test
    fun `preview does not emit spurious Room stamp or domain stream invalidations`() = runTest {
        val env = TestRocheEnv(tempDir)
        val stampChannel = Channel<RepositoryStampRow>(Channel.UNLIMITED)
        val feedsChannel = Channel<FeedsDomainData>(Channel.UNLIMITED)
        env.repository.catalog.ensureSystemSeeded()
        val stampJob =
            launch(Dispatchers.Default) {
                env.database.dao().observeRepositoryStamp().collect { stampChannel.send(it) }
            }
        val feedsJob =
            launch(Dispatchers.Default) {
                env.repository.domainStreams.feeds.collect { feedsChannel.send(it) }
            }
        try {
            val backup = buildFullRichAntennaPodFixture(File(tempDir, "invalidation-check.db"))
            val initialStamp =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) { stampChannel.receive() }
                }
            val initialFeeds =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) { feedsChannel.receive() }
                }
            assertEquals(1, env.repository.domainStreams.feedsLoadCount.get())

            val preview = previewAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS)
            assertTrue(preview.dryRun)
            assertEquals(4, preview.feedsCreated)

            // Trigger Room's invalidation tracker via an unrelated table write to prove
            // room_table_modification_log rolled back all rolled-back feed/entry/revision flags.
            env.database.inWriteTx {
                env.database
                    .syncDao()
                    .upsertLocalSyncFlag(LocalSyncFlagEntity("dry_run_probe", "1"))
            }

            val spuriousStamp =
                withContext(Dispatchers.Default) {
                    withTimeoutOrNull(NO_EMISSION_WINDOW_MS) { stampChannel.receive() }
                }
            val spuriousFeeds =
                withContext(Dispatchers.Default) {
                    withTimeoutOrNull(NO_EMISSION_WINDOW_MS) { feedsChannel.receive() }
                }
            assertNull(spuriousStamp)
            assertNull(spuriousFeeds)
            assertEquals(1, env.repository.domainStreams.feedsLoadCount.get())

            // Confirm the live collectors DO receive invalidation immediately on real commit.
            val committed =
                commitAntennaPodBackupWithOutcome(env.database, backup, nowMs = FIXED_NOW_MS).report
            assertEquals(preview.copy(dryRun = false), committed)
            val committedStamp =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) { stampChannel.receive() }
                }
            val committedFeeds =
                withContext(Dispatchers.Default) {
                    withTimeout(ASYNC_TIMEOUT_MS) { feedsChannel.receive() }
                }
            assertNotEquals(initialStamp, committedStamp)
            assertTrue(committedFeeds.feeds.size > initialFeeds.feeds.size)
        } finally {
            stampJob.cancelAndJoin()
            feedsJob.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun `preview on unseeded empty database rolls back system collections and matches commit`() =
        runTest {
            val env = TestRocheEnv(tempDir)
            try {
                val dao = env.database.dao()
                val backup = buildFullRichAntennaPodFixture(File(tempDir, "empty-db-preview.db"))
                val before = snapshotRoomDbState(dao)
                assertTrue(before.entries.isEmpty())
                assertTrue(before.collectionSpecs.isEmpty())
                assertNull(before.localHlc)

                val preview = previewAntennaPodBackup(env.database, backup, nowMs = FIXED_NOW_MS)
                assertTrue(preview.dryRun)
                assertEquals(4, preview.feedsCreated)
                assertEquals(8, preview.episodesCreated)
                assertEquals(2, preview.favoritesAdded)
                assertEquals(3, preview.queueItemsRestored)
                assertEquals(before, snapshotRoomDbState(dao))

                val committed =
                    commitAntennaPodBackupWithOutcome(env.database, backup, nowMs = FIXED_NOW_MS)
                        .report
                assertEquals(preview.copy(dryRun = false), committed)
            } finally {
                env.close()
            }
        }

    private companion object {
        private const val TEST_NODE_ID = "android-dryrun-test"
        private const val BASE_HLC_MS = 1_700_000_000_000L
        private const val FIXED_NOW_MS = 1_750_200_000_000L
        private const val ASYNC_TIMEOUT_MS = 5_000L
        private const val NO_EMISSION_WINDOW_MS = 150L
    }
}
