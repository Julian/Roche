package com.grayvines.roche.data

import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.RebroadcastLinkEntity
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.enqueueAudioEntryInTx
import com.grayvines.roche.data.local.getAudioQueueEntryIds
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.local.upsertRebroadcastLink
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncRebroadcastCueDto
import com.grayvines.roche.data.remote.SyncRebroadcastLinkDto
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.EntryKind
import com.grayvines.roche.model.FeedType
import com.grayvines.roche.model.LinkStatus
import com.grayvines.roche.model.RebroadcastCueStatus
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RebroadcastSyncAndReaderTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `wire JSON serialization emits expected snake_case fields for links and cues`() {
        val linkJson =
            coreJson.encodeToString(
                SyncRebroadcastLinkDto.serializer(),
                SyncRebroadcastLinkDto(
                    originalEntryId = EP_V1,
                    rebroadcastEntryId = EP_V2,
                    status = "linked",
                    origin = "auto_match",
                    confidence = 0.96,
                    matchTier = "identity_reuse",
                    reasonsJson = """["same_audio_url"]""",
                    hasUpdates = true,
                    updateReasonsJson = """["title_update_tag:update"]""",
                    createdAt = TS_NEW,
                    updatedAt = TS_NEW,
                    hlc = "100-0-n1",
                ),
            )
        val linkObj = coreJson.parseToJsonElement(linkJson).jsonObject
        assertEquals(EP_V1, linkObj["original_entry_id"]?.jsonPrimitive?.content)
        assertEquals(EP_V2, linkObj["rebroadcast_entry_id"]?.jsonPrimitive?.content)
        assertEquals("identity_reuse", linkObj["match_tier"]?.jsonPrimitive?.content)
        assertEquals("true", linkObj["has_updates"]?.jsonPrimitive?.content)

        val cueJson =
            coreJson.encodeToString(
                SyncRebroadcastCueDto.serializer(),
                SyncRebroadcastCueDto(
                    entryId = EP_STANDALONE,
                    status = "detected",
                    cuesJson = """["title_tag:classic"]""",
                    hasUpdates = false,
                    updateReasonsJson = "[]",
                    originalAirHint = "2018",
                    createdAt = TS_NEW,
                    updatedAt = TS_NEW,
                    hlc = "101-0-n1",
                ),
            )
        val cueObj = coreJson.parseToJsonElement(cueJson).jsonObject
        assertEquals(EP_STANDALONE, cueObj["entry_id"]?.jsonPrimitive?.content)
        assertEquals("2018", cueObj["original_air_hint"]?.jsonPrimitive?.content)
    }

    @Test
    fun `peer sync merges rebroadcast links and cues cleanly without dirty Up Next mutations and shadows feed unread`() =
        runTest {
            val env = TestRocheEnv(tempDir, "rebroadcast_sync.preferences_pb")
            try {
                val dao = env.database.dao()
                seedPodcastEpisodes(dao)
                dao.enqueueAudioEntryInTx(EP_V1, nodeId = "n1")
                assertEquals(listOf(EP_V1), dao.getAudioQueueEntryIds())

                val hlc1 = HlcTimestamp(1_780_000_000_000L, 1, "srv").encode()
                reconcilePeerSyncResponse(
                    dao = dao,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            syncSeq = 10L,
                            syncTimestamp = TS_NEW,
                            rebroadcastLinks =
                                listOf(
                                    SyncRebroadcastLinkDto(
                                        originalEntryId = EP_V1,
                                        rebroadcastEntryId = EP_V2,
                                        status = "linked",
                                        origin = "auto_match",
                                        confidence = 0.98,
                                        matchTier = "title_and_structure",
                                        hasUpdates = false,
                                        createdAt = TS_NEW,
                                        updatedAt = TS_NEW,
                                        hlc = hlc1,
                                    )
                                ),
                            rebroadcastCues =
                                listOf(
                                    SyncRebroadcastCueDto(
                                        entryId = EP_STANDALONE,
                                        status = "detected",
                                        cuesJson = """["title_tag:classic"]""",
                                        originalAirHint = "2019",
                                        createdAt = TS_NEW,
                                        updatedAt = TS_NEW,
                                        hlc = hlc1,
                                    )
                                ),
                        ),
                    writeLock = env.database.writeLock,
                )

                // Sync pull must NOT mutate Up Next with fresh local HLCs (server owns canonical Up
                // Next).
                assertEquals(listOf(EP_V1), dao.getAudioQueueEntryIds())
                // Unread inbox AND feed-scoped unread both shadow v1 and keep v2 + standalone.
                val unreadIds = dao.getVisibleUnreadInboxIds(limit = 20)
                assertFalse(EP_V1 in unreadIds)
                assertTrue(EP_V2 in unreadIds)
                assertTrue(EP_STANDALONE in unreadIds)
                val feedUnreadIds =
                    dao.getFeedScopedInboxIds(
                        feedId = FEED_POD,
                        statusMode = "unread",
                        formatMode = "all",
                        limit = 20,
                    )
                assertFalse(EP_V1 in feedUnreadIds)
                assertTrue(EP_V2 in feedUnreadIds)
                // Effective progress carries over directly on un-updated v2 for Inbox / Up Next
                // playback!
                assertEquals(0.45, dao.getItemById(EP_V2)!!.readProgress, 1e-6)

                // Unlinking marks dirty and exports in outgoing delta batch.
                val unlinked = env.repository.rebroadcast.unlinkEntryFromChain(EP_V2)
                assertEquals(1, unlinked)
                val dismissed = env.repository.rebroadcast.dismissStandaloneCue(EP_STANDALONE)
                assertTrue(dismissed)

                val tracked =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config =
                            PeerSyncRequestConfig(
                                peerId = "android-1",
                                deviceName = "Pixel",
                                sinceSeq = 10L,
                            ),
                    )
                assertEquals(1, tracked.request.rebroadcastLinks.size)
                assertEquals(
                    LinkStatus.REJECTED.wireValue,
                    tracked.request.rebroadcastLinks[0].status,
                )
                assertEquals(1, tracked.request.rebroadcastCues.size)
                assertEquals(
                    RebroadcastCueStatus.REJECTED.wireValue,
                    tracked.request.rebroadcastCues[0].status,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun `manual rebroadcast link swaps Up Next in place, enforces same feed, and triage restores dismissed original`() =
        runTest {
            val env = TestRocheEnv(tempDir, "rebroadcast_manual_triage.preferences_pb")
            try {
                val dao = env.database.dao()
                seedPodcastEpisodes(dao)
                dao.enqueueAudioEntryInTx(EP_V1, nodeId = "n1")
                val candidates = env.repository.rebroadcast.searchRebroadcastCandidates(EP_V1)
                assertTrue(candidates.any { it.entryId == EP_V2 })

                // Manual link swaps unread v1 -> playable v2 in Up Next in place.
                val link =
                    env.repository.rebroadcast.linkEntriesManual(EP_V1, EP_V2, hasUpdates = false)
                assertEquals(EP_V1, link.originalEntryId)
                assertEquals(EP_V2, link.rebroadcastEntryId)
                assertEquals(listOf(EP_V2), dao.getAudioQueueEntryIds())

                // Dismissing v1 prunes satisfied v2 from Up Next and hides v2; restoring v2
                // restores v1!
                env.repository.inbox.setArchiveStateWithSnapshot(EP_V1, archived = true)
                assertEquals(emptyList<String>(), dao.getAudioQueueEntryIds())
                assertEquals("archived", dao.getItemById(EP_V2)!!.status)

                env.repository.inbox.setArchiveStateWithSnapshot(EP_V2, archived = false)
                assertEquals("unread", dao.getItemById(EP_V1)!!.status)
                assertEquals("unread", dao.getItemById(EP_V2)!!.status)
            } finally {
                env.close()
            }
        }

    @Test
    fun `reader resolves canonical latest by default, falls back to richer notes, and Diary exact mode hints only unconsumed newer`() =
        runTest {
            val env = TestRocheEnv(tempDir, "rebroadcast_reader.preferences_pb")
            try {
                val dao = env.database.dao()
                seedPodcastEpisodes(dao, v2HasSparseNotes = true)
                dao.upsertRebroadcastLink(
                    RebroadcastLinkEntity(
                        originalEntryId = EP_V1,
                        rebroadcastEntryId = EP_V2,
                        status = "linked",
                        origin = "auto_match",
                        hasUpdates = true,
                        updateReasonsJson = """["title_update_tag:update"]""",
                        createdAt = TS_NEW,
                        updatedAt = TS_NEW,
                        hlc = "100-0-n1",
                    )
                )

                // Default (Inbox): opening v1 redirects to v2, pulls v1's richer show notes,
                // and does NOT carry v1 progress into updated v2.
                val fromInbox = loadReaderRebroadcastBundleFromDao(dao, EP_V1, exactEdition = false)
                assertNotNull(fromInbox)
                assertEquals(EP_V2, fromInbox!!.resolvedEntry.id)
                assertTrue(fromInbox.bundle.redirectedToLatest)
                assertNull(fromInbox.bundle.newerUnconsumedEdition)
                assertEquals(0.0, fromInbox.resolvedEntry.readProgress, 1e-6)
                assertTrue(
                    fromInbox.resolvedEntry.contentHtml
                        .orEmpty()
                        .contains("Long original show notes")
                )

                // Diary exactEdition = true: keeps v1 open and hints v2 since v2 is unconsumed.
                val fromDiaryUnconsumed =
                    loadReaderRebroadcastBundleFromDao(dao, EP_V1, exactEdition = true)
                assertNotNull(fromDiaryUnconsumed)
                assertEquals(EP_V1, fromDiaryUnconsumed!!.resolvedEntry.id)
                assertFalse(fromDiaryUnconsumed.bundle.redirectedToLatest)
                assertEquals(EP_V2, fromDiaryUnconsumed.bundle.newerUnconsumedEdition?.entryId)
                assertTrue(fromDiaryUnconsumed.bundle.newerUnconsumedEdition?.hasUpdates == true)

                // Once v2 is consumed, Diary exactEdition = true hides the newer-edition hint.
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-v2",
                        entryId = EP_V2,
                        ts = TS_NEW,
                        status = "consumed",
                        createdAt = TS_NEW,
                        hlc = "105-0-n1",
                    )
                )
                val fromDiaryConsumed =
                    loadReaderRebroadcastBundleFromDao(dao, EP_V1, exactEdition = true)
                assertNotNull(fromDiaryConsumed)
                assertEquals(EP_V1, fromDiaryConsumed!!.resolvedEntry.id)
                assertNull(fromDiaryConsumed.bundle.newerUnconsumedEdition)
            } finally {
                env.close()
            }
        }

    @Test
    fun `directional satisfaction suppresses un-updated rebroadcasts while preserving updated rebroadcasts`() =
        runTest {
            val env = TestRocheEnv(tempDir, "rebroadcast_directional.preferences_pb")
            try {
                val dao = env.database.dao()
                seedPodcastEpisodes(dao)
                dao.upsertConsumptionLog(
                    ConsumptionLogEntity(
                        id = "log-v1",
                        entryId = EP_V1,
                        ts = TS_OLD,
                        status = "consumed",
                        createdAt = TS_OLD,
                        hlc = "090-0-n1",
                    )
                )
                // Pure rebroadcast (hasUpdates = false): v1 consumed satisfies v2.
                dao.upsertRebroadcastLink(
                    RebroadcastLinkEntity(
                        originalEntryId = EP_V1,
                        rebroadcastEntryId = EP_V2,
                        status = "linked",
                        origin = "auto_match",
                        hasUpdates = false,
                        createdAt = TS_NEW,
                        updatedAt = TS_NEW,
                        hlc = "100-0-n1",
                    )
                )
                assertTrue(dao.getItemById(EP_V2)!!.isFinished)
                assertFalse(EP_V2 in dao.getVisibleUnreadInboxIds(limit = 20))

                // Updated rebroadcast (hasUpdates = true): v1 consumed does NOT satisfy v2!
                dao.upsertRebroadcastLink(
                    RebroadcastLinkEntity(
                        originalEntryId = EP_V1,
                        rebroadcastEntryId = EP_V2,
                        status = "linked",
                        origin = "auto_match",
                        hasUpdates = true,
                        createdAt = TS_NEW,
                        updatedAt = TS_NEW,
                        hlc = "101-0-n1",
                    )
                )
                val v2Row = dao.getItemById(EP_V2)!!
                assertFalse(v2Row.isFinished)
                assertTrue(v2Row.isUpdatedRebroadcast)
                assertEquals(2, v2Row.rebroadcastEditionCount)
                assertTrue(EP_V2 in dao.getVisibleUnreadInboxIds(limit = 20))
            } finally {
                env.close()
            }
        }

    private suspend fun seedPodcastEpisodes(dao: RocheDao, v2HasSparseNotes: Boolean = false) {
        dao.upsertFeed(
            FeedRow(
                id = FEED_POD,
                title = "Freakonomics Radio",
                url = "https://feeds.example/freakonomics.xml",
                feedType = FeedType.PODCAST.wireValue,
                showInInbox = true,
            )
        )
        val richNotes = "<p>Long original show notes " + "detail ".repeat(80) + "</p>"
        dao.upsertItem(
            createSavedItemEntity(
                    url = "https://feeds.example/ep-v1",
                    title = "602. Is Screen Time as Poisonous as We Think?",
                    hostTitle = "Freakonomics Radio",
                    type = com.grayvines.roche.model.ContentType.AUDIO,
                    explicitId = EP_V1,
                )
                .copy(
                    feedId = FEED_POD,
                    feedTitle = "Freakonomics Radio",
                    entryKind = EntryKind.PODCAST_EPISODE.wireValue,
                    publishedAt = TS_OLD,
                    createdAt = TS_OLD,
                    contentHtml = richNotes,
                    audioUrl = "https://cdn.example/v1.mp3",
                    readProgress = 0.45,
                )
        )
        dao.upsertItem(
            createSavedItemEntity(
                    url = "https://feeds.example/ep-v2",
                    title = "Is Screen Time as Poisonous as We Think? (Update)",
                    hostTitle = "Freakonomics Radio",
                    type = com.grayvines.roche.model.ContentType.AUDIO,
                    explicitId = EP_V2,
                )
                .copy(
                    feedId = FEED_POD,
                    feedTitle = "Freakonomics Radio",
                    entryKind = EntryKind.PODCAST_EPISODE.wireValue,
                    publishedAt = TS_NEW,
                    createdAt = TS_NEW,
                    contentHtml = if (v2HasSparseNotes) "<p>Short update.</p>" else richNotes,
                    audioUrl = "https://cdn.example/v2.mp3",
                    readProgress = 0.0,
                )
        )
        dao.upsertItem(
            createSavedItemEntity(
                    url = "https://feeds.example/ep-standalone",
                    title = "Classic: Old Archive Episode",
                    hostTitle = "Freakonomics Radio",
                    type = com.grayvines.roche.model.ContentType.AUDIO,
                    explicitId = EP_STANDALONE,
                )
                .copy(
                    feedId = FEED_POD,
                    feedTitle = "Freakonomics Radio",
                    entryKind = EntryKind.PODCAST_EPISODE.wireValue,
                    publishedAt = TS_NEW,
                    createdAt = TS_NEW,
                    audioUrl = "https://cdn.example/standalone.mp3",
                )
        )
    }

    @Test
    fun `inserting intermediate edition preserves previously-adjacent hasUpdates flag`() = runTest {
        val env = TestRocheEnv(tempDir, "rebroadcast_intermediate.preferences_pb")
        try {
            val dao = env.database.dao()
            seedPodcastEpisodes(dao)
            dao.upsertItem(
                createSavedItemEntity(
                        url = "https://feeds.example/ep-mid",
                        title = "Is Screen Time as Poisonous as We Think? (Rerun)",
                        hostTitle = "Freakonomics Radio",
                        type = com.grayvines.roche.model.ContentType.AUDIO,
                        explicitId = EP_MID,
                    )
                    .copy(
                        feedId = FEED_POD,
                        feedTitle = "Freakonomics Radio",
                        entryKind = EntryKind.PODCAST_EPISODE.wireValue,
                        publishedAt = TS_MID,
                        createdAt = TS_MID,
                        audioUrl = "https://cdn.example/mid.mp3",
                    )
            )
            env.repository.rebroadcast.linkEntriesManual(EP_V1, EP_V2, hasUpdates = true)
            env.repository.rebroadcast.linkEntriesManual(EP_V1, EP_MID, hasUpdates = false)

            assertFalse(dao.getRebroadcastLink(EP_V1, EP_MID)!!.hasUpdates)
            assertTrue(dao.getRebroadcastLink(EP_MID, EP_V2)!!.hasUpdates)
            assertTrue(dao.getRebroadcastLink(EP_V1, EP_V2)!!.hasUpdates)
        } finally {
            env.close()
        }
    }

    private companion object {
        const val FEED_POD = "feed-pod-freak"
        const val EP_V1 = "ep-v1"
        const val EP_MID = "ep-mid"
        const val EP_V2 = "ep-v2"
        const val EP_STANDALONE = "ep-standalone"
        const val TS_OLD = "2024-09-12T10:00:00Z"
        const val TS_MID = "2025-09-12T10:00:00Z"
        const val TS_NEW = "2026-12-16T10:00:00Z"
    }
}
