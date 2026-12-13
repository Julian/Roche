@file:Suppress("StringLiteralDuplication", "MagicNumber")

package com.grayvines.roche.data

import com.grayvines.roche.core.coreJson
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryStateEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.hasPodcastSettings
import com.grayvines.roche.data.remote.parseItemJson
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.NewEpisodesAction
import com.grayvines.roche.model.PodcastFeedSettings
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PodcastSettingsAndVideoSyncTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `SyncFeedSourceDto decodes legacy wire payload with absent podcast settings`() {
        val legacyJson =
            """{"feed_url":"https://pod.example.com/feed.xml","source_type":"podcast","poll_interval":30}"""
        val decoded = coreJson.decodeFromString(SyncFeedSourceDto.serializer(), legacyJson)
        assertFalse(decoded.hasPodcastSettings())
        assertNull(decoded.autoDownloadEpisodes)
        assertNull(decoded.customPlaybackSpeed)
        assertNull(decoded.skipIntroSecs)
        assertNull(decoded.skipEndingSecs)
        assertNull(decoded.skipSilence)
        assertNull(decoded.newEpisodesAction)
        assertNull(decoded.includeFilter)
        assertNull(decoded.excludeFilter)
        assertNull(decoded.minDurationSecs)
    }

    @Test
    fun `SyncFeedSourceDto serializes all 9 podcast settings with exact wire keys`() {
        val dto =
            SyncFeedSourceDto(
                feedUrl = "https://pod.example.com/feed.xml",
                sourceType = "podcast",
                autoDownloadEpisodes = true,
                customPlaybackSpeed = 1.75f,
                skipIntroSecs = 45,
                skipEndingSecs = 60,
                skipSilence = true,
                newEpisodesAction = "queue_bottom",
                includeFilter = "deep dive",
                excludeFilter = "trailer",
                minDurationSecs = 600,
            )
        val encoded = coreJson.encodeToString(SyncFeedSourceDto.serializer(), dto)
        val obj = coreJson.parseToJsonElement(encoded) as JsonObject
        assertEquals(true, obj["auto_download_episodes"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(1.75f, obj["custom_playback_speed"]?.jsonPrimitive?.floatOrNull)
        assertEquals(45, obj["skip_intro_secs"]?.jsonPrimitive?.intOrNull)
        assertEquals(60, obj["skip_ending_secs"]?.jsonPrimitive?.intOrNull)
        assertEquals(true, obj["skip_silence"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("queue_bottom", obj["new_episodes_action"]?.jsonPrimitive?.contentOrNull)
        assertEquals("deep dive", obj["include_filter"]?.jsonPrimitive?.contentOrNull)
        assertEquals("trailer", obj["exclude_filter"]?.jsonPrimitive?.contentOrNull)
        assertEquals(600, obj["min_duration_secs"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun `PeerSyncOut and PeerSyncIn round-trip all 9 podcast settings with HLC LWW`() = runTest {
        ManagedTestDatabase().use { peerA ->
            ManagedTestDatabase().use { peerB ->
                val daoA = peerA.database.dao()
                val daoB = peerB.database.dao()
                val hlc1 = "001795000000000-0001-peerA"
                val hlc2 = "001796000000000-0001-peerB"
                val hlcStale = "001794000000000-0001-old"

                daoA.upsertFeed(
                    buildConfiguredPodcastFeedRow(hlc1),
                    markDirty = true,
                    hlcOverride = hlc1,
                )
                val outgoing =
                    buildTrackedPeerSyncRequest(
                        dao = daoA,
                        config = PeerSyncRequestConfig(peerId = "peerA", deviceName = "Pixel"),
                    )
                assertWirePodcastSettings(
                    outgoing.request.entries.single { it.id == "pod-1" }.feedSource!!
                )

                reconcilePeerSyncResponse(
                    dao = daoB,
                    writeLock = peerB.database.writeLock,
                    response =
                        PeerSyncResponseDto(
                            serverPeerId = "srv",
                            entries = outgoing.request.entries,
                        ),
                )
                assertStoredPodcastSettings(daoB.getFeedSourceById("pod-1")!!)

                daoB.upsertFeed(
                    daoB.getFeedById("pod-1")!!.copy(skipIntroSecs = 90, skipSilence = true),
                    markDirty = true,
                    hlcOverride = hlc2,
                )
                reconcilePeerSyncResponse(
                    dao = daoB,
                    writeLock = peerB.database.writeLock,
                    response = buildStalePodcastSyncResponse(hlcStale),
                )
                val afterStale = daoB.getFeedSourceById("pod-1")!!
                assertEquals(90, afterStale.skipIntroSecs)
                assertEquals(true, afterStale.skipSilence)
                assertTrue(afterStale.isLocalDirty)
            }
        }
    }

    @Test
    fun `FeedRepository podcast setting mutations mark feed dirty and tick HLC`() = runTest {
        val env = TestRocheEnv(tempDir, "podcast_repo_settings.preferences_pb")
        try {
            val repo =
                mockRepository(
                    database = env.database,
                    settings = env.settings,
                    transport = { HttpResponse(200, "") },
                )
            val dao = env.database.dao()
            dao.upsertFeed(
                FeedRow(
                    id = "pod-repo",
                    title = "Repo Pod",
                    url = "https://pod.example.com/feed.xml",
                    feedType = "podcast",
                    hlc = "001795000000000-0000-seed",
                    isLocalDirty = false,
                )
            )

            repo.setFeedAutoDownload("pod-repo", true)
            assertTrue(dao.getFeedSourceById("pod-repo")!!.autoDownloadEpisodes)
            assertTrue(dao.getFeedSourceById("pod-repo")!!.isLocalDirty)

            repo.setFeedPlaybackSpeed("pod-repo", 2.0f)
            assertEquals(2.0f, dao.getFeedSourceById("pod-repo")!!.customPlaybackSpeed)

            val updated =
                repo
                    .updatePodcastFeedSettings(
                        "pod-repo",
                        PodcastFeedSettings(
                            autoDownloadEpisodes = true,
                            customPlaybackSpeed = 1.25f,
                            skipIntroSecs = 9999,
                            skipEndingSecs = -5,
                            skipSilence = true,
                            newEpisodesAction = NewEpisodesAction.QUEUE_BOTTOM,
                            includeFilter = "  science  ",
                            excludeFilter = "  ads ",
                            minDurationSecs = 120,
                        ),
                    )
                    .getOrThrow()
            assertEquals(3600, updated.skipIntroSecs)
            assertEquals(0, updated.skipEndingSecs)
            assertEquals("science", updated.includeFilter)
            assertEquals("ads", updated.excludeFilter)

            val stored = dao.getFeedSourceById("pod-repo")!!
            assertEquals(3600, stored.skipIntroSecs)
            assertEquals("queue_bottom", stored.newEpisodesAction)
            assertEquals(120, stored.minDurationSecs)
            assertTrue(stored.isLocalDirty)
        } finally {
            env.close()
        }
    }

    @Test
    fun `PeerSyncOut and PeerSyncIn sync public video_url and reject private video_url`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedDirtyVideoPodcastEpisode(managed)

                val outBatch =
                    buildTrackedPeerSyncRequest(
                        dao = dao,
                        config = PeerSyncRequestConfig(peerId = "peerA", deviceName = "Pixel"),
                    )
                assertEquals(
                    "https://cdn.example.com/ep1.mp4",
                    outBatch.request.entries.single { it.id == "vid-ep-1" }.content?.videoUrl,
                )

                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response = buildIncomingVideoEpisodesResponse("001797000000000-0001-srv"),
                )
                assertNull(dao.getEntryContentById("vid-ep-2")?.videoUrl)
                val ep3Content = dao.getEntryContentById("vid-ep-3")
                assertNotNull(ep3Content)
                assertEquals("https://cdn.example.com/ep3.mp4", ep3Content?.videoUrl)
                assertEquals("30:00", ep3Content?.duration)

                val remoteItem =
                    parseItemJson(
                        """{"id":"vid-ep-3","title":"Public Video Ep","url":"https://pod.example.com/ep3","content_type":"video","video_url":"https://cdn.example.com/ep3.mp4"}"""
                    )
                assertEquals("https://cdn.example.com/ep3.mp4", remoteItem.videoUrl)
            }
        }

    private fun buildConfiguredPodcastFeedRow(hlc: String): FeedRow =
        FeedRow(
            id = "pod-1",
            title = "Deep Tech",
            url = "https://pod.example.com/rss.xml",
            feedType = "podcast",
            autoDownloadEpisodes = true,
            customPlaybackSpeed = 1.5f,
            skipIntroSecs = 30,
            skipEndingSecs = 20,
            skipSilence = false,
            newEpisodesAction = "queue_top",
            includeFilter = "systems",
            excludeFilter = "promo",
            minDurationSecs = 180,
            hlc = hlc,
            isLocalDirty = true,
        )

    private fun assertWirePodcastSettings(wireFs: SyncFeedSourceDto) {
        assertEquals(true, wireFs.autoDownloadEpisodes)
        assertEquals(1.5f, wireFs.customPlaybackSpeed)
        assertEquals(30, wireFs.skipIntroSecs)
        assertEquals(20, wireFs.skipEndingSecs)
        assertEquals(false, wireFs.skipSilence)
        assertEquals("queue_top", wireFs.newEpisodesAction)
        assertEquals("systems", wireFs.includeFilter)
        assertEquals("promo", wireFs.excludeFilter)
        assertEquals(180, wireFs.minDurationSecs)
    }

    private fun assertStoredPodcastSettings(synced: FeedSourceEntity) {
        assertTrue(synced.autoDownloadEpisodes)
        assertEquals(1.5f, synced.customPlaybackSpeed)
        assertEquals(30, synced.skipIntroSecs)
        assertEquals(20, synced.skipEndingSecs)
        assertEquals(false, synced.skipSilence)
        assertEquals("queue_top", synced.newEpisodesAction)
        assertEquals("systems", synced.includeFilter)
        assertEquals("promo", synced.excludeFilter)
        assertEquals(180, synced.minDurationSecs)
    }

    private fun buildStalePodcastSyncResponse(hlcStale: String): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "srv",
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = "pod-1",
                        kind = "podcast",
                        title = "Deep Tech",
                        hlc = hlcStale,
                        feedSource =
                            SyncFeedSourceDto(
                                feedUrl = "https://pod.example.com/rss.xml",
                                sourceType = "podcast",
                                skipIntroSecs = 5,
                                skipSilence = false,
                                hlc = hlcStale,
                            ),
                    )
                ),
        )

    private suspend fun seedDirtyVideoPodcastEpisode(managed: ManagedTestDatabase) {
        val dao = managed.database.dao()
        val hlc = "001796000000000-0001-srv"
        dao.upsertEntry(
            EntryEntity(
                id = "vid-ep-1",
                kind = "podcast_episode",
                title = "Video Ep 1",
                url = "https://pod.example.com/ep1",
                createdAt = "2026-07-01T00:00:00Z",
                updatedAt = "2026-07-01T00:00:00Z",
                hlc = hlc,
                isLocalDirty = true,
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = "vid-ep-1",
                contentType = "video",
                videoUrl = "https://cdn.example.com/ep1.mp4",
                duration = "42m",
            )
        )
        dao.upsertEntryState(
            EntryStateEntity(
                entryId = "vid-ep-1",
                inboxState = "unread",
                updatedAt = "2026-07-01T00:00:00Z",
                hlc = hlc,
                isLocalDirty = true,
            )
        )
    }

    private fun buildIncomingVideoEpisodesResponse(hlc: String): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "srv",
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = "vid-ep-2",
                        kind = "podcast_episode",
                        title = "Private Video Ep",
                        url = "https://pod.example.com/ep2",
                        hlc = hlc,
                        content =
                            SyncEntryContentDto(
                                contentType = "video",
                                videoUrl = "http://192.168.1.50/private.mp4",
                                duration = 1200L,
                            ),
                    ),
                    SyncEntryRecordDto(
                        id = "vid-ep-3",
                        kind = "podcast_episode",
                        title = "Public Video Ep",
                        url = "https://pod.example.com/ep3",
                        hlc = hlc,
                        content =
                            SyncEntryContentDto(
                                contentType = "video",
                                videoUrl = "https://cdn.example.com/ep3.mp4",
                                duration = 1800L,
                            ),
                    ),
                ),
        )
}
