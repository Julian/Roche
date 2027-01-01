package com.grayvines.roche.data

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.formatUtcMillisIso
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.catalog.inferAlbumConsumptionSummary
import com.grayvines.roche.data.catalog.loadFamiliaritySignalsForCollection
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.model.EntryKind
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val EDGE_HLC = "001796000000000-0000-edge"
private const val EDGE_MIN_MS = 60_000L
private const val EDGE_HOUR_MS = 3_600_000L
private const val EDGE_DAY_MS = 24L * EDGE_HOUR_MS

class FamiliarityEdgeCasesAndPlansTest {
    @TempDir lateinit var tempDir: File

    private var managedDbOrNull: ManagedTestDatabase? = null
    private val database: RocheDatabase
        get() = (managedDbOrNull ?: ManagedTestDatabase().also { managedDbOrNull = it }).database

    @AfterEach
    fun tearDown() {
        managedDbOrNull?.close()
        managedDbOrNull = null
    }

    @Test
    fun `large banded song list does not starve familiarity discovery past 256 compared songs`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            val targetIds = seedOver256ComparedSongs(catalog)

            val snap = catalog.loadRankCandidatePoolSnapshot(collectionIdOrSlug = "songs")
            assertNotNull(snap)
            targetIds.forEach { targetId ->
                assertTrue(
                    targetId in snap!!.memberIdSet,
                    "Expected uncompared high-play song $targetId to surface even with 300 compared songs",
                )
                assertEquals(18, snap.familiaritySignals[targetId]?.playCount)
            }
        }

    @Test
    fun `manual banded list fallback under busy writeLock never leaks foreign non-member entries`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            val (colId, foreignIds, memberFavs) = seedManualBookListWithForeignFavorites()

            // Hold `database.writeLock` from another coroutine to force the in-memory fallback
            // path.
            val lockAcquired = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val holder =
                launch(Dispatchers.IO) {
                    database.writeLock.withLock {
                        lockAcquired.complete(Unit)
                        releaseLock.await()
                    }
                }
            lockAcquired.await()
            try {
                val snap = catalog.loadRankCandidatePoolSnapshot(collectionIdOrSlug = colId)
                assertNotNull(snap)
                val memberIds = snap!!.memberIdSet
                foreignIds.forEach { fid ->
                    assertFalse(
                        fid in memberIds,
                        "Foreign non-member $fid must NEVER leak into manual list pool under lock contention",
                    )
                }
                memberFavs.forEach { fav ->
                    assertTrue(
                        fav in memberIds,
                        "Manual list familiar member $fav should still surface under fallback",
                    )
                    assertEquals(12, snap.familiaritySignals[fav]?.playCount)
                }
            } finally {
                releaseLock.complete(Unit)
                holder.join()
            }
        }

    @Test
    fun `abandoned album with child song plays does not leak into large banded albums pool`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            val dao = database.dao()
            val nowMs = System.currentTimeMillis()
            val oldMs = nowMs - 400 * EDGE_DAY_MS

            val entries = ArrayList<EntryEntity>(520)
            val logs = ArrayList<ConsumptionLogEntity>(530)
            val memberships = ArrayList<CollectionEntryEntity>(10)
            // Seed 515 normal albums so `"albums"` uses BandedRankingEngine.
            for (i in 0..<515) {
                val id = "alb-ok-%04d".format(i)
                entries.add(edgeEntry(id, EntryKind.ALBUM, "Album $i", oldMs))
                logs.add(edgeLog("la-$id", id, "consumed", oldMs))
            }
            // Seed one explicitly abandoned album with 4 child song plays (would otherwise be top).
            val abandonedId = "alb-abandoned"
            val meta =
                """{"tracks":[{"title":"T1"},{"title":"T2"},{"title":"T3"},{"title":"T4"}]}"""
            entries.add(edgeEntry(abandonedId, EntryKind.ALBUM, "Dropped LP", nowMs, meta))
            logs.add(edgeLog("la-drop", abandonedId, "abandoned", nowMs - EDGE_HOUR_MS))
            for (t in 0..<4) {
                val tid = "drop-track-$t"
                entries.add(edgeEntry(tid, EntryKind.SONG, "Drop Track $t", nowMs))
                memberships.add(edgeMembership(abandonedId, tid, nowMs))
                for (p in 0..<8) {
                    logs.add(
                        edgeLog(
                            "lt-$t-$p",
                            tid,
                            "consumed",
                            nowMs - (p + 1) * EDGE_HOUR_MS + t * EDGE_MIN_MS,
                        )
                    )
                }
            }
            dao.upsertEntries(entries)
            dao.upsertCollectionEntries(memberships)
            dao.upsertConsumptionLogs(logs)

            val snap = catalog.loadRankCandidatePoolSnapshot(collectionIdOrSlug = "albums")
            assertNotNull(snap)
            assertFalse(
                abandonedId in snap!!.memberIdSet,
                "Abandoned album must not leak into large banded albums ENGAGED pool",
            )
        }

    @Test
    fun `invalidation covers kind change, log update, merged albums, and skips want queue`() =
        runTest {
            val catalog = CatalogStore(database)
            catalog.ensureSystemSeeded()
            val dao = database.dao()
            val nowMs = System.currentTimeMillis()
            val meta = """{"tracks":[{"title":"A"},{"title":"B"},{"title":"C"},{"title":"D"}]}"""

            // Album with 3 played tracks -> 1 imputed completion.
            val albId = "alb-morph"
            dao.upsertEntry(edgeEntry(albId, EntryKind.ALBUM, "Morphing Entry", nowMs, meta))
            for (t in 0..<3) {
                val tid = "morph-t-$t"
                dao.upsertEntry(edgeEntry(tid, EntryKind.SONG, "Track $t", nowMs))
                dao.upsertCollectionEntry(edgeMembership(albId, tid, nowMs))
                dao.upsertConsumptionLog(
                    edgeLog("ml-$t", tid, "consumed", nowMs - (10 - t) * EDGE_MIN_MS)
                )
            }
            val warmAlb =
                loadFamiliaritySignalsForCollection(
                    dao = dao,
                    memberIds = listOf(albId),
                    knownKinds = listOf(EntryKind.ALBUM),
                    writeLock = database.writeLock,
                )
            assertEquals(1, warmAlb[albId]?.playCount)

            // Merged alias redirects cleanly in inferAlbumConsumptionSummary.
            val mergedAliasId = "alb-alias"
            dao.upsertEntry(
                edgeEntry(mergedAliasId, EntryKind.ALBUM, "Alias", nowMs).copy(mergedIntoId = albId)
            )
            val aliasSummary = inferAlbumConsumptionSummary(dao, mergedAliasId)
            assertEquals(albId, aliasSummary.albumId)
            assertEquals(1u, aliasSummary.completionCount)

            // Changing kind to BOOK must not leak stale album familiarity into book reads.
            dao.upsertEntry(edgeEntry(albId, EntryKind.BOOK, "Now A Book", nowMs))
            val asBook =
                loadFamiliaritySignalsForCollection(
                    dao = dao,
                    memberIds = listOf(albId),
                    knownKinds = listOf(EntryKind.BOOK),
                    writeLock = database.writeLock,
                )
            assertFalse(albId in asBook, "Kind change must not leak stale album familiarity")

            // Updating a song's consumption_log status invalidates direct:song cache.
            dao.upsertConsumptionLog(edgeLog("ml-0", "morph-t-0", "abandoned", nowMs))
            val songs =
                loadFamiliaritySignalsForCollection(
                    dao = dao,
                    memberIds = listOf("morph-t-0", "morph-t-1"),
                    knownKinds = listOf(EntryKind.SONG),
                    writeLock = database.writeLock,
                )
            assertFalse("morph-t-0" in songs)
            assertEquals(1, songs["morph-t-1"]?.playCount)

            // Priority queue (`want_to_read`) never loads familiarity signals.
            dao.upsertCollectionEntry(edgeMembership(WANT_TO_READ_COLLECTION_ID, albId, nowMs))
            val wantSnap =
                catalog.loadRankCandidatePoolSnapshot(
                    collectionIdOrSlug = WANT_TO_READ_COLLECTION_ID
                )
            assertNotNull(wantSnap)
            assertTrue(wantSnap!!.isPriorityScope)
            assertTrue(wantSnap.familiaritySignals.isEmpty())
        }

    @Test
    fun `familiarity DAO queries use indexed plans before and after ANALYZE`() = runTest {
        val dbFile = File(tempDir, "plans_v30.db")
        val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val db =
            Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
                .setDriver(ConfiguredBundledSQLiteDriver())
                .setQueryCoroutineContext(roomScope.coroutineContext)
                .addCallback(RocheDatabase.schemaCallback())
                .build()
        try {
            val dao = db.dao()
            val nowMs = System.currentTimeMillis()
            dao.upsertEntry(edgeEntry("alb-p", EntryKind.ALBUM, "Plan LP", nowMs))
            for (i in 0..<8) {
                val sid = "song-p-$i"
                dao.upsertEntry(edgeEntry(sid, EntryKind.SONG, "Song $i", nowMs))
                dao.upsertCollectionEntry(edgeMembership("alb-p", sid, nowMs))
                dao.upsertConsumptionLog(edgeLog("lp-$i", sid, "consumed", nowMs - i * EDGE_MIN_MS))
            }
            loadFamiliaritySignalsForCollection(
                dao = dao,
                memberIds = listOf("song-p-0"),
                knownKinds = listOf(EntryKind.SONG),
                writeLock = db.writeLock,
            )
        } finally {
            runBlocking { roomScope.coroutineContext[Job]?.cancelAndJoin() }
            db.close()
        }

        BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
            for (phase in listOf("pre-ANALYZE", "post-ANALYZE")) {
                if (phase == "post-ANALYZE") conn.execSQL("ANALYZE")

                val singleAlbumPlan =
                    explainPlan(
                        conn,
                        "SELECT ce.collectionId, ce.entryId, strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) " +
                            "FROM collection_entries ce " +
                            "CROSS JOIN entries s ON s.id = ce.entryId " +
                            "CROSS JOIN consumption_log cl ON cl.entryId = s.id " +
                            "WHERE ce.collectionId = 'alb-p' AND s.kind = 'song' " +
                            "AND COALESCE(s.mergedIntoId, '') = '' AND cl.status = 'consumed'",
                    )
                assertTrue(
                    singleAlbumPlan.contains("SEARCH ce USING") &&
                        !singleAlbumPlan.contains("SCAN cl"),
                    "$phase: single-album play query must drive from ce, got: $singleAlbumPlan",
                )

                val topFamiliarPlan =
                    explainPlan(
                        conn,
                        "SELECT fc.entryId FROM entry_familiarity_cache fc " +
                            "CROSS JOIN entries e ON e.id = fc.entryId " +
                            "WHERE fc.entryKind = 'song' AND e.kind = 'song' " +
                            "AND COALESCE(e.mergedIntoId, '') = '' " +
                            "ORDER BY fc.playCount DESC, fc.lastConsumedMs DESC, fc.entryId ASC " +
                            "LIMIT 64",
                    )
                assertTrue(
                    topFamiliarPlan.contains(
                        "index_entry_familiarity_cache_entryKind_playCount_lastConsumedMs_entryId"
                    ) && !topFamiliarPlan.contains("TEMP B-TREE"),
                    "$phase: top-familiar query must use covering familiarity index without sort, got: $topFamiliarPlan",
                )

                val songAggPlan =
                    explainPlan(
                        conn,
                        "SELECT agg.entryId, agg.playCount, agg.lastConsumedTs " +
                            "FROM (SELECT cl.entryId, COUNT(*) AS playCount, " +
                            "MAX(strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts)) AS lastConsumedTs " +
                            "FROM consumption_log cl WHERE cl.status = 'consumed' " +
                            "GROUP BY cl.entryId) agg " +
                            "CROSS JOIN entries e ON e.id = agg.entryId " +
                            "WHERE e.kind = 'song' AND COALESCE(e.mergedIntoId, '') = ''",
                    )
                assertTrue(
                    !songAggPlan.contains("TEMP B-TREE"),
                    "$phase: song agg query must not build a temp B-tree, got: $songAggPlan",
                )
            }
        }
    }

    private suspend fun seedOver256ComparedSongs(catalog: CatalogStore): List<String> {
        val dao = database.dao()
        val oldMs = System.currentTimeMillis() - 900 * EDGE_DAY_MS
        val entries = ArrayList<EntryEntity>(620)
        val logs = ArrayList<ConsumptionLogEntity>(1_600)
        val comparedIds = (0..<300).map { "song-cmp-%04d".format(it) }
        comparedIds.forEach { id ->
            entries.add(edgeEntry(id, EntryKind.SONG, "Compared $id", oldMs))
            repeat(25) { p ->
                logs.add(edgeLog("l-$id-$p", id, "consumed", oldMs + p * EDGE_MIN_MS))
            }
        }
        val targetIds = (0..<4).map { "song-target-$it" }
        targetIds.forEach { id ->
            entries.add(edgeEntry(id, EntryKind.SONG, "Target $id", oldMs))
            repeat(18) { p ->
                logs.add(edgeLog("l-$id-$p", id, "consumed", oldMs + p * EDGE_MIN_MS))
            }
        }
        repeat(310) { i ->
            val id = "song-fill-%04d".format(i)
            entries.add(edgeEntry(id, EntryKind.SONG, "Filler $i", oldMs))
            logs.add(edgeLog("l-$id", id, "consumed", oldMs))
        }
        dao.upsertEntries(entries)
        dao.upsertConsumptionLogs(logs)
        comparedIds.chunked(5).forEach { chunk ->
            catalog.recordComparison(chunk.map { listOf(it) })
        }
        return targetIds
    }

    private suspend fun seedManualBookListWithForeignFavorites():
        Triple<String, Set<String>, List<String>> {
        val dao = database.dao()
        val nowMs = System.currentTimeMillis()
        val oldMs = nowMs - 600 * EDGE_DAY_MS
        val colId = "manual-big-books"
        dao.upsertEntry(edgeEntry(colId, EntryKind.COLLECTION, "Big Book List", oldMs))
        dao.upsertCollectionSpec(
            CollectionSpecEntity(collectionId = colId, slug = colId, role = "list")
        )
        val foreignIds = (0..<10).map { "foreign-book-$it" }.toSet()
        val entries = ArrayList<EntryEntity>(540)
        val logs = ArrayList<ConsumptionLogEntity>(1_200)
        val memberships = ArrayList<CollectionEntryEntity>(520)
        foreignIds.forEach { fid ->
            entries.add(edgeEntry(fid, EntryKind.BOOK, "Foreign $fid", nowMs - EDGE_HOUR_MS))
            repeat(50) { p ->
                logs.add(edgeLog("lf-$fid-$p", fid, "consumed", nowMs - (p + 1) * EDGE_HOUR_MS))
            }
        }
        val memberFavs = (0..<4).map { "member-fav-$it" }
        memberFavs.forEach { id ->
            entries.add(edgeEntry(id, EntryKind.BOOK, "Fav $id", oldMs))
            memberships.add(edgeMembership(colId, id, oldMs))
            repeat(12) { p ->
                logs.add(edgeLog("lm-$id-$p", id, "consumed", oldMs + p * EDGE_DAY_MS))
            }
        }
        repeat(516) { i ->
            val id = "member-book-%04d".format(i)
            entries.add(edgeEntry(id, EntryKind.BOOK, "Book $i", oldMs))
            memberships.add(edgeMembership(colId, id, oldMs))
            logs.add(edgeLog("lm-$id", id, "consumed", oldMs))
        }
        dao.upsertEntries(entries)
        dao.upsertCollectionEntries(memberships)
        dao.upsertConsumptionLogs(logs)
        return Triple(colId, foreignIds, memberFavs)
    }

    private fun explainPlan(conn: androidx.sqlite.SQLiteConnection, sql: String): String {
        val parts = ArrayList<String>()
        conn.prepare("EXPLAIN QUERY PLAN $sql").use { stmt ->
            while (stmt.step()) {
                parts.add(stmt.getText(3))
            }
        }
        return parts.joinToString(" | ")
    }

    private fun edgeEntry(
        id: String,
        kind: EntryKind,
        title: String,
        tsMs: Long,
        metadataJson: String = "{}",
    ): EntryEntity {
        val iso = formatUtcMillisIso(Instant.ofEpochMilli(tsMs))
        return EntryEntity(
            id = id,
            kind = kind.wireValue,
            title = title,
            createdAt = iso,
            updatedAt = iso,
            hlc = EDGE_HLC,
            metadataJson = metadataJson,
        )
    }

    private fun edgeLog(
        id: String,
        entryId: String,
        status: String,
        tsMs: Long,
    ): ConsumptionLogEntity {
        val iso = formatUtcMillisIso(Instant.ofEpochMilli(tsMs))
        return ConsumptionLogEntity(
            id = id,
            entryId = entryId,
            ts = iso,
            status = status,
            createdAt = iso,
            hlc = EDGE_HLC,
        )
    }

    private fun edgeMembership(
        collectionId: String,
        entryId: String,
        tsMs: Long,
    ): CollectionEntryEntity =
        CollectionEntryEntity(
            collectionId = collectionId,
            entryId = entryId,
            addedAt = formatUtcMillisIso(Instant.ofEpochMilli(tsMs)),
            hlc = EDGE_HLC,
        )
}
