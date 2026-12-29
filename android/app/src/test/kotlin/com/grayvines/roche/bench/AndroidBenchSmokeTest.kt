package com.grayvines.roche.bench

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.grayvines.roche.data.local.RocheDatabase
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AndroidBenchSmokeTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `compiled Room schema version constant matches live PRAGMA user_version`() = runTest {
        val probeDb = File(tempDir, "schema_probe.db")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val db =
            Room.databaseBuilder<RocheDatabase>(name = probeDb.absolutePath)
                .setDriver(BundledSQLiteDriver())
                .setQueryCoroutineContext(scope.coroutineContext)
                .build()
        try {
            db.dao().countAllEntries()
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            db.close()
        }
        var observedVersion = 0
        BundledSQLiteDriver().open(probeDb.absolutePath).use { conn ->
            conn.prepare("PRAGMA user_version").use { stmt ->
                if (stmt.step()) {
                    observedVersion = stmt.getInt(0)
                }
            }
        }
        assertEquals(COMPILED_ROOM_SCHEMA_VERSION, observedVersion)
    }

    @Test
    fun `cli parser handles --fixture and --explain and rejects --omit-explain`() {
        val cfg =
            parseCliArgs(
                arrayOf(
                    "--fixture",
                    "/tmp/example.db",
                    "--explain",
                    "--scale",
                    "small",
                    "--iters",
                    "5",
                )
            )
        assertEquals(File("/tmp/example.db"), cfg.fixture)
        assertTrue(cfg.explain)
        assertEquals(BenchScale.SMALL, cfg.scale)
        assertEquals(5, cfg.explicitIters)
        assertThrows(IllegalArgumentException::class.java) {
            parseCliArgs(arrayOf("--omit-explain"))
        }
    }

    @Test
    fun `melpomene filter handles OR, AND, NOT, and case insensitivity`() {
        assertTrue(matchesMelpomeneFilter("", "inbox[window_unread_all_warm]"))
        assertTrue(matchesMelpomeneFilter("INBOX+WARM", "inbox[window_unread_all_warm]"))
        assertFalse(matchesMelpomeneFilter("inbox+warm,!unread", "inbox[window_unread_all_warm]"))
        assertTrue(matchesMelpomeneFilter("feeds,ranking+ep", "ranking[ep_solve]"))
        assertFalse(matchesMelpomeneFilter("feeds,ranking+ep", "home[cold_load]"))
        assertFalse(
            matchesMelpomeneFilter("!contention", "inbox[contention_window_vs_summary_and_write]")
        )
    }

    @Test
    fun `calibration parser accepts positive integers and rejects zero`() {
        val parsed = parseCalibrationJson("""{"inbox[count_unread]": 20, "feeds[stats_load]": 5}""")
        assertEquals(20, parsed["inbox[count_unread]"])
        assertEquals(5, parsed["feeds[stats_load]"])
        assertThrows(IllegalArgumentException::class.java) {
            parseCalibrationJson("""{"inbox[count_unread]": 0}""")
        }
    }

    @Test
    fun `smoke suite at small scale is deterministic, immutable, and omits volatile extra_info`() =
        runTest {
            val cacheDir = File(tempDir, "cache")
            val outFile = File(tempDir, "mel_suite_out.json")
            val cachedDb = ensureCachedAndroidFixture(cacheDir = cacheDir, scale = BenchScale.SMALL)
            val cachedBytesBefore = cachedDb.readBytes()

            val config =
                AndroidBenchConfig(
                    scale = BenchScale.SMALL,
                    cacheDir = cacheDir,
                    smoke = true,
                )
            val env = MelpomeneEnv(suiteOut = outFile, smokeOnly = true)

            val run1 = runAndroidBench(config, env)
            writeSuiteJsonAtomic(outFile, run1)
            val run2 = runAndroidBench(config, env)

            assertEquals(AndroidCaseKind.entries.size, run1.cases.size)
            assertEquals(run1.cases.size, run2.cases.size)

            val rawJson = outFile.readText(StandardCharsets.UTF_8)
            val root = Json.parseToJsonElement(rawJson).jsonObject
            val casesArr = requireNotNull(root["cases"]?.jsonArray)
            assertEquals(AndroidCaseKind.entries.size, casesArr.size)

            val seenIds = HashSet<String>()
            for (idx in run1.cases.indices) {
                val c1 = run1.cases[idx]
                val c2 = run2.cases[idx]
                val obj = casesArr[idx].jsonObject

                assertTrue(seenIds.add(c1.id), "Duplicate case id: ${c1.id}")
                assertEquals(c1.id, obj["id"]?.jsonPrimitive?.content)
                assertEquals(c1.group, obj["group"]?.jsonPrimitive?.content)
                assertEquals(1, obj["iters"]?.jsonPrimitive?.int)
                val totalNs = obj["total_ns"]?.jsonPrimitive?.long ?: -1L
                assertTrue(totalNs >= 0L, "Expected total_ns >= 0 for ${c1.id}, got $totalNs")

                val parity1 = c1.parity
                assertTrue(!parity1.isNullOrBlank(), "Missing parity on ${c1.id}")
                assertEquals(parity1, c2.parity, "Parity drift on ${c1.id}")
                assertEquals(c1.extraInfo, c2.extraInfo, "extra_info drift on ${c1.id}")
                val extra = requireNotNull(c1.extraInfo)
                assertFalse("explain" in extra, "extra_info must never contain explain")
                assertFalse(
                    "schema_version" in extra,
                    "extra_info must never contain schema_version",
                )
            }

            // Cached fixture DB must remain byte-for-byte immutable with zero -wal/-shm sidecars.
            assertArrayEquals(cachedBytesBefore, cachedDb.readBytes())
            assertFalse(File("${cachedDb.path}-wal").exists())
            assertFalse(File("${cachedDb.path}-shm").exists())

            // Verify new high-value benchmark cases produced non-empty results.
            val diaryCase = run1.cases.first { it.id == AndroidCaseKind.SEARCH_DIARY_NOTES_LIKE.id }
            val diaryCount = diaryCase.extraInfo?.get("result_count")?.jsonPrimitive?.int ?: 0
            assertTrue(diaryCount > 0, "Expected non-empty diary search matches")
            val inProgressCase =
                run1.cases.first { it.id == AndroidCaseKind.HOME_IN_PROGRESS_READER.id }
            val inProgressCount =
                inProgressCase.extraInfo?.get("result_count")?.jsonPrimitive?.int ?: 0
            assertTrue(inProgressCount > 0, "Expected non-empty in-progress reader entries")
        }

    @Test
    fun `explicit --fixture runs against read-only copy without mutating source`() = runTest {
        val cacheDir = File(tempDir, "cache_ro")
        val cachedDb = ensureCachedAndroidFixture(cacheDir = cacheDir, scale = BenchScale.SMALL)
        val cachedBytesBefore = cachedDb.readBytes()
        val roFixture = File(tempDir, "readonly_fixture.db")
        Files.copy(cachedDb.toPath(), roFixture.toPath(), StandardCopyOption.REPLACE_EXISTING)
        roFixture.setReadOnly()
        try {
            val roRun =
                runAndroidBench(
                    AndroidBenchConfig(
                        fixture = roFixture,
                        scale = BenchScale.SMALL,
                        filter = "inbox[count_unread],home[in_progress_reader]",
                        smoke = true,
                    ),
                    MelpomeneEnv(smokeOnly = true),
                )
            assertEquals(2, roRun.cases.size)
            assertArrayEquals(cachedBytesBefore, roFixture.readBytes())
            assertFalse(File("${roFixture.path}-wal").exists())
            assertFalse(File("${roFixture.path}-shm").exists())
        } finally {
            roFixture.setWritable(true, false)
        }
    }

    @Test
    fun `opt-in explain collector covers actual ALL_FORMAT queries on scratch copy`() = runTest {
        val cacheDir = File(tempDir, "cache_explain")
        val cachedDb = ensureCachedAndroidFixture(cacheDir = cacheDir, scale = BenchScale.SMALL)
        val (scratchDir, scratchDb) = copySqliteToScratchDir(cachedDb, "roche-explain-test-")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var db: RocheDatabase? = null
        try {
            val opened = openBenchRocheDatabase(scratchDb, scope)
            db = opened
            val handles =
                inspectAndroidFixtureHandles(
                    dbFile = scratchDb,
                    db = opened,
                    scaleEntries = BenchScale.SMALL.entries,
                    analyzed = false,
                )
            val plans = collectExplainSummaries(scratchDb, handles)
            for (kind in
                listOf(
                    AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_WARM,
                    AndroidCaseKind.INBOX_WINDOW_ARCHIVED_ALL,
                    AndroidCaseKind.INBOX_BATCH_DISMISS_SUMMARY,
                    AndroidCaseKind.INBOX_LEGACY_FEED_LINKS,
                    AndroidCaseKind.HOME_IN_PROGRESS_READER,
                )) {
                assertTrue(!plans[kind].isNullOrBlank(), "Expected EXPLAIN summary for ${kind.id}")
            }
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            db?.close()
            deleteScratchDirQuietly(scratchDir)
        }
        assertFalse(scratchDir.exists())
    }
}
