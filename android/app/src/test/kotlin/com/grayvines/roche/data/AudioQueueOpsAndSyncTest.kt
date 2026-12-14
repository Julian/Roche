package com.grayvines.roche.data

import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.data.local.AudioQueuePlacement
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.clearAudioQueueInTx
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.moveAudioQueueEntryToEndInTx
import com.grayvines.roche.data.local.removeAudioQueueEntryInTx
import com.grayvines.roche.data.local.reorderAudioQueueInTx
import com.grayvines.roche.data.local.restoreAudioQueueInTx
import com.grayvines.roche.data.local.restoreAudioQueueItemInTx
import com.grayvines.roche.data.local.setItemStatusAndReadAt
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.foldMergedDuplicateInDao
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AudioQueueOpsAndSyncTest {
    @Test
    fun `enqueueAudioEntryInTx handles END TOP NEXT idempotency and ignores non-audio`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            seedPodcastEpisodes(managed, listOf("ep-1", "ep-2", "ep-3"))
            dao.upsertItem(buildArticleItem("art-1"), markDirty = false)

            // Non-audio entry is ignored
            val artResult = dao.enqueueAudioEntryInTx("art-1")
            assertFalse(artResult.changed)
            assertEquals(emptyList<String>(), artResult.queueEntryIds)

            // END appends and is idempotent when already present
            assertEquals(
                listOf("ep-1"),
                dao.enqueueAudioEntryInTx("ep-1", AudioQueuePlacement.END).queueEntryIds,
            )
            assertEquals(
                listOf("ep-1", "ep-2"),
                dao.enqueueAudioEntryInTx("ep-2", AudioQueuePlacement.END).queueEntryIds,
            )
            val hlcBeforeIdempotent = dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "ep-1")!!.hlc
            val idempotent = dao.enqueueAudioEntryInTx("ep-1", AudioQueuePlacement.END)
            assertFalse(idempotent.changed)
            assertEquals(listOf("ep-1", "ep-2"), idempotent.queueEntryIds)
            assertEquals(
                hlcBeforeIdempotent,
                dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "ep-1")!!.hlc,
            )

            // NEXT self-active is a no-op when already queued (matches Rust)
            val selfNext =
                dao.enqueueAudioEntryInTx("ep-1", AudioQueuePlacement.NEXT, activeEntryId = "ep-1")
            assertFalse(selfNext.changed)
            assertEquals(listOf("ep-1", "ep-2"), selfNext.queueEntryIds)
            assertEquals(
                hlcBeforeIdempotent,
                dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "ep-1")!!.hlc,
            )

            // NEXT places right after activeEntryId
            val nextRes =
                dao.enqueueAudioEntryInTx("ep-3", AudioQueuePlacement.NEXT, activeEntryId = "ep-1")
            assertTrue(nextRes.changed)
            assertEquals(listOf("ep-1", "ep-3", "ep-2"), nextRes.queueEntryIds)
            // TOP moves to index 0
            assertEquals(
                listOf("ep-2", "ep-1", "ep-3"),
                dao.enqueueAudioEntryInTx("ep-2", AudioQueuePlacement.TOP).queueEntryIds,
            )
            val rows = dao.getCollectionMemberships(UP_NEXT_COLLECTION_ID)
            assertEquals(listOf(1.0, 2.0, 3.0), rows.map { it.position })
            assertTrue(rows.all { it.isLocalDirty })
        }
    }

    @Test
    fun `reorderAudioQueueInTx preserves omitted items resolves merged IDs and normalizes nulls`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedPodcastEpisodes(managed, listOf("ep-1", "ep-2", "ep-3", "ep-4", "ep-alias"))
                listOf("ep-1", "ep-2", "ep-3", "ep-4").forEach { dao.enqueueAudioEntryInTx(it) }
                // Merge ep-alias into ep-3
                val aliasEntry = dao.getEntryById("ep-alias")!!
                dao.upsertEntry(aliasEntry.copy(mergedIntoId = "ep-3"))

                // Partial reorder via alias moves ep-3 before ep-1 while preserving ep-2 and ep-4
                val partial = dao.reorderAudioQueueInTx(listOf("ep-alias", "ep-1"))
                assertTrue(partial.changed)
                assertEquals(listOf("ep-3", "ep-1", "ep-2", "ep-4"), partial.queueEntryIds)
                assertEquals(partial.queueEntryIds, dao.getAudioQueueEntryIds())

                // Normalizing NULL positions marks changed=true even when order is identical
                val row1 = dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "ep-3")!!
                dao.upsertCollectionEntries(
                    listOf(row1.copy(position = null, isLocalDirty = false))
                )
                val normalized = dao.reorderAudioQueueInTx(listOf("ep-3", "ep-1", "ep-2", "ep-4"))
                assertTrue(normalized.changed)
                assertEquals(
                    1.0,
                    dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "ep-3")!!.position,
                )

                val rotated = dao.moveAudioQueueEntryToEndInTx("ep-3")
                assertTrue(rotated.changed)
                assertEquals(listOf("ep-1", "ep-2", "ep-4", "ep-3"), rotated.queueEntryIds)
            }
        }

    @Test
    fun `enqueue and restore reject archived or finished items and allow video podcast episodes`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedPodcastEpisodes(managed, listOf("ep-arch", "ep-fin"))
                dao.setItemStatusAndReadAt("ep-arch", "archived", "2026-08-02T00:00:00Z")
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-fin",
                        entryId = "ep-fin",
                        ts = "2026-08-02T00:00:00Z",
                        status = "consumed",
                        createdAt = "2026-08-02T00:00:00Z",
                    )
                )
                dao.upsertItem(buildVideoPodcastEpisode("ep-vid"), markDirty = false)

                assertFalse(dao.enqueueAudioEntryInTx("ep-arch").changed)
                assertFalse(dao.enqueueAudioEntryInTx("ep-fin").changed)
                assertFalse(dao.restoreAudioQueueItemInTx("ep-arch", 0).changed)
                assertFalse(dao.restoreAudioQueueInTx(listOf("ep-arch", "ep-fin")).changed)
                assertEquals(emptyList<String>(), dao.getAudioQueueEntryIds())

                val vidRes = dao.enqueueAudioEntryInTx("ep-vid", AudioQueuePlacement.END)
                assertTrue(vidRes.changed)
                assertEquals(listOf("ep-vid"), vidRes.queueEntryIds)
            }
        }

    @Test
    fun `remove clear restore and archive auto-prune write and clear tombstones`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            seedPodcastEpisodes(managed, listOf("ep-1", "ep-2", "ep-3"))
            listOf("ep-1", "ep-2", "ep-3").forEach { dao.enqueueAudioEntryInTx(it) }

            val (prevIdx, remaining) = dao.removeAudioQueueEntryInTx("ep-2")
            assertEquals(1, prevIdx)
            assertEquals(listOf("ep-1", "ep-3"), remaining)
            val tomb2 =
                dao.getTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, "ep-2"),
                )
            assertNotNull(tomb2)
            assertTrue(tomb2!!.isLocalDirty)

            // Restore single item at index clears tombstone
            assertEquals(
                listOf("ep-1", "ep-2", "ep-3"),
                dao.restoreAudioQueueItemInTx("ep-2", 1).queueEntryIds,
            )
            assertNull(
                dao.getTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, "ep-2"),
                )
            )

            // Clear writes tombstones for all and restore brings them back
            val cleared = dao.clearAudioQueueInTx()
            assertEquals(listOf("ep-1", "ep-2", "ep-3"), cleared)
            assertEquals(emptyList<String>(), dao.getAudioQueueEntryIds())
            assertNotNull(
                dao.getTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, "ep-1"),
                )
            )
            assertEquals(
                listOf("ep-1", "ep-2", "ep-3"),
                dao.restoreAudioQueueInTx(cleared).queueEntryIds,
            )

            // Archiving/dismissing auto-prunes UP_NEXT and records tombstone
            dao.setItemStatusAndReadAt("ep-3", "archived", "2026-08-02T00:00:00Z")
            assertEquals(listOf("ep-1", "ep-2"), dao.getAudioQueueEntryIds())
            assertNotNull(
                dao.getTombstone(
                    TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                    collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, "ep-3"),
                )
            )
        }
    }

    @Test
    fun `PeerSyncOut and PeerSyncInGraph replicate Up Next add reorder tombstone and resurrection`() =
        runTest {
            ManagedTestDatabase().use { peerA ->
                ManagedTestDatabase().use { peerB ->
                    val daoA = peerA.database.dao()
                    val daoB = peerB.database.dao()
                    seedPodcastEpisodes(peerA, listOf("ep-1", "ep-2"))
                    seedPodcastEpisodes(peerB, listOf("ep-1", "ep-2"))

                    // 1. Add on Peer A -> sync to Peer B
                    daoA.enqueueAudioEntryInTx("ep-1", nodeId = "peerA")
                    daoA.enqueueAudioEntryInTx("ep-2", nodeId = "peerA")
                    syncPeerAToPeerB(peerA, peerB)
                    assertEquals(listOf("ep-1", "ep-2"), daoB.getAudioQueueEntryIds())

                    // 2. Reorder on Peer A -> position update replicates to Peer B
                    daoA.reorderAudioQueueInTx(listOf("ep-2", "ep-1"), nodeId = "peerA")
                    syncPeerAToPeerB(peerA, peerB)
                    assertEquals(listOf("ep-2", "ep-1"), daoB.getAudioQueueEntryIds())

                    // 3. Remove ep-2 on Peer A -> tombstone deletes from Peer B
                    daoA.removeAudioQueueEntryInTx("ep-2", nodeId = "peerA")
                    syncPeerAToPeerB(peerA, peerB)
                    assertEquals(listOf("ep-1"), daoB.getAudioQueueEntryIds())

                    // 4. Stale add of ep-2 is rejected against Peer B's tombstone
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            buildUpNextSyncResponse(
                                entryId = "ep-2",
                                position = 1.0,
                                addedAt = "2026-08-01T00:00:00Z",
                                hlc = "000000000000001-0001-stale",
                            ),
                    )
                    assertEquals(listOf("ep-1"), daoB.getAudioQueueEntryIds())

                    // 5. Resurrection with newer HLC clears tombstone and re-adds ep-2 at top
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            buildUpNextSyncResponse(
                                entryId = "ep-2",
                                position = 0.5,
                                addedAt = "2026-08-03T00:00:00Z",
                                hlc = "999999999999999-0001-new",
                            ),
                    )
                    assertEquals(listOf("ep-2", "ep-1"), daoB.getAudioQueueEntryIds())
                    assertNull(
                        daoB.getTombstone(
                            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                            collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, "ep-2"),
                        )
                    )
                }
            }
        }

    @Test
    fun `PeerSyncInGraph preserves existing Up Next position when incoming position is null`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedPodcastEpisodes(managed, listOf("ep-1"))
                dao.enqueueAudioEntryInTx("ep-1", AudioQueuePlacement.END, nodeId = "local")
                assertEquals(1.0, dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "ep-1")!!.position)

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        buildUpNextSyncResponse(
                            entryId = "ep-1",
                            position = null,
                            addedAt = "2026-08-04T00:00:00Z",
                            hlc = "999999999999999-0002-nullpos",
                        ),
                )
                assertEquals(1.0, dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "ep-1")!!.position)
            }
        }

    @Test
    fun `foldMergedDuplicateInDao preserves newer dup Up Next position and skips finished or archived`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedPodcastEpisodes(
                    managed,
                    listOf("canon-1", "dup-1", "canon-fin", "dup-fin", "canon-arch", "dup-arch"),
                )
                // 1. Newer-HLC dup membership preserves dup position (5.0 -> 2.0) on canonical
                dao.enqueueAudioEntryInTx("canon-1", AudioQueuePlacement.END, nodeId = "local")
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = UP_NEXT_COLLECTION_ID,
                        entryId = "canon-1",
                        position = 5.0,
                        addedAt = "2026-08-01T00:00:00Z",
                        hlc = "000000000000010-0001-a",
                    )
                )
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = UP_NEXT_COLLECTION_ID,
                        entryId = "dup-1",
                        position = 2.0,
                        addedAt = "2026-08-02T00:00:00Z",
                        hlc = "000000000000020-0001-b",
                    )
                )
                foldMergedDuplicateInDao(dao, "dup-1", "canon-1", "2026-08-03T00:00:00Z")
                val mergedRow = dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "canon-1")!!
                assertEquals(2.0, mergedRow.position)
                assertEquals("000000000000020-0001-b", mergedRow.hlc)

                // 2. Skip migrating UP_NEXT onto finished or archived canonicals
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        "log-cf",
                        "canon-fin",
                        "2026-08-01T00:00:00Z",
                        "consumed",
                        null,
                        "2026-08-01T00:00:00Z",
                    )
                )
                dao.setItemStatusAndReadAt("canon-arch", "archived", "2026-08-01T00:00:00Z")
                dao.enqueueAudioEntryInTx("dup-fin", AudioQueuePlacement.END, nodeId = "local")
                dao.enqueueAudioEntryInTx("dup-arch", AudioQueuePlacement.END, nodeId = "local")
                foldMergedDuplicateInDao(dao, "dup-fin", "canon-fin", "2026-08-03T00:00:00Z")
                foldMergedDuplicateInDao(dao, "dup-arch", "canon-arch", "2026-08-03T00:00:00Z")
                assertNull(dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "canon-fin"))
                assertNull(dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, "canon-arch"))
            }
        }

    internal fun buildUpNextSyncResponse(
        entryId: String,
        position: Double?,
        addedAt: String,
        hlc: String,
    ): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "srv",
            collectionEntries =
                listOf(
                    SyncCollectionEntryDto(
                        collectionId = UP_NEXT_COLLECTION_ID,
                        entryId = entryId,
                        position = position,
                        addedAt = addedAt,
                        hlc = hlc,
                    )
                ),
        )

    internal suspend fun syncPeerAToPeerB(
        peerA: ManagedTestDatabase,
        peerB: ManagedTestDatabase,
    ) {
        val batch =
            buildTrackedPeerSyncRequest(
                dao = peerA.database.dao(),
                config = PeerSyncRequestConfig(peerId = "peerA", deviceName = "A"),
            )
        reconcilePeerSyncResponse(
            dao = peerB.database.dao(),
            writeLock = peerB.database.writeLock,
            response =
                PeerSyncResponseDto(
                    serverPeerId = "peerA",
                    entries = batch.request.entries,
                    collectionEntries = batch.request.collectionEntries,
                    tombstones =
                        batch.request.tombstones.map {
                            SyncTombstoneDto(
                                entityType = it.entityType,
                                naturalKey = it.naturalKey,
                                deletedAt = it.deletedAt,
                                hlc = it.hlc,
                            )
                        },
                ),
        )
    }

    internal suspend fun seedPodcastEpisodes(managed: ManagedTestDatabase, ids: List<String>) {
        val dao = managed.database.dao()
        val feed =
            FeedRow(
                id = "pod-q",
                title = "Queue Pod",
                url = "https://pod.example.com/q.xml",
                feedType = "podcast",
            )
        dao.upsertFeed(feed, markDirty = false)
        for (id in ids) {
            dao.upsertItem(
                InboxItemRow(
                    id = id,
                    feedId = feed.id,
                    feedUrl = feed.url,
                    feedTitle = feed.title,
                    title = "Episode $id",
                    url = "https://pod.example.com/$id",
                    author = null,
                    summary = null,
                    contentText = null,
                    contentHtml = null,
                    contentType = "audio",
                    status = "unread",
                    isFavorite = false,
                    isCachedOffline = false,
                    publishedAt = "2026-08-01T00:00:00Z",
                    createdAt = "2026-08-01T00:00:00Z",
                    readProgress = 0.0,
                    thumbnailMediaId = null,
                    duration = "30:00",
                    audioUrl = "https://cdn.example.com/$id.mp3",
                ),
                markDirty = false,
            )
        }
    }

    internal fun buildArticleItem(id: String): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = null,
            feedUrl = null,
            feedTitle = "Blog",
            title = "Article $id",
            url = "https://blog.example.com/$id",
            author = null,
            summary = null,
            contentText = "Text",
            contentHtml = "<p>Text</p>",
            contentType = "article",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = null,
            createdAt = "2026-08-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = null,
        )

    internal fun buildVideoPodcastEpisode(id: String): InboxItemRow =
        InboxItemRow(
            id = id,
            feedId = "pod-q",
            feedUrl = "https://pod.example.com/q.xml",
            feedTitle = "Queue Pod",
            title = "Video Episode $id",
            url = "https://pod.example.com/$id",
            author = null,
            summary = null,
            contentText = null,
            contentHtml = null,
            contentType = "video",
            status = "unread",
            isFavorite = false,
            isCachedOffline = false,
            publishedAt = "2026-08-01T00:00:00Z",
            createdAt = "2026-08-01T00:00:00Z",
            readProgress = 0.0,
            thumbnailMediaId = null,
            duration = "25:00",
            entryKind = "podcast_episode",
            videoUrl = "https://cdn.example.com/$id.mp4",
        )
}
