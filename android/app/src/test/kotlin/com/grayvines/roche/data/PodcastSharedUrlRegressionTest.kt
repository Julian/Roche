package com.grayvines.roche.data

import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ITEM
import com.grayvines.roche.core.deterministicFeedGuidItemId
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.core.feedGuidIdentifierValue
import com.grayvines.roche.core.itemNaturalKey
import com.grayvines.roche.data.catalog.UpdateCatalogEntryInput
import com.grayvines.roche.data.catalog.updateEntryInDao
import com.grayvines.roche.data.feeds.ParsedFeedCandidateItem
import com.grayvines.roche.data.feeds.upsertPolledFeedBatch
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.FeedSourceEntity
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncCollectionEntryDto
import com.grayvines.roche.data.remote.SyncEntryContentDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncEntryStateDto
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.EntryIdentifierDto
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PodcastSharedUrlRegressionTest {
    @TempDir lateinit var tempDir: File

    private lateinit var env: TestRocheEnv

    @BeforeEach
    fun setUp() {
        env = TestRocheEnv(tempDir, "podcast_shared_url_regression.preferences_pb")
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    private suspend fun insertPodcastFeed(feedUrl: String, showHome: String): FeedRow {
        val dao = env.database.dao()
        val feedId = deterministicFeedId(feedUrl)
        val nowIso = "2026-12-20T12:00:00Z"
        dao.upsertEntry(
            EntryEntity(
                id = feedId,
                kind = "podcast",
                title = "Example Show",
                createdAt = nowIso,
                updatedAt = nowIso,
            )
        )
        dao.upsertCollectionSpec(CollectionSpecEntity(collectionId = feedId, role = "feed"))
        dao.upsertFeedSource(
            FeedSourceEntity(
                collectionId = feedId,
                feedUrl = feedUrl,
                siteUrl = showHome,
                sourceType = "podcast",
                feedTitle = "Example Show",
            )
        )
        return FeedRow(
            id = feedId,
            url = feedUrl,
            siteUrl = showHome,
            title = "Example Show",
            feedType = "podcast",
            isActive = true,
        )
    }

    @Test
    fun `polling shared-link podcast episodes avoids url identifiers and DAI url bloat`() =
        runTest {
            val dao = env.database.dao()
            val feedUrl = "https://feeds.example.org/show.xml"
            val showHome = "https://show.example.org/"
            val nowIso = "2026-12-20T12:00:00Z"
            val feed = insertPodcastFeed(feedUrl, showHome)

            val candidates =
                listOf(
                    ParsedFeedCandidateItem(
                        title = "Ep 1",
                        url = showHome,
                        author = null,
                        publishedAt = nowIso,
                        summary = "First",
                        contentHtml = null,
                        thumbnailUrl = null,
                        contentType = "audio",
                        audioUrl = "https://cdn.example.org/ep1.mp3?tok=1",
                        guid = "guid-1",
                        hasSharedUrl = true,
                    ),
                    ParsedFeedCandidateItem(
                        title = "Ep 2",
                        url = showHome,
                        author = null,
                        publishedAt = nowIso,
                        summary = "Second",
                        contentHtml = null,
                        thumbnailUrl = null,
                        contentType = "audio",
                        audioUrl = "https://cdn.example.org/ep2.mp3?tok=1",
                        guid = "guid-2",
                        hasSharedUrl = true,
                    ),
                )

            val firstResult =
                upsertPolledFeedBatch(
                    dao = dao,
                    feed = feed,
                    candidates = candidates,
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = "android-test",
                    isFirstPoll = true,
                )
            assertEquals(2, firstResult.newCount)

            // Re-poll with rotated DAI enclosure URLs — must not weld `.mp3` `url` identifiers.
            val rotatedCandidates = candidates.mapIndexed { idx, cand ->
                cand.copy(
                    url = "https://cdn.example.org/ep${idx + 1}.mp3?tok=2",
                    audioUrl = "https://cdn.example.org/ep${idx + 1}.mp3?tok=2",
                    hasSharedUrl = false,
                )
            }
            upsertPolledFeedBatch(
                dao = dao,
                feed = feed,
                candidates = rotatedCandidates,
                nowIso = "2026-12-20T13:00:00Z",
                markDirty = true,
                nodeId = "android-test",
                isFirstPoll = false,
            )

            val ep1Id = deterministicFeedGuidItemId(feedUrl, "guid-1")
            val ep2Id = deterministicFeedGuidItemId(feedUrl, "guid-2")
            assertNull(dao.getEntryById(ep1Id)?.urlMatchKey)
            assertNull(dao.getEntryById(ep2Id)?.urlMatchKey)
            assertTrue(
                dao.getIdentifiersForEntry(ep1Id).none { it.scheme == "url" },
                "shared-URL podcast episode must not accumulate scheme='url' identifiers",
            )
            assertTrue(
                dao.getIdentifiersForEntry(ep2Id).none { it.scheme == "url" },
                "shared-URL podcast episode must not accumulate scheme='url' identifiers",
            )
        }

    @Test
    fun `polling DAI enclosure URL rotation replaces stale url identifier and guidless shared poll is idempotent`() =
        runTest {
            val dao = env.database.dao()
            val feedUrl = "https://feeds.example.org/dai-show.xml"
            val showHome = "https://dai-show.example.org/"
            val nowIso = "2026-12-20T12:00:00Z"
            val feed = insertPodcastFeed(feedUrl, showHome)

            // 1. Enclosure-URL episode rotating `?tok=1` -> `?tok=2` must delete stale `?tok=1`.
            val daiEpV1 =
                ParsedFeedCandidateItem(
                    title = "DAI Ep",
                    url = "https://cdn.example.org/dai.mp3?tok=1",
                    author = null,
                    publishedAt = nowIso,
                    summary = "DAI",
                    contentHtml = null,
                    thumbnailUrl = null,
                    contentType = "audio",
                    audioUrl = "https://cdn.example.org/dai.mp3?tok=1",
                    guid = "dai-guid-1",
                    hasSharedUrl = false,
                )
            val r1 =
                upsertPolledFeedBatch(
                    dao = dao,
                    feed = feed,
                    candidates = listOf(daiEpV1),
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = "android-test",
                    isFirstPoll = true,
                )
            assertEquals(1, r1.newCount)
            val daiEpId = dao.getItemsForFeed(feed.id, feed.url).single().id

            val daiEpV2 =
                daiEpV1.copy(
                    url = "https://cdn.example.org/dai.mp3?tok=2",
                    audioUrl = "https://cdn.example.org/dai.mp3?tok=2",
                )
            upsertPolledFeedBatch(
                dao = dao,
                feed = feed,
                candidates = listOf(daiEpV2),
                nowIso = "2026-12-20T13:00:00Z",
                markDirty = true,
                nodeId = "android-test",
                isFirstPoll = false,
            )
            val daiUrlIdents =
                dao.getIdentifiersForEntry(daiEpId).filter { it.scheme == "url" }.map { it.value }
            assertEquals(listOf("https://cdn.example.org/dai.mp3?tok=2"), daiUrlIdents)

            // 2. GUID-less shared-URL episode re-polled repeatedly must NOT duplicate via random
            // UUIDs.
            val guidless =
                ParsedFeedCandidateItem(
                    title = "Guidless Shared Ep",
                    url = showHome,
                    author = null,
                    publishedAt = nowIso,
                    summary = "No guid",
                    contentHtml = null,
                    thumbnailUrl = null,
                    contentType = "audio",
                    audioUrl = "https://cdn.example.org/guidless.mp3",
                    guid = null,
                    hasSharedUrl = true,
                )
            val g1 =
                upsertPolledFeedBatch(
                    dao = dao,
                    feed = feed,
                    candidates = listOf(guidless),
                    nowIso = nowIso,
                    markDirty = true,
                    nodeId = "android-test",
                    isFirstPoll = false,
                )
            assertEquals(1, g1.newCount)
            val g2 =
                upsertPolledFeedBatch(
                    dao = dao,
                    feed = feed,
                    candidates = listOf(guidless),
                    nowIso = "2026-12-20T14:00:00Z",
                    markDirty = true,
                    nodeId = "android-test",
                    isFirstPoll = false,
                )
            assertEquals(0, g2.newCount)
            assertEquals(2, dao.getItemsForFeed(feed.id, feed.url).size)
        }

    @Test
    fun `peer sync preserves omitted url identity and propagates DAI rotation and repair pruning`() =
        runTest {
            val dao = env.database.dao()
            val feedUrl = "https://feeds.example.org/sync-show.xml"
            val feedId = deterministicFeedId(feedUrl)
            val epId = deterministicFeedGuidItemId(feedUrl, "sync-guid-1")
            val feedGuid = checkNotNull(feedGuidIdentifierValue(feedId, "sync-guid-1"))
            val trappedGuid = checkNotNull(feedGuidIdentifierValue(feedId, "sync-guid-trapped"))
            val hlc1 = "001795100000001-0000-server"
            val hlc2 = "001795100000002-0000-server"
            val hlc3 = "001795100000003-0000-server"
            val nowIso = "2026-12-20T12:00:00Z"

            val baseRecord =
                SyncEntryRecordDto(
                    id = epId,
                    kind = "podcast_episode",
                    title = "Synced Shared Link Episode",
                    url = "https://show.example.org/",
                    createdAt = nowIso,
                    updatedAt = nowIso,
                    hlc = hlc1,
                    identifiers = listOf(EntryIdentifierDto(SCHEME_FEED_GUID, feedGuid)),
                    content = SyncEntryContentDto(contentType = "audio"),
                    state =
                        SyncEntryStateDto(
                            inboxState = "unread",
                            interactionUpdatedAt = nowIso,
                            hlc = hlc1,
                        ),
                )

            // 1. Insert via sync -> NULL urlMatchKey & feed_guid only.
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 1,
                        serverHlc = hlc1,
                        syncTimestamp = nowIso,
                        hasMore = false,
                        entries = listOf(baseRecord),
                    ),
            )
            assertNull(dao.getEntryById(epId)?.urlMatchKey)
            assertEquals(
                listOf(SCHEME_FEED_GUID),
                dao.getIdentifiersForEntry(epId).map { it.scheme },
            )

            // 2. Subsequent sync update -> STILL NULL urlMatchKey & feed_guid only.
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 2,
                        serverHlc = hlc2,
                        syncTimestamp = nowIso,
                        hasMore = false,
                        entries =
                            listOf(
                                baseRecord.copy(
                                    title = "Synced Shared Link Episode Updated",
                                    hlc = hlc2,
                                )
                            ),
                    ),
            )
            assertNull(dao.getEntryById(epId)?.urlMatchKey)
            assertEquals(
                listOf(SCHEME_FEED_GUID),
                dao.getIdentifiersForEntry(epId).map { it.scheme },
            )

            // 3. Simulate polluted local identifiers, then receive higher-HLC repaired server
            // record.
            dao.insertEntryIdentifiersIgnore(
                listOf(
                    EntryIdentifierEntity("url", "https://show.example.org/", epId),
                    EntryIdentifierEntity(SCHEME_FEED_GUID, trappedGuid, epId),
                )
            )
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 3,
                        serverHlc = hlc3,
                        syncTimestamp = nowIso,
                        hasMore = false,
                        entries =
                            listOf(
                                baseRecord.copy(
                                    title = "Repaired Server Episode",
                                    hlc = hlc3,
                                )
                            ),
                    ),
            )
            assertNull(dao.getEntryById(epId)?.urlMatchKey)
            assertEquals(
                listOf(SCHEME_FEED_GUID to feedGuid),
                dao.getIdentifiersForEntry(epId).map { it.scheme to it.value },
            )

            // 4. DAI URL rotation via sync removes superseded `?tok=1` url identifier.
            val daiId = deterministicFeedGuidItemId(feedUrl, "sync-dai-1")
            val daiGuid = checkNotNull(feedGuidIdentifierValue(feedId, "sync-dai-1"))
            val daiV1 =
                baseRecord.copy(
                    id = daiId,
                    title = "Sync DAI Ep",
                    url = "https://cdn.example.org/sync-dai.mp3?tok=1",
                    hlc = hlc1,
                    identifiers =
                        listOf(
                            EntryIdentifierDto(SCHEME_FEED_GUID, daiGuid),
                            EntryIdentifierDto("url", "https://cdn.example.org/sync-dai.mp3?tok=1"),
                        ),
                )
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 4,
                        serverHlc = hlc1,
                        syncTimestamp = nowIso,
                        hasMore = false,
                        entries = listOf(daiV1),
                    ),
            )
            val daiV2 =
                daiV1.copy(
                    url = "https://cdn.example.org/sync-dai.mp3?tok=2",
                    hlc = hlc2,
                    identifiers =
                        listOf(
                            EntryIdentifierDto(SCHEME_FEED_GUID, daiGuid),
                            EntryIdentifierDto("url", "https://cdn.example.org/sync-dai.mp3?tok=2"),
                        ),
                )
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 5,
                        serverHlc = hlc2,
                        syncTimestamp = nowIso,
                        hasMore = false,
                        entries = listOf(daiV2),
                    ),
            )
            val daiUrlIdents =
                dao.getIdentifiersForEntry(daiId).filter { it.scheme == "url" }.map { it.value }
            assertEquals(listOf("https://cdn.example.org/sync-dai.mp3?tok=2"), daiUrlIdents)
        }

    @Test
    fun `shared-URL item tombstone does not suppress or evict synced episodes and title edit keeps null urlMatchKey`() =
        runTest {
            val dao = env.database.dao()
            val feedUrl = "https://feeds.example.org/tomb-shared.xml"
            val showHome = "https://tomb-shared.example.org/"
            val nowIso = "2026-12-20T12:00:00Z"
            val feed = insertPodcastFeed(feedUrl, showHome)

            // Seed a pre-fix shared-URL `item` tombstone with a higher HLC than the incoming
            // episode.
            dao.upsertTombstone(
                TombstoneEntity(
                    entityType = TOMBSTONE_ENTITY_ITEM,
                    naturalKey = itemNaturalKey(feedUrl, showHome),
                    deletedAt = nowIso,
                    hlc = "001795900000001-0000-legacy",
                    isLocalDirty = false,
                )
            )

            val epId = deterministicFeedGuidItemId(feedUrl, "survivor-guid-1")
            val feedGuid = checkNotNull(feedGuidIdentifierValue(feed.id, "survivor-guid-1"))
            val epHlc = "001795100000001-0000-server"
            reconcilePeerSyncResponse(
                dao = dao,
                writeLock = env.database.writeLock,
                catalogStore = env.repository.catalog,
                response =
                    PeerSyncResponseDto(
                        serverPeerId = "server",
                        syncSeq = 1,
                        serverHlc = epHlc,
                        syncTimestamp = nowIso,
                        hasMore = false,
                        entries =
                            listOf(
                                SyncEntryRecordDto(
                                    id = epId,
                                    kind = "podcast_episode",
                                    title = "Surviving Shared Ep",
                                    url = showHome,
                                    createdAt = nowIso,
                                    updatedAt = nowIso,
                                    hlc = epHlc,
                                    identifiers =
                                        listOf(EntryIdentifierDto(SCHEME_FEED_GUID, feedGuid)),
                                    content = SyncEntryContentDto(contentType = "audio"),
                                    state =
                                        SyncEntryStateDto(
                                            inboxState = "unread",
                                            interactionUpdatedAt = nowIso,
                                            hlc = epHlc,
                                        ),
                                )
                            ),
                        collectionEntries =
                            listOf(
                                SyncCollectionEntryDto(
                                    collectionId = feed.id,
                                    entryId = epId,
                                    addedAt = nowIso,
                                    hlc = epHlc,
                                )
                            ),
                    ),
            )

            val surviving = dao.getItemById(epId)
            assertNotNull(
                surviving,
                "shared-URL tombstone must not suppress or evict synced episode",
            )
            assertEquals("unread", surviving?.inboxState)
            assertNull(dao.getEntryById(epId)?.urlMatchKey)

            // Editing the episode title without changing URL must preserve `urlMatchKey == null`.
            updateEntryInDao(
                dao = dao,
                entryId = epId,
                input = UpdateCatalogEntryInput(title = "Edited Shared Title"),
                nowIso = "2026-12-20T13:00:00Z",
                nodeId = "android-test",
            )
            assertEquals("Edited Shared Title", dao.getEntryById(epId)?.title)
            assertNull(
                dao.getEntryById(epId)?.urlMatchKey,
                "editing title on shared-URL podcast episode must keep urlMatchKey null",
            )
        }
}
