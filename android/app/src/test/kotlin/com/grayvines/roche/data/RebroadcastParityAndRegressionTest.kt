package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RebroadcastCueEntity
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.replaceUpNextEntryInPlaceInTx
import com.grayvines.roche.data.local.setItemReadProgress
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertRebroadcastLink
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncConsumptionLogDto
import com.grayvines.roche.data.remote.SyncRebroadcastLinkDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.ContentType
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.ItemStatus
import com.grayvines.roche.model.ReaderRebroadcastBundle
import com.grayvines.roche.model.RebroadcastScanOutcome
import com.grayvines.roche.ui.reader.formatEditionDateOrNull
import com.grayvines.roche.ui.reader.resolveEffectiveReaderProse
import com.grayvines.roche.ui.shell.canLaunchAudioFullscreenDirectly
import com.grayvines.roche.ui.shell.formatRebroadcastScanMessage
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RebroadcastParityAndRegressionTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `clearing is_local_dirty on rebroadcast tables does not bump table_revisions`() = runTest {
        val env = TestRocheEnv(tempDir, "reb_dirty_rev.preferences_pb")
        try {
            val dao = env.database.dao()
            seedPodcastPair(dao)
            val hlc = HlcTimestamp(1_780_000_000_000L, 1, "n1").encode()
            dao.upsertRebroadcastLink(
                RebroadcastLinkEntity(
                    originalEntryId = EP_V1,
                    rebroadcastEntryId = EP_V2,
                    status = "linked",
                    origin = "manual",
                    createdAt = TS_NEW,
                    updatedAt = TS_NEW,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
            dao.upsertRebroadcastCue(
                RebroadcastCueEntity(
                    entryId = EP_V2,
                    status = "detected",
                    cuesJson = """["title_tag:rerun"]""",
                    createdAt = TS_NEW,
                    updatedAt = TS_NEW,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
            val stampBefore = dao.getRepositoryStamp()
            dao.markRebroadcastLinksCleanByCompositeKeys(listOf("$EP_V1\u001F$EP_V2\u001F$hlc"))
            dao.markRebroadcastCuesCleanByCompositeKeys(listOf("$EP_V2\u001F$hlc"))
            val stampAfter = dao.getRepositoryStamp()
            assertEquals(stampBefore.rebroadcastLinksStamp, stampAfter.rebroadcastLinksStamp)
            assertEquals(stampBefore.rebroadcastCuesStamp, stampAfter.rebroadcastCuesStamp)
        } finally {
            env.close()
        }
    }

    @Test
    fun `equal-HLC echo and sanitized incoming HLC win both clear isLocalDirty`() = runTest {
        val env = TestRocheEnv(tempDir, "reb_dirty_clear.preferences_pb")
        try {
            val dao = env.database.dao()
            seedPodcastPair(dao)
            val hlc1 = HlcTimestamp(1_780_000_000_000L, 1, "n1").encode()
            dao.upsertRebroadcastLink(
                RebroadcastLinkEntity(
                    originalEntryId = EP_V1,
                    rebroadcastEntryId = EP_V2,
                    status = "linked",
                    origin = "auto_match",
                    confidence = 0.9,
                    reasonsJson = """["a","b"]""",
                    createdAt = TS_NEW,
                    updatedAt = TS_NEW,
                    hlc = hlc1,
                    isLocalDirty = true,
                )
            )
            syncSingleLink(env, 2L, hlc1, confidence = 0.9, reasonsJson = """["b","a"]""")
            assertFalse(dao.getRebroadcastLink(EP_V1, EP_V2)!!.isLocalDirty)

            dao.markRebroadcastLinksDirtyForEntries(listOf(EP_V1))
            val hlc2 = HlcTimestamp(1_780_000_060_000L, 1, "srv").encode()
            syncSingleLink(env, 3L, hlc2, confidence = 1.5, reasonsJson = """["same_audio_url"]""")
            val merged = dao.getRebroadcastLink(EP_V1, EP_V2)!!
            assertFalse(merged.isLocalDirty)
            assertEquals(1.0, merged.confidence!!, 1e-9)
        } finally {
            env.close()
        }
    }

    private suspend fun syncSingleLink(
        env: TestRocheEnv,
        syncSeq: Long,
        hlc: String,
        confidence: Double,
        reasonsJson: String,
    ) {
        reconcilePeerSyncResponse(
            dao = env.database.dao(),
            response =
                PeerSyncResponseDto(
                    serverPeerId = "srv",
                    syncSeq = syncSeq,
                    syncTimestamp = TS_NEW,
                    rebroadcastLinks =
                        listOf(
                            SyncRebroadcastLinkDto(
                                originalEntryId = EP_V1,
                                rebroadcastEntryId = EP_V2,
                                status = "linked",
                                origin = "auto_match",
                                confidence = confidence,
                                reasonsJson = reasonsJson,
                                createdAt = TS_NEW,
                                updatedAt = TS_NEW,
                                hlc = hlc,
                            )
                        ),
                ),
            writeLock = env.database.writeLock,
        )
    }

    @Test
    fun `peer sync prunes satisfied rebroadcasts from Up Next and Want on incoming consumption and links`() =
        runTest {
            val env = TestRocheEnv(tempDir, "reb_sync_prune.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedPodcastPair(dao)
                val nowMs = System.currentTimeMillis()
                val qHlc = HlcTimestamp(nowMs, 1, "n1").encode()
                dao.enqueueAudioEntryInTx(EP_V1, nodeId = "n1")
                dao.upsertCollectionEntry(
                    CollectionEntryEntity(
                        collectionId = WANT_TO_READ_COLLECTION_ID,
                        entryId = EP_V1,
                        addedAt = TS_OLD,
                        hlc = qHlc,
                        isLocalDirty = false,
                    )
                )
                val linkHlc = HlcTimestamp(nowMs + 10_000L, 1, "srv").encode()
                val logHlc = HlcTimestamp(nowMs + 60_000L, 1, "srv").encode()
                val linkDto =
                    SyncRebroadcastLinkDto(
                        originalEntryId = EP_V1,
                        rebroadcastEntryId = EP_V2,
                        status = "linked",
                        origin = "auto_match",
                        hasUpdates = false,
                        createdAt = TS_NEW,
                        updatedAt = TS_NEW,
                        hlc = linkHlc,
                    )
                val logDto =
                    SyncConsumptionLogDto(
                        id = "log-sync-v2",
                        entryId = EP_V2,
                        ts = TS_NEW,
                        status = "consumed",
                        hlc = logHlc,
                    )
                reconcilePeerSyncResponse(
                    dao = dao,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncSeq = 4L,
                            syncTimestamp = TS_NEW,
                            rebroadcastLinks = listOf(linkDto),
                            consumptionLog = listOf(logDto),
                        ),
                    writeLock = env.database.writeLock,
                )
                assertTrue(dao.getAudioQueueEntryIds().isEmpty())
                assertNull(dao.getCollectionEntry(WANT_TO_READ_COLLECTION_ID, EP_V1))
                assertFalse(dao.enqueueAudioEntryInTx(EP_V1, nodeId = "n1").changed)
            } finally {
                env.close()
            }
        }

    @Test
    fun `inherited finished guards prevent bogus unfinish, false Diary removal, and duplicate logs`() =
        runTest {
            val env = TestRocheEnv(tempDir, "reb_inherited_guard.preferences_pb")
            try {
                env.repository.catalog.ensureSystemSeeded()
                val dao = env.database.dao()
                seedPodcastPair(dao)
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-v1-orig",
                        entryId = EP_V1,
                        ts = TS_OLD,
                        status = "consumed",
                        createdAt = TS_OLD,
                        hlc = "090-0-n1",
                    )
                )
                env.repository.rebroadcast.linkEntriesManual(EP_V1, EP_V2, hasUpdates = false)
                assertTrue(dao.getItemById(EP_V2)!!.isFinished)

                // Unfinish on inherited-finished v2 must throw with clear explanation.
                val unfinishErr =
                    assertThrows(IllegalStateException::class.java) {
                        kotlinx.coroutines.runBlocking {
                            env.repository.inbox.unfinishFeedItem(EP_V2)
                        }
                    }
                assertTrue(unfinishErr.message.orEmpty().contains("inherited"))

                // Dismissing inherited-finished v2 must also be guarded (matching Server).
                val dismissErr =
                    assertThrows(IllegalStateException::class.java) {
                        kotlinx.coroutines.runBlocking {
                            env.repository.inbox.setArchiveStateWithSnapshot(EP_V2, archived = true)
                        }
                    }
                assertTrue(dismissErr.message.orEmpty().contains("inherited"))

                // Restoring v2 with wasFinished = true must NOT create a duplicate Diary log on v2!
                env.repository.inbox.restoreStatus(
                    itemId = EP_V2,
                    status = ItemStatus.ARCHIVED,
                    readAt = null,
                    wasFinished = true,
                    previousProgress = 1.0,
                )
                assertFalse(dao.hasConsumedLogForEntry(EP_V2))
            } finally {
                env.close()
            }
        }

    @Test
    fun `recency progress carry-over, unplayable-latest Up Next preservation, and edition date formatting`() =
        runTest {
            val env = TestRocheEnv(tempDir, "reb_progress_and_ui.preferences_pb")
            try {
                val dao = env.database.dao()
                seedPodcastPair(dao, v2Playable = false)
                dao.enqueueAudioEntryInTx(EP_V1, nodeId = "n1")
                env.repository.rebroadcast.linkEntriesManual(EP_V1, EP_V2, hasUpdates = false)

                // Unplayable latest v2 preserves playable queued v1 in Up Next.
                assertEquals(listOf(EP_V1), dao.getAudioQueueEntryIds())

                // v1 at 0.45 @ T1 carries over to untouched v2 (0.0); seeking v2 back to 0.12 @ T2
                // wins!
                val v1State = dao.getEntryStateById(EP_V1)!!
                dao.upsertEntryState(
                    v1State.copy(progress = 0.45, interactionUpdatedAt = "2026-04-01T10:00:00Z")
                )
                assertEquals(0.45, dao.getItemById(EP_V2)!!.readProgress, 1e-6)
                dao.setItemReadProgress(EP_V2, 0.12, null, "n1")
                val v2State = dao.getEntryStateById(EP_V2)!!
                dao.upsertEntryState(v2State.copy(interactionUpdatedAt = "2026-04-02T10:00:00Z"))
                assertEquals(0.12, dao.getItemById(EP_V2)!!.readProgress, 1e-6)
                val proj = loadReaderRebroadcastBundleFromDao(dao, EP_V2, exactEdition = true)!!
                assertEquals(0.12, proj.resolvedEntry.readProgress, 1e-6)

                // Edition calendar dates always include the year, and scan toast covers all
                // counters.
                assertEquals("Sep 12, 2024", formatEditionDateOrNull(TS_OLD))
                val msg =
                    formatRebroadcastScanMessage(
                        RebroadcastScanOutcome(
                            usedServer = true,
                            serverConfigured = true,
                            linksUpdated = 2,
                            cuesCreated = 1,
                            queuePruned = 3,
                        )
                    )
                assertTrue(msg.contains("Updated 2 links"))
                assertTrue(msg.contains("Flagged 1 self-declared rebroadcast"))
                assertTrue(msg.contains("3 Up Next pruned"))
            } finally {
                env.close()
            }
        }

    @Test
    fun `same-batch collectionEntries and rebroadcastLinks prunes Up Next against local consumption`() =
        runTest {
            val env = TestRocheEnv(tempDir, "reb_sync_order.preferences_pb")
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()
                seedPodcastPair(dao)
                val baseMs = System.currentTimeMillis() + 60_000L
                val queueHlc = HlcTimestamp(baseMs + 100L, 1, "srv").encode()
                val linkHlc = HlcTimestamp(baseMs + 150L, 1, "srv").encode()
                val consumeHlc = HlcTimestamp(baseMs + 200L, 1, "local").encode()
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-local-v2",
                        entryId = EP_V2,
                        ts = TS_NEW,
                        status = "consumed",
                        notes = null,
                        createdAt = TS_NEW,
                        hlc = consumeHlc,
                        isLocalDirty = true,
                    )
                )
                reconcilePeerSyncResponse(
                    dao = dao,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncSeq = 5L,
                            collectionEntries =
                                listOf(
                                    SyncCollectionEntryDto(
                                        collectionId = UP_NEXT_COLLECTION_ID,
                                        entryId = EP_V1,
                                        position = 1.0,
                                        addedAt = TS_OLD,
                                        hlc = queueHlc,
                                    )
                                ),
                            rebroadcastLinks =
                                listOf(
                                    SyncRebroadcastLinkDto(
                                        originalEntryId = EP_V1,
                                        rebroadcastEntryId = EP_V2,
                                        status = "linked",
                                        origin = "auto_match",
                                        createdAt = TS_NEW,
                                        updatedAt = TS_NEW,
                                        hlc = linkHlc,
                                    )
                                ),
                        ),
                    writeLock = env.database.writeLock,
                )
                assertNull(dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, EP_V1))
            } finally {
                env.close()
            }
        }

    @Test
    fun `null-URL Up Next swap records tombstone and updated rebroadcast batch-dismiss protects in-progress original`() =
        runTest {
            val env = TestRocheEnv(tempDir, "reb_null_url_and_batch.preferences_pb")
            try {
                val dao = env.database.dao()
                env.repository.catalog.ensureSystemSeeded()
                seedPodcastPair(dao)
                dao.upsertEntry(dao.getEntryById(EP_V1)!!.copy(url = null))
                dao.upsertEntry(dao.getEntryById(EP_V2)!!.copy(url = null))
                dao.enqueueAudioEntryInTx(EP_V1, nodeId = "n1")
                val swapped = dao.replaceUpNextEntryInPlaceInTx(EP_V1, EP_V2, TS_NEW, nodeId = "n1")
                assertTrue(swapped)
                val tomb =
                    dao.getTombstone(
                        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                        collectionEntryNaturalKey(UP_NEXT_COLLECTION_ID, EP_V1),
                    )
                assertTrue(tomb != null && tomb.isLocalDirty)
                val newRow = dao.getCollectionEntry(UP_NEXT_COLLECTION_ID, EP_V2)!!
                assertTrue(newRow.isLocalDirty)

                // Updated rebroadcast (has_updates = true) must remain protected from batch
                // dismiss while older unread EP_V1 is in progress (0.45), even off Up Next.
                dao.deleteCollectionEntry(UP_NEXT_COLLECTION_ID, EP_V2)
                env.repository.rebroadcast.linkEntriesManual(EP_V1, EP_V2, hasUpdates = true)
                val blocked = dao.getBatchDismissibleUnreadInboxIds(limit = 20)
                assertFalse(EP_V2 in blocked)
                val v1State = dao.getEntryStateById(EP_V1)!!
                dao.upsertEntryState(v1State.copy(inboxState = "dismissed"))
                val allowed = dao.getBatchDismissibleUnreadInboxIds(limit = 20)
                assertTrue(EP_V2 in allowed)
            } finally {
                env.close()
            }
        }

    @Test
    fun `plain-text fallback overrides sparse HTML, raw entry_state beats stale intermediate carry-over, and audio fast-path guards`() {
        val sparseLatest =
            toInboxEntry(
                createSavedItemEntity(
                        url = "https://feeds.example/p-v2",
                        title = "Ep (Rerun)",
                        hostTitle = "Parity Cast",
                        type = ContentType.AUDIO,
                        explicitId = EP_V2,
                    )
                    .copy(
                        entryKind = EntryKind.PODCAST_EPISODE.wireValue,
                        contentHtml = "<p>Rerun!</p>",
                        audioUrl = "https://cdn.example/p-v2.mp3",
                    ),
                emptyList(),
            )
        val plainFallbackBundle =
            ReaderRebroadcastBundle(
                requestedEntryId = EP_V2,
                resolvedEntryId = EP_V2,
                redirectedToLatest = false,
                originalPublishedAt = TS_OLD,
                editions = emptyList(),
                newerUnconsumedEdition = null,
                standalone = null,
                richerProseHtml = null,
                richerProseText = "Detailed original show notes.".repeat(20),
                richerProseEntryId = EP_V1,
                richerProseBaseUrl = "https://feeds.example/p-v1",
                richerProsePublishedAt = TS_OLD,
            )
        val fallbackProse = resolveEffectiveReaderProse(sparseLatest, null, plainFallbackBundle)
        assertNull(fallbackProse.html)
        assertEquals(plainFallbackBundle.richerProseText, fallbackProse.plainTextOverride)

        val hydratedLatest =
            sparseLatest.copy(contentHtml = "<p>${"Full hydrated show notes ".repeat(20)}</p>")
        val hydratedProse = resolveEffectiveReaderProse(hydratedLatest, null, plainFallbackBundle)
        assertEquals(hydratedLatest.contentHtml, hydratedProse.html)
        assertNull(hydratedProse.plainTextOverride)

        // Raw entry_state progress ignores SQL-carried progress stamped with E2's newer timestamp.
        val e1 =
            sparseLatest.copy(
                id = "e1",
                readProgress = 0.80,
                interactionUpdatedAt = "2026-01-01T00:00:00Z",
            )
        val e2 =
            sparseLatest.copy(
                id = "e2",
                readProgress = 0.80,
                interactionUpdatedAt = "2026-05-01T00:00:00Z",
            )
        val e4 =
            sparseLatest.copy(
                id = "e4",
                readProgress = 0.30,
                interactionUpdatedAt = "2026-03-01T00:00:00Z",
            )
        val rawStates =
            mapOf(
                "e1" to
                    EntryStateEntity(
                        "e1",
                        progress = 0.80,
                        interactionUpdatedAt = "2026-01-01T00:00:00Z",
                        updatedAt = TS_NEW,
                    ),
                "e2" to
                    EntryStateEntity(
                        "e2",
                        progress = 0.0,
                        interactionUpdatedAt = "2026-05-01T00:00:00Z",
                        updatedAt = TS_NEW,
                    ),
                "e4" to
                    EntryStateEntity(
                        "e4",
                        progress = 0.30,
                        interactionUpdatedAt = "2026-03-01T00:00:00Z",
                        updatedAt = TS_NEW,
                    ),
            )
        val links =
            listOf(
                RebroadcastLinkEntity(
                    "e1",
                    "e2",
                    "linked",
                    "auto_match",
                    createdAt = TS_OLD,
                    updatedAt = TS_OLD,
                ),
                RebroadcastLinkEntity(
                    "e2",
                    "e4",
                    "linked",
                    "auto_match",
                    createdAt = TS_NEW,
                    updatedAt = TS_NEW,
                ),
            )
        assertEquals(
            0.30,
            computeDirectionalCarryOverProgress(e4, listOf(e1, e2, e4), links, rawStates),
            1e-6,
        )

        assertTrue(canLaunchAudioFullscreenDirectly(sparseLatest))
        assertFalse(canLaunchAudioFullscreenDirectly(sparseLatest.copy(audioUrl = null)))
        assertFalse(canLaunchAudioFullscreenDirectly(sparseLatest.copy(hasLinkedVideo = true)))
    }

    private suspend fun seedPodcastPair(dao: RocheDao, v2Playable: Boolean = true) {
        dao.upsertFeed(
            FeedRow(
                id = FEED_POD,
                title = "Parity Cast",
                url = "https://feeds.example/parity.xml",
                feedType = FeedType.PODCAST.wireValue,
                showInInbox = true,
            )
        )
        dao.upsertItem(
            createSavedItemEntity(
                    url = "https://feeds.example/p-v1",
                    title = "Episode One",
                    hostTitle = "Parity Cast",
                    type = ContentType.AUDIO,
                    explicitId = EP_V1,
                )
                .copy(
                    feedId = FEED_POD,
                    feedTitle = "Parity Cast",
                    entryKind = EntryKind.PODCAST_EPISODE.wireValue,
                    publishedAt = TS_OLD,
                    createdAt = TS_OLD,
                    audioUrl = "https://cdn.example/p-v1.mp3",
                    readProgress = 0.45,
                )
        )
        dao.upsertItem(
            createSavedItemEntity(
                    url = "https://feeds.example/p-v2",
                    title = "Episode One (Rerun)",
                    hostTitle = "Parity Cast",
                    type = if (v2Playable) ContentType.AUDIO else ContentType.ARTICLE,
                    explicitId = EP_V2,
                )
                .copy(
                    feedId = FEED_POD,
                    feedTitle = "Parity Cast",
                    entryKind =
                        if (v2Playable) {
                            EntryKind.PODCAST_EPISODE.wireValue
                        } else {
                            EntryKind.ARTICLE.wireValue
                        },
                    publishedAt = TS_NEW,
                    createdAt = TS_NEW,
                    audioUrl = if (v2Playable) "https://cdn.example/p-v2.mp3" else null,
                    readProgress = 0.0,
                )
        )
    }

    private companion object {
        const val FEED_POD = "feed-pod-parity"
        const val EP_V1 = "ep-parity-v1"
        const val EP_V2 = "ep-parity-v2"
        const val TS_OLD = "2024-09-12T10:00:00Z"
        const val TS_NEW = "2026-12-16T10:00:00Z"
    }
}
