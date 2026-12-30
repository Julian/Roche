package com.grayvines.roche.data

import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicComparisonId
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.systemCollectionUuid
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncCollectionSpecDto
import com.grayvines.roche.data.remote.SyncComparisonDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncTombstoneDto
import com.grayvines.roche.data.sync.PullResyncResult
import com.grayvines.roche.data.sync.ReconcileContext
import com.grayvines.roche.data.sync.ReconcileHooks
import com.grayvines.roche.data.sync.computeMembershipsDigest
import com.grayvines.roche.data.sync.reconcileMembershipsIfNeeded
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UnifiedQueueSyncNormalizationTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "unified_queue_sync.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    fun `legacy peer want spec batch normalizes into canonical Queue without overwriting title`() =
        runTest {
            val dao = env.database.dao()
            env.repository.catalog.ensureSystemSeeded()
            val wantMoviesId = systemCollectionUuid("want:movies")
            val compTs = "2026-12-10T12:00:00Z"
            val ordering = listOf(listOf("sync-mov-2"), listOf("sync-mov-1"))

            val response =
                PeerSyncResponseDto(
                    serverPeerId = "legacy-peer",
                    syncTimestamp = "2026-12-10T12:05:00Z",
                    entries =
                        listOf(
                            SyncEntryRecordDto(
                                id = WANT_TO_READ_COLLECTION_ID,
                                kind = "collection",
                                title = "Want to Read",
                                createdAt = "2026-01-01T00:00:00Z",
                                updatedAt = "2026-12-10T12:05:00Z",
                                hlc = HLC_3,
                                collectionSpec =
                                    SyncCollectionSpecDto(slug = "want:read", role = "want"),
                            ),
                            SyncEntryRecordDto(
                                id = wantMoviesId,
                                kind = "collection",
                                title = "Want: Movies",
                                createdAt = "2026-01-01T00:00:00Z",
                                updatedAt = "2026-12-10T12:05:00Z",
                                hlc = HLC_3,
                                collectionSpec =
                                    SyncCollectionSpecDto(slug = "want:movies", role = "want"),
                            ),
                            SyncEntryRecordDto(
                                id = "sync-mov-1",
                                kind = "movie",
                                title = "Stalker",
                                createdAt = "2026-12-10T11:00:00Z",
                                updatedAt = "2026-12-10T11:00:00Z",
                                hlc = HLC_2,
                            ),
                            SyncEntryRecordDto(
                                id = "sync-mov-2",
                                kind = "movie",
                                title = "Mirror",
                                createdAt = "2026-12-10T11:05:00Z",
                                updatedAt = "2026-12-10T11:05:00Z",
                                hlc = HLC_2,
                            ),
                        ),
                    collectionEntries =
                        listOf(
                            SyncCollectionEntryDto(
                                collectionId = wantMoviesId,
                                entryId = "sync-mov-1",
                                addedAt = "2026-12-10T11:00:00Z",
                                hlc = HLC_2,
                            ),
                            SyncCollectionEntryDto(
                                collectionId = wantMoviesId,
                                entryId = "sync-mov-2",
                                addedAt = "2026-12-10T11:05:00Z",
                                hlc = HLC_2,
                            ),
                        ),
                    comparisons =
                        listOf(
                            SyncComparisonDto(
                                id =
                                    deterministicComparisonId(
                                        wantMoviesId,
                                        parseIsoInstant(compTs)!!.toSafeEpochMilli(),
                                        ordering,
                                    ),
                                ts = compTs,
                                scopeCollectionId = wantMoviesId,
                                ordering = ordering,
                                createdAt = compTs,
                                hlc = HLC_2,
                            )
                        ),
                )

            val idRemap =
                reconcilePeerSyncResponse(
                    dao = dao,
                    response = response,
                    writeLock = env.database.writeLock,
                    catalogStore = env.repository.catalog,
                )

            assertEquals(WANT_TO_READ_COLLECTION_ID, idRemap[wantMoviesId])
            assertEquals(WANT_TO_READ_TITLE, dao.getEntryById(WANT_TO_READ_COLLECTION_ID)?.title)
            assertNull(dao.getEntryById(wantMoviesId))
            assertNull(dao.getCollectionSpecById(wantMoviesId))
            assertEquals(
                listOf(WANT_TO_READ_COLLECTION_ID),
                dao.getWantCollectionSpecs().map { it.collectionId },
            )
            assertEquals(1, dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "sync-mov-1"))
            assertEquals(1, dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "sync-mov-2"))

            val expectedCompId =
                deterministicComparisonId(
                    WANT_TO_READ_COLLECTION_ID,
                    parseIsoInstant(compTs)!!.toSafeEpochMilli(),
                    ordering,
                )
            val storedComp = dao.getComparisonById(expectedCompId)
            assertNotNull(storedComp)
            assertEquals(WANT_TO_READ_COLLECTION_ID, storedComp!!.scopeCollectionId)
        }

    @Test
    fun `delta-only legacy want membership, comparison, and tombstones canonicalize without spec entries`() =
        runTest {
            val dao = env.database.dao()
            env.repository.catalog.ensureSystemSeeded()
            val wantVideosId = systemCollectionUuid("want:videos")
            val compTs = "2026-12-10T14:00:00Z"
            val ordering = listOf(listOf("sync-vid-1"), listOf("sync-vid-2"))

            // First delta batch: items + memberships + comparison referencing legacy want:videos
            // UUID
            // WITHOUT any collection_spec entry for want:videos.
            val addBatch =
                PeerSyncResponseDto(
                    serverPeerId = "legacy-peer",
                    syncTimestamp = "2026-12-10T14:05:00Z",
                    entries =
                        listOf(
                            SyncEntryRecordDto(
                                id = "sync-vid-1",
                                kind = "video",
                                title = "Talk One",
                                createdAt = "2026-12-10T13:00:00Z",
                                updatedAt = "2026-12-10T13:00:00Z",
                                hlc = HLC_2,
                            ),
                            SyncEntryRecordDto(
                                id = "sync-vid-2",
                                kind = "video",
                                title = "Talk Two",
                                createdAt = "2026-12-10T13:05:00Z",
                                updatedAt = "2026-12-10T13:05:00Z",
                                hlc = HLC_2,
                            ),
                        ),
                    collectionEntries =
                        listOf(
                            SyncCollectionEntryDto(
                                collectionId = wantVideosId,
                                entryId = "sync-vid-1",
                                addedAt = "2026-12-10T13:00:00Z",
                                hlc = HLC_2,
                            ),
                            SyncCollectionEntryDto(
                                collectionId = wantVideosId,
                                entryId = "sync-vid-2",
                                addedAt = "2026-12-10T13:05:00Z",
                                hlc = HLC_2,
                            ),
                        ),
                    comparisons =
                        listOf(
                            SyncComparisonDto(
                                id = "legacy-vid-comp-id",
                                ts = compTs,
                                scopeCollectionId = wantVideosId,
                                ordering = ordering,
                                createdAt = compTs,
                                hlc = HLC_2,
                            )
                        ),
                )
            reconcilePeerSyncResponse(
                dao = dao,
                response = addBatch,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
            )

            assertEquals(1, dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "sync-vid-1"))
            assertEquals(1, dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "sync-vid-2"))
            val expectedCompId =
                deterministicComparisonId(
                    WANT_TO_READ_COLLECTION_ID,
                    parseIsoInstant(compTs)!!.toSafeEpochMilli(),
                    ordering,
                )
            assertNotNull(dao.getComparisonById(expectedCompId))

            // Older legacy tombstone must NOT delete newer live Queue membership.
            val olderTombBatch =
                PeerSyncResponseDto(
                    serverPeerId = "legacy-peer",
                    syncTimestamp = "2026-12-10T14:10:00Z",
                    tombstones =
                        listOf(
                            SyncTombstoneDto(
                                entityType = TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                naturalKey = collectionEntryNaturalKey(wantVideosId, "sync-vid-1"),
                                deletedAt = "2026-12-10T12:00:00Z",
                                hlc = HLC_1,
                            )
                        ),
                )
            reconcilePeerSyncResponse(
                dao = dao,
                response = olderTombBatch,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
            )
            assertEquals(1, dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "sync-vid-1"))

            // Newer legacy tombstone deletes canonical Queue member and records canonical tombstone
            // key;
            // legacy entry tombstone never suppresses or deletes canonical Queue.
            val newerTombBatch =
                PeerSyncResponseDto(
                    serverPeerId = "legacy-peer",
                    syncTimestamp = "2026-12-10T14:15:00Z",
                    tombstones =
                        listOf(
                            SyncTombstoneDto(
                                entityType = TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                                naturalKey = collectionEntryNaturalKey(wantVideosId, "sync-vid-1"),
                                deletedAt = "2026-12-10T14:15:00Z",
                                hlc = HLC_3,
                            ),
                            SyncTombstoneDto(
                                entityType = TOMBSTONE_ENTITY_ENTRY,
                                naturalKey = wantVideosId,
                                deletedAt = "2026-12-10T14:15:00Z",
                                hlc = HLC_3,
                            ),
                        ),
                )
            reconcilePeerSyncResponse(
                dao = dao,
                response = newerTombBatch,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
            )

            assertEquals(0, dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "sync-vid-1"))
            val canonicalTombKey =
                collectionEntryNaturalKey(WANT_TO_READ_COLLECTION_ID, "sync-vid-1")
            assertTrue(
                canonicalTombKey in
                    dao.getTombstoneNaturalKeysByType(TOMBSTONE_ENTITY_COLLECTION_ENTRY)
            )
            assertEquals(WANT_TO_READ_TITLE, dao.getEntryById(WANT_TO_READ_COLLECTION_ID)?.title)
        }

    @Test
    fun `custom want_weekend_watch spec, conflicting want memberships, generator tombstones, and legacy redirect targets normalize safely`() =
        runTest {
            val dao = env.database.dao()
            env.repository.catalog.ensureSystemSeeded()
            val wantMoviesId = systemCollectionUuid("want:movies")
            val customWantId = "custom-want-weekend-id"

            val response =
                PeerSyncResponseDto(
                    serverPeerId = "legacy-peer",
                    syncTimestamp = "2026-12-10T15:00:00Z",
                    entries =
                        listOf(
                            SyncEntryRecordDto(
                                id = customWantId,
                                kind = "collection",
                                title = "Weekend Watch",
                                createdAt = "2026-12-01T00:00:00Z",
                                updatedAt = "2026-12-10T15:00:00Z",
                                hlc = HLC_3,
                                collectionSpec =
                                    SyncCollectionSpecDto(
                                        slug = "want:weekend_watch",
                                        role = "want",
                                    ),
                            ),
                            SyncEntryRecordDto(
                                id = "sync-conflict-mov",
                                kind = "movie",
                                title = "Solaris",
                                createdAt = "2026-12-01T00:00:00Z",
                                updatedAt = "2026-12-10T15:00:00Z",
                                hlc = HLC_2,
                            ),
                            SyncEntryRecordDto(
                                id = "sync-weekend-bk",
                                kind = "book",
                                title = "Piranesi",
                                createdAt = "2026-12-01T00:00:00Z",
                                updatedAt = "2026-12-10T15:00:00Z",
                                hlc = HLC_2,
                            ),
                            // Delta-only redirect targeting legacy want:movies must be ignored.
                            SyncEntryRecordDto(
                                id = "dup-redirect-into-want",
                                kind = "collection",
                                title = "Legacy Alias",
                                mergedIntoId = wantMoviesId,
                                createdAt = "2026-12-01T00:00:00Z",
                                updatedAt = "2026-12-10T15:00:00Z",
                                hlc = HLC_3,
                            ),
                        ),
                    collectionEntries =
                        listOf(
                            SyncCollectionEntryDto(
                                collectionId = customWantId,
                                entryId = "sync-weekend-bk",
                                addedAt = "2026-12-10T14:00:00Z",
                                hlc = HLC_2,
                            ),
                            SyncCollectionEntryDto(
                                collectionId = WANT_TO_READ_COLLECTION_ID,
                                entryId = "sync-conflict-mov",
                                position = 3.5,
                                addedAt = "2026-12-01T10:00:00Z",
                                hlc = HLC_1,
                            ),
                            SyncCollectionEntryDto(
                                collectionId = wantMoviesId,
                                entryId = "sync-conflict-mov",
                                position = null,
                                addedAt = "2026-12-10T14:30:00Z",
                                hlc = HLC_3,
                            ),
                        ),
                    tombstones =
                        listOf(
                            SyncTombstoneDto(
                                entityType = TOMBSTONE_ENTITY_COLLECTION_GENERATOR,
                                naturalKey = wantMoviesId,
                                deletedAt = "2026-12-10T15:00:00Z",
                                hlc = HLC_3,
                            ),
                            SyncTombstoneDto(
                                entityType = TOMBSTONE_ENTITY_COLLECTION_GENERATOR,
                                naturalKey = WANT_TO_READ_COLLECTION_ID,
                                deletedAt = "2026-12-10T15:00:00Z",
                                hlc = HLC_3,
                            ),
                        ),
                )

            reconcilePeerSyncResponse(
                dao = dao,
                response = response,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
            )

            assertNull(dao.getEntryById(customWantId))
            assertNull(dao.getCollectionSpecById(customWantId))
            assertEquals(
                1,
                dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "sync-weekend-bk"),
            )
            val mergedConflict =
                dao.getCollectionEntry(WANT_TO_READ_COLLECTION_ID, "sync-conflict-mov")
            assertNotNull(mergedConflict)
            assertEquals(HLC_3, mergedConflict!!.hlc)
            assertEquals(3.5, mergedConflict.position)
            assertNull(dao.getEntryById("dup-redirect-into-want"))
            assertTrue(
                dao.getTombstoneNaturalKeysByType(TOMBSTONE_ENTITY_COLLECTION_GENERATOR).isEmpty()
            )
        }

    @Test
    fun `PeerSyncAntiEntropy against pre-046 server legacy want_movies snapshot does NOT prune canonical Queue member`() =
        runTest {
            val dao = env.database.dao()
            env.repository.catalog.ensureSystemSeeded()
            val wantMoviesId = systemCollectionUuid("want:movies")
            dao.upsertEntry(
                EntryEntity(
                    id = "ae-mov-1",
                    kind = "movie",
                    title = "Stalker",
                    createdAt = "2026-12-01T10:00:00Z",
                    updatedAt = "2026-12-01T10:00:00Z",
                    hlc = HLC_2,
                    isLocalDirty = false,
                )
            )
            dao.upsertCollectionEntry(
                CollectionEntryEntity(
                    collectionId = WANT_TO_READ_COLLECTION_ID,
                    entryId = "ae-mov-1",
                    addedAt = "2026-12-01T10:00:00Z",
                    hlc = HLC_2,
                    isLocalDirty = false,
                )
            )
            env.settings.update {
                it.copy(
                    serverUrl = "http://100.64.0.1:8080",
                    bearerToken = "tok-test",
                    lastPeerSyncCursor = "50",
                )
            }

            // Pre-046 server reports (want:movies, ae-mov-1) instead of canonical Queue UUID.
            val legacyServerDigest = computeMembershipsDigest(listOf(wantMoviesId to "ae-mov-1"))
            val snapshotJson =
                """{"sync_seq":50,"digest":"$legacyServerDigest","collections":[{"collection_id":"$wantMoviesId","entry_ids":["ae-mov-1"]}]}"""
            var repairRequested = false
            val outcome =
                reconcileMembershipsIfNeeded(
                    ctx =
                        ReconcileContext(
                            dao = dao,
                            writeLock = env.database.writeLock,
                            serverApi =
                                tailnetServerApi { req ->
                                    if (req.url.contains("repair")) {
                                        repairRequested = true
                                    }
                                    HttpResponse(statusCode = 200, body = snapshotJson)
                                },
                            settings = env.settings.settings.first(),
                            hooks =
                                ReconcileHooks(
                                    onDeltaCatchup = {
                                        PullResyncResult(caughtUp = true, syncSeq = 50L)
                                    },
                                    onFullPullResync = {
                                        PullResyncResult(caughtUp = true, syncSeq = 50L)
                                    },
                                ),
                        ),
                    serverDigest = legacyServerDigest,
                )

            assertEquals(0, outcome.prunedCount)
            assertEquals(false, repairRequested)
            assertEquals(1, dao.hasCollectionMembership(WANT_TO_READ_COLLECTION_ID, "ae-mov-1"))
        }

    private companion object {
        private const val HLC_1 = "001796000001000-0000-peer"
        private const val HLC_2 = "001796000005000-0000-peer"
        private const val HLC_3 = "001796000009000-0000-peer"
    }
}
