package com.grayvines.roche.bench

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.grayvines.melpomene.MelSuite
import com.grayvines.roche.data.local.RocheDatabase
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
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
    fun `cli parser handles domain flags and rejects unknown legacy flags`() {
        val cfg =
            parseCliArgs(
                arrayOf(
                    "--fixture",
                    "/tmp/example.db",
                    "--scale",
                    "small",
                    "--analyze",
                    "--rebuild",
                )
            )
        assertEquals(File("/tmp/example.db"), cfg.fixture)
        assertEquals(BenchScale.SMALL, cfg.scale)
        assertTrue(cfg.analyze)
        assertTrue(cfg.rebuild)
        val unknownErr =
            assertThrows(IllegalArgumentException::class.java) { parseCliArgs(arrayOf("--smoke")) }
        assertEquals("Unknown argument: --smoke", unknownErr.message)
        val missingValErr =
            assertThrows(IllegalArgumentException::class.java) { parseCliArgs(arrayOf("--scale")) }
        assertEquals("--scale requires a value", missingValErr.message)
    }

    @Test
    fun `list registration declares all cases without touching fixture directory`() = runTest {
        val suite = MelSuite()
        registerAndroidCaseMetas(suite)
        val out = StringWriter()
        suite.runSuspend(
            StringReader("""{"cmd":"init","mode":"list"}${'\n'}{"cmd":"quit"}${'\n'}"""),
            out,
        )
        val initReply = parseJsonLines(out.toString()).single()
        assertEquals(1, initReply.getValue("protocol").jsonPrimitive.int)
        val cases = initReply.getValue("cases").jsonArray.map { it.jsonObject }
        assertEquals(AndroidCaseKind.entries.size, cases.size)
        assertEquals(
            AndroidCaseKind.entries.map { it.id },
            cases.map { it.getValue("id").jsonPrimitive.content },
        )
        val coldMeta = cases.first {
            it.getValue("id").jsonPrimitive.content ==
                AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD.id
        }
        assertEquals(true, coldMeta.getValue("cold").jsonPrimitive.boolean)
        assertEquals(3, coldMeta.getValue("iters").jsonPrimitive.int)
        assertEquals(1, coldMeta.getValue("warmup_iters").jsonPrimitive.int)
        assertEquals(1, coldMeta.getValue("rounds").jsonPrimitive.int)
    }

    @Test
    fun `worker protocol list and zero-match filter skip fixture creation`() = runTest {
        val untouchedCache = File(tempDir, "never_created_cache")
        val cfg = AndroidBenchConfig(scale = BenchScale.SMALL, cacheDir = untouchedCache)

        val listOut = StringWriter()
        runAndroidBenchWorker(
            cfg,
            StringReader("""{"cmd":"init","mode":"list"}${'\n'}{"cmd":"quit"}${'\n'}"""),
            listOut,
        )
        assertFalse(untouchedCache.exists(), "--list must never create cacheDir")
        val listReply = parseJsonLines(listOut.toString()).single()
        assertEquals(1, listReply.getValue("protocol").jsonPrimitive.int)
        val listCaseIds =
            listReply.getValue("cases").jsonArray.map {
                it.jsonObject.getValue("id").jsonPrimitive.content
            }
        assertEquals(AndroidCaseKind.entries.map { it.id }, listCaseIds)

        val zeroOut = StringWriter()
        runAndroidBenchWorker(
            cfg,
            StringReader(
                """{"cmd":"init","mode":"bench","filter":"no_such_case_xyz"}${'\n'}{"cmd":"quit"}${'\n'}"""
            ),
            zeroOut,
        )
        assertFalse(untouchedCache.exists(), "0-match filter must never create cacheDir")
        val zeroReply = parseJsonLines(zeroOut.toString()).single()
        assertEquals(1, zeroReply.getValue("protocol").jsonPrimitive.int)
        assertTrue(zeroReply.getValue("cases").jsonArray.isEmpty())
    }

    @Test
    fun `cold inbox benchmark cleans up fresh scratch dirs across multiple iterations`() = runTest {
        val cacheDir = File(tempDir, "cache_cold_multi")
        val tmpDir = File(checkNotNull(System.getProperty("java.io.tmpdir")))
        val session =
            openAndroidBenchSession(
                AndroidBenchConfig(scale = BenchScale.SMALL, cacheDir = cacheDir)
            )
        val scratchDir = session.scratchDir
        try {
            val coldDirsBefore = listColdScratchDirs(tmpDir)
            val ctx =
                MelSuite.RunCtx(
                    id = AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD.id,
                    iters = 2,
                    phase = MelSuite.Phase.MEASURE,
                    round = 0,
                )
            val timed = measureColdInboxWindow(ctx, session.ctx.sourceDbFile, session.ctx.handles)
            assertTrue(timed.totalNs >= 0L)
            assertFalse((timed.out.parity as? String).isNullOrBlank())
            val leakedColdDirs = listColdScratchDirs(tmpDir) - coldDirsBefore
            assertTrue(
                leakedColdDirs.isEmpty(),
                "Expected no leaked cold scratch dirs, found: $leakedColdDirs",
            )
        } finally {
            session.close()
            assertFalse(scratchDir.exists(), "Scratch directory was not deleted on close")
        }
    }

    @Test
    fun `worker protocol smoke run is deterministic, immutable, and puts explain in diagnostics`() =
        runTest {
            val cacheDir = File(tempDir, "cache")
            val cachedDb = ensureCachedAndroidFixture(cacheDir = cacheDir, scale = BenchScale.SMALL)
            val cachedBytesBefore = cachedDb.readBytes()
            val config = AndroidBenchConfig(scale = BenchScale.SMALL, cacheDir = cacheDir)
            val initCtx =
                MelSuite.InitCtx(
                    mode = MelSuite.InitMode.SMOKE,
                    filter = null,
                    jit = true,
                    seed = 1,
                )

            val run1 = runSmokePass(config, initCtx)
            val run2 = runSmokePass(config, initCtx)

            assertEquals(AndroidCaseKind.entries.size, run1.results.size)
            assertEquals(run1.results.size, run2.results.size)

            val seenIds = HashSet<String>()
            for (idx in run1.results.indices) {
                val id = run1.caseIds[idx]
                val c1 = run1.results[idx]
                val c2 = run2.results[idx]
                assertTrue(seenIds.add(id), "Duplicate case id: $id")
                assertEquals(1L, c1.getValue("iters").jsonPrimitive.long)
                val totalNs = c1.getValue("total_ns").jsonPrimitive.long
                assertTrue(totalNs >= 0L, "Expected total_ns >= 0 for $id, got $totalNs")

                val parity1 = c1["parity"]?.jsonPrimitive?.takeIf { it.isString }?.content
                assertTrue(!parity1.isNullOrBlank(), "Missing parity on $id")
                assertEquals(
                    parity1,
                    c2["parity"]?.jsonPrimitive?.takeIf { it.isString }?.content,
                    "Parity drift on $id",
                )

                val extra1 = c1.getValue("extra_info").jsonObject
                assertEquals(
                    extra1,
                    c2.getValue("extra_info").jsonObject,
                    "extra_info drift on $id",
                )
                assertFalse("explain" in extra1, "extra_info must never contain explain")
                assertFalse("analyzed" in extra1, "extra_info must never contain analyzed")
                assertFalse(
                    "schema_version" in extra1,
                    "extra_info must never contain schema_version",
                )
            }

            // SQL query plans and analyzed state live in non-gating init diagnostics.
            for (kind in
                listOf(
                    AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_WARM,
                    AndroidCaseKind.INBOX_WINDOW_ARCHIVED_ALL,
                    AndroidCaseKind.INBOX_BATCH_DISMISS_SUMMARY,
                    AndroidCaseKind.INBOX_LEGACY_FEED_LINKS,
                    AndroidCaseKind.HOME_IN_PROGRESS_READER,
                )) {
                val initCase =
                    run1.initCases.first { it.getValue("id").jsonPrimitive.content == kind.id }
                val diag = initCase["diagnostics"]?.jsonObject
                assertEquals(
                    false,
                    diag?.get("analyzed")?.jsonPrimitive?.booleanOrNull,
                    "Expected analyzed diagnostic on ${kind.id}",
                )
                val plan = diag?.get("explain")?.jsonPrimitive?.takeIf { it.isString }?.content
                assertTrue(!plan.isNullOrBlank(), "Expected EXPLAIN diagnostic for ${kind.id}")
            }

            // Cached fixture DB must remain byte-for-byte immutable with zero sidecar or temp
            // leaks.
            assertArrayEquals(cachedBytesBefore, cachedDb.readBytes())
            assertEquals(
                listOf(cachedDb.name),
                cacheDir.listFiles()?.map { it.name }?.sorted().orEmpty(),
                "Expected only the cached DB file in cacheDir (no .tmp_*, -wal, -shm, or .lck leaks)",
            )
            // Rebuilding an existing fixture must clear pre-existing target sidecars (`.lck`) and
            // leave zero temp or Room lock sidecars behind.
            val staleTargetLock = File("${cachedDb.path}.lck")
            staleTargetLock.writeText("")
            val rebuiltDb =
                ensureCachedAndroidFixture(
                    cacheDir = cacheDir,
                    scale = BenchScale.SMALL,
                    rebuild = true,
                )
            assertEquals(cachedDb, rebuiltDb)
            assertFalse(staleTargetLock.exists(), "Stale target .lck sidecar was not removed")
            assertEquals(
                listOf(cachedDb.name),
                cacheDir.listFiles()?.map { it.name }?.sorted().orEmpty(),
                "Expected only the rebuilt DB file in cacheDir (no .tmp_*, -wal, -shm, or .lck leaks)",
            )

            val diaryIdx = run1.caseIds.indexOf(AndroidCaseKind.SEARCH_DIARY_NOTES_LIKE.id)
            val diaryExtra = run1.results[diaryIdx].getValue("extra_info").jsonObject
            val diaryCount = diaryExtra.getValue("result_count").jsonPrimitive.int
            assertTrue(diaryCount > 0, "Expected diary search matches")

            val inProgIdx = run1.caseIds.indexOf(AndroidCaseKind.HOME_IN_PROGRESS_READER.id)
            val inProgExtra = run1.results[inProgIdx].getValue("extra_info").jsonObject
            val inProgCount = inProgExtra.getValue("result_count").jsonPrimitive.int
            assertTrue(inProgCount > 0, "Expected in-progress entries")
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
            val initCtx =
                MelSuite.InitCtx(
                    mode = MelSuite.InitMode.SMOKE,
                    filter = "inbox[count_unread],home[in_progress_reader]",
                    jit = true,
                    seed = 1,
                )
            val pass =
                runSmokePass(
                    AndroidBenchConfig(fixture = roFixture, scale = BenchScale.SMALL),
                    initCtx,
                )
            assertEquals(2, pass.results.size)
            assertArrayEquals(cachedBytesBefore, roFixture.readBytes())
            assertFalse(File("${roFixture.path}-wal").exists())
            assertFalse(File("${roFixture.path}-shm").exists())
        } finally {
            roFixture.setWritable(true, false)
        }
    }

    private data class SmokePassOutput(
        val caseIds: List<String>,
        val initCases: List<JsonObject>,
        val results: List<JsonObject>,
    )

    private fun listColdScratchDirs(tmpDir: File): Set<String> =
        tmpDir
            .listFiles { file ->
                file.isDirectory && file.name.startsWith("roche-android-bench-cold-")
            }
            ?.mapTo(HashSet()) { it.name }
            .orEmpty()

    private fun parseJsonLines(output: String): List<JsonObject> =
        output
            .lines()
            .filter { it.isNotBlank() }
            .map { line -> Json.parseToJsonElement(line).jsonObject }

    private suspend fun runSmokePass(
        config: AndroidBenchConfig,
        initCtx: MelSuite.InitCtx,
    ): SmokePassOutput {
        val session = openAndroidBenchSession(config)
        val scratchDir = session.scratchDir
        try {
            val suite = MelSuite()
            registerAndroidCases(initCtx, suite, session)
            val selectedIds =
                AndroidCaseKind.entries.filter { initCtx.selected(it.id) }.map { it.id }
            val commands = buildString {
                appendLine(
                    buildJsonObject {
                        put("cmd", "init")
                        put("mode", "smoke")
                        initCtx.filter?.let { put("filter", it) }
                        put("jit", initCtx.jit)
                        put("seed", initCtx.seed)
                    }
                )
                selectedIds.forEachIndexed { idx, id ->
                    appendLine(
                        buildJsonObject {
                            put("cmd", "run")
                            put("idx", idx)
                            put("id", id)
                            put("iters", 1)
                            put("phase", "smoke")
                        }
                    )
                }
                appendLine("""{"cmd":"quit"}""")
            }
            val out = StringWriter()
            suite.runSuspend(StringReader(commands), out)
            val replies = parseJsonLines(out.toString())
            assertEquals(selectedIds.size + 1, replies.size)
            val initCases = replies.first().getValue("cases").jsonArray.map { it.jsonObject }
            return SmokePassOutput(
                caseIds = initCases.map { it.getValue("id").jsonPrimitive.content },
                initCases = initCases,
                results = replies.drop(1),
            )
        } finally {
            session.close()
            assertFalse(scratchDir.exists(), "Scratch directory was not deleted on close")
        }
    }
}
