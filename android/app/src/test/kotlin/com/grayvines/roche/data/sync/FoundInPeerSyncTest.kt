package com.grayvines.roche.data.sync

import com.grayvines.roche.core.DiscussionLink
import com.grayvines.roche.core.FoundInSource
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.extractDiscussionsForEntry
import com.grayvines.roche.core.extractFoundInSources
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.core.mergeDiscussionIntoMetadata
import com.grayvines.roche.core.mergeFoundInIntoMetadata
import com.grayvines.roche.core.stampEntryEditedHlc
import com.grayvines.roche.data.ManagedTestDatabase
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val SYNC_TS_1 = "2026-06-01T10:00:00Z"
private const val SYNC_TS_2 = "2026-06-01T11:00:00Z"
private const val SYNC_TS_3 = "2026-06-01T12:00:00Z"
private const val SYNC_HLC_1 = "001780308000000-0000-android-a"
private const val SYNC_HLC_2 = "001780311600000-0000-server-b"
private const val SYNC_HLC_3 = "001780315200000-0000-server-c"

class FoundInPeerSyncTest {
    @Test
    fun `concurrent unedited found_in merge keeps dirty true then clears on converged echo`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val sourceA =
                    FoundInSource(
                        entryId = "src-a",
                        title = "Article A",
                        url = "https://example.com/a",
                        sourceName = "Blog A",
                        savedAt = SYNC_TS_1,
                    )
                val sourceB =
                    FoundInSource(
                        entryId = "src-b",
                        title = "Article B",
                        url = "https://example.com/b",
                        sourceName = "Blog B",
                        savedAt = SYNC_TS_2,
                    )
                val localMeta = mergeFoundInIntoMetadata("{}", sourceA)
                dao.upsertEntry(
                    EntryEntity(
                        id = "entry-x",
                        kind = "article",
                        title = "Target Article",
                        url = "https://example.com/target",
                        metadataJson = localMeta,
                        createdAt = SYNC_TS_1,
                        updatedAt = SYNC_TS_1,
                        hlc = SYNC_HLC_1,
                        isLocalDirty = true,
                    )
                )

