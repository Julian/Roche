package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.coreJson
import com.grayvines.roche.core.deterministicFeedId
import com.grayvines.roche.data.feeds.commitAntennaPodBackupWithOutcome
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.MIGRATION_24_25
import com.grayvines.roche.data.local.MIGRATION_25_26
import com.grayvines.roche.data.local.MIGRATION_26_27
import com.grayvines.roche.data.local.MIGRATION_27_28
import com.grayvines.roche.data.local.MIGRATION_28_29
import com.grayvines.roche.data.local.MIGRATION_29_30
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.updateFeedPodcastSettingsGraph
import com.grayvines.roche.data.local.upsertFeed
import com.grayvines.roche.data.remote.PeerSyncResponseDto
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.data.remote.SyncFeedSourceDto
import com.grayvines.roche.data.remote.hasVolumeBoost
import com.grayvines.roche.data.sync.PeerSyncRequestConfig
import com.grayvines.roche.data.sync.buildTrackedPeerSyncRequest
import com.grayvines.roche.data.sync.reconcilePeerSyncResponse
import com.grayvines.roche.model.PodcastFeedSettings
import com.grayvines.roche.model.VolumeBoost
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class VolumeBoostSyncAndDbTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `MIGRATION_24_25 adds volumeBoost defaulting existing feeds to null and bumps feeds revision`() =
        runTest {
            val dbFile = File(tempDir, "migration_24_25.db")
            seedV24DatabaseOnDisk(dbFile)

            val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val db =
                Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                    .setDriver(ConfiguredBundledSQLiteDriver())
                    .setQueryCoroutineContext(roomScope.coroutineContext)
                    .addMigrations(
                        MIGRATION_24_25,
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
                val legacyFeed = dao.getFeedById("feed-v24")
                assertNotNull(legacyFeed)
                assertNull(legacyFeed!!.volumeBoost)
                assertNull(dao.getFeedSourceById("feed-v24")!!.volumeBoost)

                val stampBefore = dao.getRepositoryStamp().feedsStamp
                assertTrue(
                    dao.updateFeedPodcastSettingsGraph(
                        feedId = "feed-v24",
                        settings = PodcastFeedSettings(volumeBoost = VolumeBoost.LIGHT_BOOST),
                        markDirty = true,
                        nodeId = "test-peer",
                    )
                )
                assertEquals("light_boost", dao.getFeedById("feed-v24")!!.volumeBoost)
                assertEquals("light_boost", dao.getFeedSourceById("feed-v24")!!.volumeBoost)
                assertTrue(dao.getRepositoryStamp().feedsStamp > stampBefore)

                assertTrue(
                    dao.updateFeedPodcastSettingsGraph(
                        feedId = "feed-v24",
                        settings = PodcastFeedSettings(volumeBoost = null),
                        markDirty = true,
                        nodeId = "test-peer",
                    )
                )
                assertNull(dao.getFeedById("feed-v24")!!.volumeBoost)
            } finally {
                runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
                db.close()
            }
        }

    @Test
    fun `SettingsRepository defaults defaultVolumeBoost to HEAVY_BOOST and persists updates`() =
        runTest {
            val env = TestRocheEnv(tempDir, "volume_boost_settings.preferences_pb")
            try {
                assertEquals(
                    VolumeBoost.HEAVY_BOOST,
                    env.settings.settings.first().defaultVolumeBoost,
                )
                env.settings.update { it.copy(defaultVolumeBoost = VolumeBoost.LIGHT_BOOST) }
                assertEquals(
                    VolumeBoost.LIGHT_BOOST,
                    env.settings.settings.first().defaultVolumeBoost,
                )
                env.settings.update { it.copy(defaultVolumeBoost = VolumeBoost.OFF) }
                assertEquals(VolumeBoost.OFF, env.settings.settings.first().defaultVolumeBoost)
            } finally {
                env.close()
            }
        }

    @Test
    fun `peer sync preserves local volumeBoost from legacy peers, clears on default, and sanitizes unknown values`() =
        runTest {
            ManagedTestDatabase().use { peerA ->
                ManagedTestDatabase().use { peerB ->
                    val daoA = peerA.database.dao()
                    val daoB = peerB.database.dao()
                    val feedUrl = "https://sync-boost.example.com/rss.xml"
                    val feedId = deterministicFeedId(feedUrl)
                    val hlc1 = HlcTimestamp.create(1_800_000_000_000L, 1, "peerA").encode()
                    val hlcLegacyNewer =
                        HlcTimestamp.create(2_200_000_000_000L, 1, "legacyPeer").encode()
                    val hlcReset = HlcTimestamp.create(2_500_000_000_000L, 1, "peerA").encode()
                    val hlcUnknown = HlcTimestamp.create(2_700_000_000_000L, 1, "future").encode()

                    // 1. Outbound emits explicit preset string and syncs to peerB.
                    daoA.upsertFeed(
                        FeedRow(
                            id = feedId,
                            title = "Boost Pod",
                            url = feedUrl,
                            feedType = "podcast",
                            volumeBoost = VolumeBoost.MEDIUM_BOOST.wireValue,
                        ),
                        markDirty = true,
                        hlcOverride = hlc1,
                    )
                    val outgoing =
                        buildTrackedPeerSyncRequest(
                            dao = daoA,
                            config = PeerSyncRequestConfig(peerId = "peerA", deviceName = "Pixel"),
                        )
                    val outDto = outgoing.request.entries.single { it.id == feedId }.feedSource!!
                    assertEquals("medium_boost", outDto.volumeBoost)

                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response =
                            PeerSyncResponseDto(
                                serverPeerId = "srv",
                                entries = outgoing.request.entries,
                            ),
                    )
                    assertEquals("medium_boost", daoB.getFeedSourceById(feedId)!!.volumeBoost)

                    // 2. Legacy/pre-volume_boost peer omitting volume_boost (even with newer HLC
                    // and other podcast settings) preserves local medium_boost.
                    val legacyJson =
                        """{"feed_url":"$feedUrl","source_type":"podcast",""" +
                            """"feed_title":"Boost Pod","skip_silence":true,""" +
                            """"hlc":"$hlcLegacyNewer"}"""
                    val legacyDto =
                        coreJson.decodeFromString(SyncFeedSourceDto.serializer(), legacyJson)
                    assertFalse(legacyDto.hasVolumeBoost())
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response = buildFeedResponse(feedId, hlcLegacyNewer, legacyDto),
                    )
                    val afterLegacy = daoB.getFeedSourceById(feedId)!!
                    assertEquals(true, afterLegacy.skipSilence)
                    assertEquals("medium_boost", afterLegacy.volumeBoost)

                    // 3. Modern peer sending volume_boost = "default" clears local value to null.
                    val resetDto =
                        SyncFeedSourceDto(
                            feedUrl = feedUrl,
                            sourceType = "podcast",
                            feedTitle = "Boost Pod",
                            hlc = hlcReset,
                            skipSilence = true,
                            volumeBoost = VolumeBoost.WIRE_DEFAULT,
                        )
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response = buildFeedResponse(feedId, hlcReset, resetDto),
                    )
                    assertNull(daoB.getFeedSourceById(feedId)!!.volumeBoost)

                    // Outbound sync for DB null emits explicit "default" (never omitted).
                    val outgoingDefault =
                        buildTrackedPeerSyncRequest(
                            dao = daoB,
                            config = PeerSyncRequestConfig(peerId = "peerB", deviceName = "Pixel"),
                        )
                    assertEquals(
                        VolumeBoost.WIRE_DEFAULT,
                        outgoingDefault.request.entries
                            .single { it.id == feedId }
                            .feedSource!!
                            .volumeBoost,
                    )

                    // 4. Unknown preset string safely normalizes to null.
                    val unknownDto =
                        SyncFeedSourceDto(
                            feedUrl = feedUrl,
                            sourceType = "podcast",
                            feedTitle = "Boost Pod",
                            hlc = hlcUnknown,
                            volumeBoost = "future_turbo_boost",
                        )
                    reconcilePeerSyncResponse(
                        dao = daoB,
                        writeLock = peerB.database.writeLock,
                        response = buildFeedResponse(feedId, hlcUnknown, unknownDto),
                    )
                    assertNull(daoB.getFeedSourceById(feedId)!!.volumeBoost)
                }
            }
        }

    @Test
    fun `AntennaPod backup import maps feed_volume_adaption and preserves existing user overrides`() =
        runTest {
            ManagedTestDatabase().use { managed ->
                val dao = managed.database.dao()
                val backupFile = File(tempDir, "antennapod_volume_boost.db")
                buildAntennaPodVolumeAdaptionBackup(backupFile)

                val existingUrl = "https://ap-existing.example.com/feed.xml"
                val existingId = deterministicFeedId(existingUrl)
                dao.upsertFeed(
                    FeedRow(
                        id = existingId,
                        title = "Existing Custom",
                        url = existingUrl,
                        feedType = "podcast",
                        volumeBoost = VolumeBoost.OFF.wireValue,
                    ),
                    markDirty = false,
                )

                val report = commitAntennaPodBackupWithOutcome(managed.database, backupFile).report
                assertEquals(5, report.feedsCreated)
                assertEquals(1, report.feedsMatched)

                assertNull(
                    dao.getFeedSourceById(
                            deterministicFeedId("https://ap-default.example.com/feed.xml")
                        )!!
                        .volumeBoost
                )
                assertEquals(
                    "light_reduction",
                    dao.getFeedSourceById(
                            deterministicFeedId("https://ap-light-red.example.com/feed.xml")
                        )!!
                        .volumeBoost,
                )
                assertEquals(
                    "heavy_reduction",
                    dao.getFeedSourceById(
                            deterministicFeedId("https://ap-heavy-red.example.com/feed.xml")
                        )!!
                        .volumeBoost,
                )
                assertEquals(
                    "light_boost",
                    dao.getFeedSourceById(
                            deterministicFeedId("https://ap-light-boost.example.com/feed.xml")
                        )!!
                        .volumeBoost,
                )
                assertEquals(
                    "heavy_boost",
                    dao.getFeedSourceById(
                            deterministicFeedId("https://ap-heavy-boost.example.com/feed.xml")
                        )!!
                        .volumeBoost,
                )
                // Existing user override (OFF) is NOT clobbered by incoming MEDIUM_BOOST (4).
                assertEquals("off", dao.getFeedSourceById(existingId)!!.volumeBoost)
            }
        }

    private fun buildFeedResponse(
        feedId: String,
        hlc: String,
        feedSource: SyncFeedSourceDto,
    ): PeerSyncResponseDto =
        PeerSyncResponseDto(
            serverPeerId = "srv",
            entries =
                listOf(
                    SyncEntryRecordDto(
                        id = feedId,
                        kind = "podcast",
                        title = "Boost Pod",
                        hlc = hlc,
                        feedSource = feedSource,
                    )
                ),
        )

    private fun buildAntennaPodVolumeAdaptionBackup(file: File) {
        BundledSQLiteDriver().open(file.absolutePath).use { conn ->
            conn.execSQL(
                "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, " +
                    "state INTEGER, feed_volume_adaption INTEGER)"
            )
            conn.execSQL(
                "CREATE TABLE FeedItems (" +
                    "id INTEGER PRIMARY KEY, feed INTEGER, title TEXT, read INTEGER)"
            )
            val rows =
                listOf(
                    "1, 'Default', 'https://ap-default.example.com/feed.xml', 0, 0",
                    "2, 'Light Red', 'https://ap-light-red.example.com/feed.xml', 0, 1",
                    "3, 'Heavy Red', 'https://ap-heavy-red.example.com/feed.xml', 0, 2",
                    "4, 'Light Boost', 'https://ap-light-boost.example.com/feed.xml', 0, 3",
                    "5, 'Existing', 'https://ap-existing.example.com/feed.xml', 0, 4",
                    "6, 'Heavy Boost', 'https://ap-heavy-boost.example.com/feed.xml', 0, 5",
                )
            for (row in rows) {
                conn.execSQL("INSERT INTO Feeds VALUES ($row)")
            }
        }
    }

    private fun seedV24DatabaseOnDisk(dbFile: File) {
        val schemaFile = resolveSchemaV24File()
        val root = coreJson.parseToJsonElement(schemaFile.readText()).jsonObject
        val database = root["database"]!!.jsonObject
        val entities = database["entities"]!!.jsonArray
        val setupQueries = database["setupQueries"]!!.jsonArray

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
            conn.execSQL("PRAGMA user_version = 24")
            conn.execSQL(
                "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, " +
                    "`createdAt`, `updatedAt`, `hlc`, `isLocalDirty`, " +
                    "`hasDiscussions`, `metadataJson`) VALUES ('feed-v24', 'podcast', " +
                    "'Legacy V24 Pod', '[]', 'https://v24.example.com/', " +
                    "'2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z', '001-0-n', 0, 0, '{}')"
            )
            conn.execSQL(
                "INSERT INTO `collection_specs` (`collectionId`, `role`) " +
                    "VALUES ('feed-v24', 'feed')"
            )
            conn.execSQL(
                "INSERT INTO `feed_sources` (`collectionId`, `feedUrl`, `sourceType`, " +
                    "`feedTitle`, `pollInterval`, `isActive`, `consecutiveFailures`, " +
                    "`autoDownloadEpisodes`, `skipIntroSecs`, `skipEndingSecs`, " +
                    "`newEpisodesAction`, `includeFilter`, `excludeFilter`, `hlc`, " +
                    "`isLocalDirty`, `includeShorts`, `fetchFullContent`, `showInInbox`) " +
                    "VALUES ('feed-v24', 'https://v24.example.com/feed.xml', 'podcast', " +
                    "'Legacy V24 Pod', 30, 1, 0, 0, 0, 0, 'inbox', '', '', '001-0-n', " +
                    "0, 0, 0, 1)"
            )
        }
    }

    private fun resolveSchemaV24File(): File {
        val candidates =
            listOf(
                File("schemas/com.grayvines.roche.data.local.RocheDatabase/24.json"),
                File("app/schemas/com.grayvines.roche.data.local.RocheDatabase/24.json"),
                File("android/app/schemas/com.grayvines.roche.data.local.RocheDatabase/24.json"),
            )
        return candidates.firstOrNull(File::isFile)
            ?: error("Could not locate 24.json schema from ${File("").absolutePath}")
    }
}
