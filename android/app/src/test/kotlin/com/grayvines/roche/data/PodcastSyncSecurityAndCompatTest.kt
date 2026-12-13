@file:Suppress("StringLiteralDuplication", "MagicNumber")

package com.grayvines.roche.data

import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.feedGuidIdentifierValue
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.data.feeds.migrateLegacyPodcastPrefsInTx
import com.grayvines.roche.data.local.EntryContentEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.InboxItemRow
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.local.upsertItem
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.playback.PODCAST_META_KEY_CHAPTER_URL
import com.grayvines.roche.playback.PODCAST_META_KEY_ENCLOSURE_FILE_SIZE
import com.grayvines.roche.playback.PODCAST_META_KEY_ENCLOSURE_MIME_TYPE
import com.grayvines.roche.playback.PODCAST_META_KEY_TRANSCRIPT_TYPE
import com.grayvines.roche.playback.PODCAST_META_KEY_TRANSCRIPT_URL
import com.grayvines.roche.playback.PODCAST_META_KEY_VIDEO_URL
import com.grayvines.roche.playback.parseMetadataJsonChapters
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PodcastSyncSecurityAndCompatTest {
    @Test
    fun `PeerSyncIn strips private and unsafe URLs from synced podcast metadata`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = managed.database.writeLock,
                response = buildUntrustedMetadataResponse(),
            )
            val stored = checkNotNull(dao.getEntryById("ep-ssrf"))
            val obj = coreJson.parseToJsonElement(stored.metadataJson) as JsonObject
            assertTrue("discussions" in obj)
            assertFalse(PODCAST_META_KEY_VIDEO_URL in obj)
            assertFalse(PODCAST_META_KEY_CHAPTER_URL in obj)
            assertFalse(PODCAST_META_KEY_TRANSCRIPT_URL in obj)
            assertFalse(PODCAST_META_KEY_TRANSCRIPT_TYPE in obj)
            assertFalse(PODCAST_META_KEY_ENCLOSURE_MIME_TYPE in obj)
            assertFalse(PODCAST_META_KEY_ENCLOSURE_FILE_SIZE in obj)
            val chapters = parseMetadataJsonChapters(stored.metadataJson)
            assertEquals(1, chapters.size)
            assertNull(chapters[0].link)
            assertEquals("https://cdn.example.com/ok.jpg", chapters[0].imageUrl)
        }
    }

    @Test
    fun `PeerSyncIn preserves local podcast settings and videoUrl against legacy pre-M1 peers`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                seedLocalPodcastFeedAndVideoEpisode(managed)
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response = buildLegacyPreM1PeerResponse(),
                )
                val fs = checkNotNull(dao.getFeedSourceById("pod-legacy"))
                assertEquals("Renamed By Legacy Peer", fs.feedTitle)
                assertTrue(fs.autoDownloadEpisodes)
                assertEquals(1.5f, fs.customPlaybackSpeed)
                assertEquals(45, fs.skipIntroSecs)
                assertEquals(60, fs.skipEndingSecs)
                assertEquals(true, fs.skipSilence)
                assertEquals("queue_top", fs.newEpisodesAction)
                assertEquals("tech", fs.includeFilter)
                assertEquals("trailer", fs.excludeFilter)
                assertEquals(300, fs.minDurationSecs)
                assertEquals(
                    "https://cdn.example.com/vid.mp4",
                    dao.getEntryContentById("vid-legacy")?.videoUrl,
                )
            }
        }

    @Test
    fun `migrateLegacyPodcastPrefsInTx bumps HLC and marks dirty only for public modified feeds`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val baseHlc = "001790000000000-0001-old"
                seedLegacyUpgradeFeeds(managed, baseHlc)
                migrateLegacyPodcastPrefsInTx(dao, "peer-android")

                val mod = checkNotNull(dao.getFeedSourceById("feed-modified"))
                assertTrue(mod.isLocalDirty)
                assertTrue(mod.hlc > baseHlc)
                val def = checkNotNull(dao.getFeedSourceById("feed-default"))
                assertFalse(def.isLocalDirty)
                assertEquals(baseHlc, def.hlc)
                val priv = checkNotNull(dao.getFeedSourceById("feed-private"))
                assertFalse(priv.isLocalDirty)
                assertEquals(baseHlc, priv.hlc)
            }
        }

    @Test
    fun `tombstoned podcast episode with podcast metadataJson is still suppressed`() = runTest {
        ManagedTestDatabase().use { managed ->
            val dao = managed.database.dao()
            val feedUrl = "https://pod.example.com/feed.xml"
            val epUrl = "https://pod.example.com/ep-tomb"
            dao.upsertTombstone(
                TombstoneEntity(
                    entityType = "item",
                    naturalKey = itemNaturalKey(feedUrl, epUrl),
                    deletedAt = "2026-08-02T00:00:00Z",
                    hlc = "001798000000000-0001-local",
                    isLocalDirty = true,
                )
            )
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = managed.database.writeLock,
                response = buildTombstonedPodcastEpisodeResponse(feedUrl, epUrl),
            )
            assertNull(dao.getEntryById("ep-tomb"))
        }
    }

    @Test
    fun `PeerSyncIn remaps feed_guid prefix through remapped feed ID for lookup and persistence`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val feedUrl = "https://pod.example.com/remap.xml"
                seedLocalFeedAndGuidEpisode(managed, feedUrl)
                reconcilePeerSyncResponse(
                    dao = dao,
                    writeLock = managed.database.writeLock,
                    response = buildRemappedFeedGuidResponse(feedUrl),
                )
                assertNull(dao.getEntryById("remote-ep-1"))
                assertNotNull(dao.getEntryById("local-ep-1"))
                assertEquals(
                    "remote-ep-2",
                    dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, "local-feed-1:ep-guid-2"),
                )
                assertNull(dao.getEntryIdByIdentifier(SCHEME_FEED_GUID, "remote-feed-9:ep-guid-2"))
            }
        }

    internal fun buildUntrustedMetadataResponse(): PeerSyncResponseDto {
        val maliciousMeta =
            coreJson.parseToJsonElement(
                listOf(
                        """{"discussions":[{"url":"https://news.ycombinator.com/item?id=99"}],""",
                        """"video_url":"http://127.0.0.1/internal.mp4",""",
                        """"podcastindex_chapter_url":"http://192.168.1.5/ch.json",""",
                        """"podcastindex_transcript_url":"javascript:alert(1)",""",
                        """"podcastindex_transcript_type":"text/vtt",""",
                        """"enclosure_mime_type":"audio/mpeg\r\nBad",""",
                        """"enclosure_file_size":-10,""",
                        """"chapters":[{"title":"Intro","start_ms":0,"link":"javascript:evil()","image_url":"https://cdn.example.com/ok.jpg"}]}""",
                    )
                    .joinToString("")
            )
        return PeerSyncResponseDto(
            serverPeerId = "srv",
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = "ep-ssrf",
                        kind = "podcast_episode",
                        title = "Untrusted Peer Episode",
                        url = "https://pod.example.com/ep-ssrf",
                        metadata = maliciousMeta,
                        hlc = "001797000000000-0001-srv",
                    )
                ),
        )
    }

    internal fun buildLegacyPreM1PeerResponse(): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "srv",
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = "pod-legacy",
                        kind = "podcast",
                        title = "Renamed By Legacy Peer",
                        hlc = "001798000000000-0001-old",
                        feedSource =
                            SyncFeedSourceDto(
                                feedUrl = "https://pod.example.com/legacy.xml",
                                sourceType = "podcast",
                                feedTitle = "Renamed By Legacy Peer",
                                hlc = "001798000000000-0001-old",
                            ),
                    ),
                    SyncEntryRecordDto(
                        id = "vid-legacy",
                        kind = "podcast_episode",
                        title = "Video Ep",
                        url = "https://pod.example.com/vid",
                        hlc = "001798000000000-0001-old",
                        content =
                            SyncEntryContentDto(
                                contentType = "video",
                                videoUrl = null,
                                duration = 1_200L,
                            ),
                    ),
                ),
        )

    internal fun buildTombstonedPodcastEpisodeResponse(
        feedUrl: String,
        epUrl: String,
    ): PeerSyncResponseDto {
        val podcastMeta =
            coreJson.parseToJsonElement(
                """{"chapters":[{"title":"Intro","start_ms":0}],"enclosure_mime_type":"audio/mpeg","video_url":"https://cdn.example.com/v.mp4"}"""
            )
        return PeerSyncResponseDto(
            serverPeerId = "srv",
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = "pod-feed-tomb",
                        kind = "podcast",
                        title = "Tomb Show",
                        hlc = "001797000000000-0001-srv",
                        feedSource =
                            SyncFeedSourceDto(
                                feedUrl = feedUrl,
                                sourceType = "podcast",
                                hlc = "001797000000000-0001-srv",
                            ),
                    ),
                    SyncEntryRecordDto(
                        id = "ep-tomb",
                        kind = "podcast_episode",
                        title = "Deleted Episode",
                        url = epUrl,
                        metadata = podcastMeta,
                        identifiers =
                            listOf(EntryIdentifierDto(SCHEME_FEED_GUID, "pod-feed-tomb:guid-tomb")),
                        hlc = "001797000000000-0001-srv",
                        state =
                            SyncEntryStateDto(
                                inboxState = "unread",
                                hlc = "001797000000000-0001-srv",
                            ),
                    ),
                ),
            collectionEntries =
                listOf(
                    SyncCollectionEntryDto(
                        collectionId = "pod-feed-tomb",
                        entryId = "ep-tomb",
                        addedAt = "2026-08-01T00:00:00Z",
                        hlc = "001797000000000-0001-srv",
                    )
                ),
        )
    }

    internal fun buildRemappedFeedGuidResponse(feedUrl: String): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "srv",
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = "remote-feed-9",
                        kind = "podcast",
                        title = "Local Pod",
                        hlc = "001798000000000-0001-srv",
                        feedSource =
                            SyncFeedSourceDto(
                                feedUrl = feedUrl,
                                sourceType = "podcast",
                                hlc = "001798000000000-0001-srv",
                            ),
                    ),
                    SyncEntryRecordDto(
                        id = "remote-ep-1",
                        kind = "podcast_episode",
                        title = "Episode One",
                        url = "https://cdn-b.example.com/ep1.mp3",
                        identifiers =
                            listOf(EntryIdentifierDto(SCHEME_FEED_GUID, "remote-feed-9:ep-guid-1")),
                        hlc = "001798000000000-0001-srv",
                    ),
                    SyncEntryRecordDto(
                        id = "remote-ep-2",
                        kind = "podcast_episode",
                        title = "Episode Two",
                        url = "https://cdn-b.example.com/ep2.mp3",
                        identifiers =
                            listOf(EntryIdentifierDto(SCHEME_FEED_GUID, "remote-feed-9:ep-guid-2")),
                        hlc = "001798000000000-0001-srv",
                    ),
                ),
        )

    internal suspend fun seedLegacyUpgradeFeeds(managed: ManagedTestDatabase, baseHlc: String) {
        val dao = managed.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = "feed-modified",
                title = "Mod Pod",
                url = "https://pod.example.com/a.xml",
                feedType = "podcast",
                autoDownloadEpisodes = true,
                customPlaybackSpeed = 1.25f,
            ),
            markDirty = false,
            hlcOverride = baseHlc,
        )
        dao.upsertFeed(
            FeedRow(
                id = "feed-default",
                title = "Default Pod",
                url = "https://pod.example.com/b.xml",
                feedType = "podcast",
                autoDownloadEpisodes = false,
                customPlaybackSpeed = null,
            ),
            markDirty = false,
            hlcOverride = baseHlc,
        )
        dao.upsertFeed(
            FeedRow(
                id = "feed-private",
                title = "Private Pod",
                url = "http://192.168.1.10/c.xml",
                feedType = "podcast",
                autoDownloadEpisodes = true,
            ),
            markDirty = false,
            hlcOverride = baseHlc,
        )
    }

    internal suspend fun seedLocalFeedAndGuidEpisode(
        managed: ManagedTestDatabase,
        feedUrl: String,
    ) {
        val dao = managed.database.dao()
        dao.upsertFeed(
            FeedRow(id = "local-feed-1", title = "Local Pod", url = feedUrl, feedType = "podcast"),
            markDirty = false,
        )
        dao.upsertItem(
            InboxItemRow(
                id = "local-ep-1",
                feedId = "local-feed-1",
                feedUrl = feedUrl,
                feedTitle = "Local Pod",
                title = "Episode One",
                url = "https://cdn-a.example.com/ep1.mp3",
                author = null,
                summary = null,
                contentText = null,
                contentHtml = null,
                contentType = "audio",
                status = "unread",
                isFavorite = false,
                isCachedOffline = false,
                publishedAt = null,
                createdAt = "2026-08-01T00:00:00Z",
                readProgress = 0.0,
                thumbnailMediaId = null,
                duration = "10:00",
                audioUrl = "https://cdn-a.example.com/ep1.mp3",
            ),
            markDirty = false,
        )
        val localGuid = checkNotNull(feedGuidIdentifierValue("local-feed-1", "ep-guid-1"))
        dao.insertEntryIdentifierIgnore(
            EntryIdentifierEntity(SCHEME_FEED_GUID, localGuid, "local-ep-1")
        )
    }

    internal suspend fun seedLocalPodcastFeedAndVideoEpisode(managed: ManagedTestDatabase) {
        val dao = managed.database.dao()
        dao.upsertFeed(
            FeedRow(
                id = "pod-legacy",
                title = "Local Show",
                url = "https://pod.example.com/legacy.xml",
                feedType = "podcast",
                autoDownloadEpisodes = true,
                customPlaybackSpeed = 1.5f,
                skipIntroSecs = 45,
                skipEndingSecs = 60,
                skipSilence = true,
                newEpisodesAction = "queue_top",
                includeFilter = "tech",
                excludeFilter = "trailer",
                minDurationSecs = 300,
            ),
            markDirty = false,
            hlcOverride = "001796000000000-0001-local",
        )
        dao.upsertEntry(
            EntryEntity(
                id = "vid-legacy",
                kind = "podcast_episode",
                title = "Video Ep",
                url = "https://pod.example.com/vid",
                createdAt = "2026-08-01T00:00:00Z",
                updatedAt = "2026-08-01T00:00:00Z",
                hlc = "001796000000000-0001-local",
                isLocalDirty = false,
            )
        )
        dao.upsertEntryContent(
            EntryContentEntity(
                entryId = "vid-legacy",
                contentType = "video",
                videoUrl = "https://cdn.example.com/vid.mp4",
                duration = "20:00",
            )
        )
    }
}