                // Incoming newer Server record carries only [B]: Android must union to [A, B]
                // AND keep isLocalDirty = true so its next push sends [A, B] back to Server.
                val incomingMetaB = mergeFoundInIntoMetadata("{}", sourceB)
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server-b",
                            syncTimestamp = SYNC_TS_2,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "entry-x",
                                        kind = "article",
                                        title = "Target Article",
                                        url = "https://example.com/target",
                                        metadata = parseJsonObj(incomingMetaB),
                                        createdAt = SYNC_TS_1,
                                        updatedAt = SYNC_TS_2,
                                        hlc = SYNC_HLC_2,
                                    )
                                ),
                        ),
                )

                val afterMerge = checkNotNull(dao.getEntryById("entry-x"))
                assertEquals(
                    setOf("src-a", "src-b"),
                    extractFoundInSources(afterMerge.metadataJson)
                        .mapNotNull { it.entryId }
                        .toSet(),
                )
                assertEquals(SYNC_HLC_2, afterMerge.hlc)
                assertTrue(afterMerge.isLocalDirty)

                // Next outbound delta push exports the merged [A, B] with hlc = T2.
                val outbound =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = "android-a",
                                deviceName = "Pixel",
                                sinceSeq = 10L,
                            ),
                    )
                val sentEntry = outbound.request.entries.single { it.id == "entry-x" }
                assertEquals(
                    setOf("src-a", "src-b"),
                    extractFoundInSources(sentEntry.metadata?.toString())
                        .mapNotNull { it.entryId }
                        .toSet(),
                )

                // Subsequent converged echo with [A, B] (even without sentBatch!) clears dirty
                // to false so there is zero infinite ping-pong.
                val convergedMeta = mergeFoundInIntoMetadata(localMeta, sourceB)
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server-b",
                            syncTimestamp = SYNC_TS_2,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "entry-x",
                                        kind = "article",
                                        title = "Target Article",
                                        url = "https://example.com/target",
                                        metadata = parseJsonObj(convergedMeta),
                                        createdAt = SYNC_TS_1,
                                        updatedAt = SYNC_TS_2,
                                        hlc = SYNC_HLC_2,
                                    )
                                ),
                        ),
                )
                val afterEcho = checkNotNull(dao.getEntryById("entry-x"))
                assertFalse(afterEcho.isLocalDirty)
                assertEquals(2, extractFoundInSources(afterEcho.metadataJson).size)

                // And re-reconciling the exact same converged echo with sentBatch stays clean.
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    sentBatch = outbound,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server-b",
                            syncTimestamp = SYNC_TS_2,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "entry-x",
                                        kind = "article",
                                        title = "Target Article",
                                        url = "https://example.com/target",
                                        metadata = parseJsonObj(convergedMeta),
                                        createdAt = SYNC_TS_1,
                                        updatedAt = SYNC_TS_2,
                                        hlc = SYNC_HLC_2,
                                    )
                                ),
                        ),
                )
                assertFalse(checkNotNull(dao.getEntryById("entry-x")).isLocalDirty)
            }
        }

    @Test
    fun `incoming edit authority and discussions grow-only metadata preserve dirty then converge`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val sourceA =
                    FoundInSource(
                        entryId = "src-a",
                        title = "Local Origin A",
                        url = "https://example.com/origin-a",
                        savedAt = SYNC_TS_1,
                    )
                val sourceB =
                    FoundInSource(
                        entryId = "src-b",
                        title = "Remote Origin B",
                        url = "https://example.com/origin-b",
                        savedAt = SYNC_TS_2,
                    )
                dao.upsertEntry(
                    EntryEntity(
                        id = "entry-edit-x",
                        kind = "article",
                        title = "Old Title",
                        url = "https://example.com/edited-target",
                        metadataJson = mergeFoundInIntoMetadata("{}", sourceA),
                        createdAt = SYNC_TS_1,
                        updatedAt = SYNC_TS_1,
                        hlc = SYNC_HLC_1,
                        isLocalDirty = true,
                    )
                )

                // Incoming explicit edit (INCOMING_EDIT authority) with [B]: title updates to
                // curated title, found_in unions to [A, B], AND isLocalDirty remains true!
                val remoteEditMetaB =
                    stampEntryEditedHlc(mergeFoundInIntoMetadata("{}", sourceB), SYNC_HLC_2)
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server-b",
                            syncTimestamp = SYNC_TS_2,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "entry-edit-x",
                                        kind = "article",
                                        title = "Curated Title",
                                        url = "https://example.com/edited-target",
                                        metadata = parseJsonObj(remoteEditMetaB),
                                        createdAt = SYNC_TS_1,
                                        updatedAt = SYNC_TS_2,
                                        hlc = SYNC_HLC_2,
                                    )
                                ),
                        ),
                )

                val afterEditMerge = checkNotNull(dao.getEntryById("entry-edit-x"))
                assertEquals("Curated Title", afterEditMerge.title)
                assertEquals(
                    setOf("src-a", "src-b"),
                    extractFoundInSources(afterEditMerge.metadataJson)
                        .mapNotNull { it.entryId }
                        .toSet(),
                )
                assertTrue(afterEditMerge.isLocalDirty)

                // Echo carrying curated title + edited_hlc + converged [A, B] clears dirty.
                val convergedEditMeta =
                    stampEntryEditedHlc(
                        mergeFoundInIntoMetadata(
                            mergeFoundInIntoMetadata("{}", sourceA),
                            sourceB,
                        ),
                        SYNC_HLC_2,
                    )
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server-b",
                            syncTimestamp = SYNC_TS_2,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "entry-edit-x",
                                        kind = "article",
                                        title = "Curated Title",
                                        url = "https://example.com/edited-target",
                                        metadata = parseJsonObj(convergedEditMeta),
                                        createdAt = SYNC_TS_1,
                                        updatedAt = SYNC_TS_2,
                                        hlc = SYNC_HLC_2,
                                    )
                                ),
                        ),
                )
                assertFalse(checkNotNull(dao.getEntryById("entry-edit-x")).isLocalDirty)

                // Discussions grow-only union: local [D1] + incoming [D2] keeps dirty true,
                // and echo in reversed order [D2, D1] clears dirty without ping-pong.
                val d1 =
                    DiscussionLink(
                        source = "hackernews",
                        url = "https://news.ycombinator.com/item?id=101",
                        externalId = "101",
                    )
                val d2 =
                    DiscussionLink(
                        source = "lobsters",
                        url = "https://lobste.rs/s/abc123/test",
                        externalId = "abc123",
                    )
                dao.upsertEntry(
                    EntryEntity(
                        id = "entry-disc-y",
                        kind = "article",
                        title = "Discussed Post",
                        url = "https://example.com/discussed",
                        metadataJson = mergeDiscussionIntoMetadata("{}", d1),
                        createdAt = SYNC_TS_1,
                        updatedAt = SYNC_TS_1,
                        hlc = SYNC_HLC_1,
                        isLocalDirty = true,
                        hasDiscussions = true,
                    )
                )
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server-b",
                            syncTimestamp = SYNC_TS_2,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "entry-disc-y",
                                        kind = "article",
                                        title = "Discussed Post",
                                        url = "https://example.com/discussed",
                                        metadata =
                                            parseJsonObj(mergeDiscussionIntoMetadata("{}", d2)),
                                        createdAt = SYNC_TS_1,
                                        updatedAt = SYNC_TS_2,
                                        hlc = SYNC_HLC_2,
                                    )
                                ),
                        ),
                )
                val afterDiscMerge = checkNotNull(dao.getEntryById("entry-disc-y"))
                assertEquals(
                    2,
                    extractDiscussionsForEntry(afterDiscMerge.metadataJson, null).size,
                )
                assertTrue(afterDiscMerge.isLocalDirty)

                // Server keeps its order [D2, D1]: echo still converges cleanly to dirty = false.
                val reversedDiscMeta =
                    mergeDiscussionIntoMetadata(mergeDiscussionIntoMetadata("{}", d2), d1)
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server-b",
                            syncTimestamp = SYNC_TS_2,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "entry-disc-y",
                                        kind = "article",
                                        title = "Discussed Post",
                                        url = "https://example.com/discussed",
                                        metadata = parseJsonObj(reversedDiscMeta),
                                        createdAt = SYNC_TS_1,
                                        updatedAt = SYNC_TS_2,
                                        hlc = SYNC_HLC_2,
                                    )
                                ),
                        ),
                )
                assertFalse(checkNotNull(dao.getEntryById("entry-disc-y")).isLocalDirty)
            }
        }

    @Test
    fun `outbound peer sync serializes found_in metadata intact`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val source =
                FoundInSource(
                    entryId = "origin-42",
                    title = "Systems Notes",
                    url = "https://example.com/systems-notes",
                    sourceName = "Engineering Blog",
                    savedAt = SYNC_TS_1,
                )
            dao.upsertEntry(
                EntryEntity(
                    id = "entry-out-1",
                    kind = "article",
                    title = "Queued Deep Dive",
                    url = "https://example.com/deep-dive",
                    metadataJson = mergeFoundInIntoMetadata("{}", source),
                    createdAt = SYNC_TS_1,
                    updatedAt = SYNC_TS_1,
                    hlc = SYNC_HLC_1,
                    isLocalDirty = true,
                )
            )
            dao.upsertEntryState(
                EntryStateEntity(
                    entryId = "entry-out-1",
                    inboxState = "none",
                    updatedAt = SYNC_TS_1,
                    hlc = SYNC_HLC_1,
                    isLocalDirty = true,
                )
            )

            val tracked =
                buildTrackedPeerSyncRequest(
                    dao = dao,
                    config =
                        PeerSyncRequestConfig(
                            peerId = "android-a",
                            deviceName = "Pixel",
                            sinceSeq = 5L,
                        ),
                )
            val dto = tracked.request.entries.singleOrNull { it.id == "entry-out-1" }
            assertNotNull(dto)
            val exportedSources = extractFoundInSources(dto?.metadata?.toString())
            assertEquals(1, exportedSources.size)
            assertEquals(source, exportedSources.single())
        }
    }

    @Test
    fun `pure reader item carrying only found_in metadata is suppressed by newer item tombstone`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val itemUrl = "https://example.com/tombstoned-article"
                dao.upsertTombstone(
                    TombstoneEntity(
                        entityType = TOMBSTONE_ENTITY_ITEM,
                        naturalKey = itemNaturalKey(null, itemUrl),
                        deletedAt = SYNC_TS_2,
                        hlc = SYNC_HLC_2,
                        isLocalDirty = false,
                    )
                )
                val foundInOnlyMeta =
                    mergeFoundInIntoMetadata(
                        "{}",
                        FoundInSource(
                            entryId = "origin-1",
                            title = "Origin Article",
                            url = "https://example.com/origin",
                            savedAt = SYNC_TS_1,
                        ),
                    )

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "server-b",
                            syncTimestamp = SYNC_TS_3,
                            entries =
                                listOf(
                                    SyncEntryRecordDto(
                                        id = "tombstoned-entry-1",
                                        kind = "article",
                                        title = "Deleted Reader Item",
                                        url = itemUrl,
                                        metadata = parseJsonObj(foundInOnlyMeta),
                                        createdAt = SYNC_TS_1,
                                        updatedAt = SYNC_TS_1,
                                        hlc = SYNC_HLC_1,
                                        content =
                                            SyncEntryContentDto(
                                                contentType = "article",
                                                contentHtml = "<p>Body</p>",
                                            ),
                                        state =
                                            SyncEntryStateDto(
                                                inboxState = "none",
                                                hlc = SYNC_HLC_1,
                                            ),
                                    )
                                ),
                        ),
                )

                assertNull(dao.getEntryById("tombstoned-entry-1"))
            }
        }

    @Test
    fun `foldMergedDuplicateInDao unions found_in from dup into canon`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val srcA =
                FoundInSource(
                    entryId = "origin-a",
                    title = "Origin A",
                    url = "https://example.com/origin-a",
                    savedAt = SYNC_TS_1,
                )
            val srcB =
                FoundInSource(
                    entryId = "origin-b",
                    title = "Origin B",
                    url = "https://example.com/origin-b",
                    savedAt = SYNC_TS_2,
                )
            dao.upsertEntries(
                listOf(
                    EntryEntity(
                        id = "canon-1",
                        kind = "article",
                        title = "Canonical Article",
                        url = "https://example.com/canon",
                        metadataJson = mergeFoundInIntoMetadata("{}", srcA),
                        createdAt = SYNC_TS_1,
                        updatedAt = SYNC_TS_1,
                        hlc = SYNC_HLC_1,
                    ),
                    EntryEntity(
                        id = "dup-1",
                        kind = "article",
                        title = "Duplicate Article",
                        url = "https://example.com/dup",
                        metadataJson = mergeFoundInIntoMetadata("{}", srcB),
                        createdAt = SYNC_TS_2,
                        updatedAt = SYNC_TS_2,
                        hlc = SYNC_HLC_2,
                    ),
                )
            )

            foldMergedDuplicateInDao(
                dao = dao,
                dupId = "dup-1",
                canonId = "canon-1",
                nowIso = SYNC_TS_3,
            )

            val foldedCanon = checkNotNull(dao.getEntryById("canon-1"))
            val mergedSources = extractFoundInSources(foldedCanon.metadataJson)
            assertEquals(2, mergedSources.size)
            assertEquals(
                setOf("origin-a", "origin-b"),
                mergedSources.mapNotNull { it.entryId }.toSet(),
            )
        }
    }
}

private fun parseJsonObj(raw: String): JsonObject = coreJson.parseToJsonElement(raw) as JsonObject
