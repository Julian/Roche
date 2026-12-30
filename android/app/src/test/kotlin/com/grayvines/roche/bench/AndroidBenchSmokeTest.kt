package com.grayvines.roche.bench

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.grayvines.roche.data.local.RocheDatabase
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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
    fun `melpomene filter handles OR, AND, NOT, and case insensitivity`() {
        assertTrue(MelSuite.matchesFilter("", "inbox[window_unread_all_warm]"))
        assertTrue(MelSuite.matchesFilter("INBOX+WARM", "inbox[window_unread_all_warm]"))
        assertFalse(MelSuite.matchesFilter("inbox+warm,!unread", "inbox[window_unread_all_warm]"))
        assertTrue(MelSuite.matchesFilter("feeds,ranking+ep", "ranking[ep_solve]"))
        assertFalse(MelSuite.matchesFilter("feeds,ranking+ep", "home[cold_load]"))
        assertFalse(
            MelSuite.matchesFilter("!contention", "inbox[contention_window_vs_summary_and_write]")
        )
    }

    @Test
    fun `list registration declares all cases without touching fixture directory`() {
        val suite = MelSuite()
        registerAndroidCaseMetas(suite)
        val initReply = suite.buildInitReply()
        assertEquals(1, initReply["protocol"])
        @Suppress("UNCHECKED_CAST") val cases = initReply["cases"] as List<Map<String, Any?>>
        assertEquals(AndroidCaseKind.entries.size, cases.size)
        assertEquals(AndroidCaseKind.entries.map { it.id }, cases.map { it["id"] })
        val coldMeta = cases.first { it["id"] == AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD.id }
        assertEquals(true, coldMeta["cold"])
        assertEquals(3, coldMeta["iters"])
        assertEquals(1, coldMeta["warmup_iters"])
        assertEquals(1, coldMeta["rounds"])
    }

    @Test
    fun `worker protocol stdio list and zero-match filter skip fixture creation`() = runTest {
        val untouchedCache = File(tempDir, "never_created_cache")
        val cfg = AndroidBenchConfig(scale = BenchScale.SMALL, cacheDir = untouchedCache)

        val listIo =
            runWithStdio("""{"cmd":"init","mode":"list"}${'\n'}{"cmd":"quit"}${'\n'}""") {
                runAndroidBenchWorker(cfg)
            }
        assertFalse(untouchedCache.exists(), "--list must never create cacheDir")
        val listLine = listIo.stdout.trim()
        assertTrue(MelJson.validateObject(listLine), "init reply must be valid JSON: $listLine")
        assertEquals(1L, MelJson.extractLong(listLine, "protocol"))
        assertTrue(listLine.contains(AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD.id))

        val zeroIo =
            runWithStdio(
                """{"cmd":"init","mode":"bench","filter":"no_such_case_xyz"}${'\n'}{"cmd":"quit"}${'\n'}"""
            ) {
                runAndroidBenchWorker(cfg)
            }
        assertFalse(untouchedCache.exists(), "0-match filter must never create cacheDir")
        assertTrue(MelJson.validateObject(zeroIo.stdout.trim()))
        assertTrue(zeroIo.stdout.contains(""""cases":[]"""))
    }

    @Test
    fun `adapter stdio handles gc, println isolation, suspending runMain, and error replies`() {
        val origOut = System.out
        val io =
            runWithStdioSync(
                """{"cmd":"init","mode":"bench"}${'\n'}""" +
                    """{"cmd":"gc"}${'\n'}""" +
                    """{"cmd":"run","idx":0,"iters":2,"phase":"measure"}${'\n'}""" +
                    """{"cmd":"quit"}${'\n'}"""
            ) {
                MelSuite()
                    .apply {
                        case("async[io]") {
                            println("diag-noise-to-stderr")
                            val tag = withContext(Dispatchers.IO) { "ok-io" }
                            MelSuite.RunOut(parity = tag, extraInfo = mapOf("k" to 1))
                        }
                    }
                    .runMain()
            }
        assertTrue(System.out === origOut, "System.out must be restored after runMain()")
        val lines = io.stdout.lines().filter { it.isNotBlank() }
        assertEquals(3, lines.size)
        for (line in lines) {
            assertTrue(MelJson.validateObject(line), "Expected valid JSON line: $line")
        }
        assertEquals("""{"ok":true}""", lines[1])
        assertEquals("ok-io", MelJson.extractString(lines[2], "parity"))
        assertTrue(io.stderr.contains("diag-noise-to-stderr"))
        assertFalse(io.stdout.contains("diag-noise-to-stderr"))

        // Protocol error replies must emit {"ok":false,"error":...} and still restore System.out.
        val badInputs =
            listOf(
                """{"cmd":"run","idx":0,"iters":1}${'\n'}""",
                """{"cmd":"init"}${'\n'}{"cmd":"init"}${'\n'}""",
                """{"cmd":"init"}${'\n'}{"cmd":"unknown"}${'\n'}""",
                """{"cmd":"init"}${'\n'}{"cmd":"run","idx":9,"iters":1}${'\n'}""",
                """{"cmd":"init"}${'\n'}{"cmd":"run","idx":0,"iters":0}${'\n'}""",
                """{"cmd":"init"}${'\n'}{"cmd":"run","idx":1,"iters":1}${'\n'}""",
                """{"cmd":"init"}${'\n'}{"cmd":"run","idx":0,"iters":1.5}${'\n'}""",
                """{"cmd":"quit"${'\n'}""",
            )
        for (stdinPayload in badInputs) {
            var threw = false
            val errIo =
                runWithStdioSync(stdinPayload) {
                    try {
                        MelSuite()
                            .apply {
                                case("ok") { MelSuite.RunOut(parity = "p") }
                                caseMeta("meta_only")
                            }
                            .runMain()
                    } catch (_: RuntimeException) {
                        threw = true
                    }
                }
            assertTrue(threw, "Expected exception for invalid input: $stdinPayload")
            assertTrue(System.out === origOut, "System.out must be restored after protocol error")
            val lastLine = errIo.stdout.lines().last { it.isNotBlank() }
            assertEquals(false, MelJson.extractBoolean(lastLine, "ok"))
            assertFalse(MelJson.extractString(lastLine, "error").isNullOrBlank())
        }
    }

    @Test
    fun `MelJson validates syntax, token boundaries, unicode escapes, and finite floats`() {
        assertNull(MelJson.extractLong("""{"idx":0.5}""", "idx"))
        assertNull(MelJson.extractLong("""{"idx":1e3}""", "idx"))
        assertNull(MelJson.extractLong("""{"idx":1abc}""", "idx"))
        assertEquals(-5L, MelJson.extractLong("""{"seed":-5}""", "seed"))
        assertNull(MelJson.extractBoolean("""{"jit":true_foo}""", "jit"))
        assertNull(MelJson.extractBoolean("""{"jit":falsehood}""", "jit"))
        assertEquals(true, MelJson.extractBoolean("""{"jit":true}""", "jit"))
        assertNull(MelJson.extractString("""{"s":"\u-001"}""", "s"))
        assertNull(MelJson.extractString("""{"s":"\u+001"}""", "s"))
        assertEquals("A", MelJson.extractString("""{"s":"\u0041"}""", "s"))
        assertFalse(MelJson.validateObject("""{"a":1 "cmd":"quit"}"""))
        assertTrue(MelJson.validateObject("""{"msg":"{\"idx\":99}","idx":2}"""))
        assertEquals(2L, MelJson.extractLong("""{"msg":"{\"idx\":99}","idx":2}""", "idx"))
        assertThrows(IllegalArgumentException::class.java) {
            MelJson.encode(doubleArrayOf(1.0, Double.NaN))
        }
    }

    @Test
    fun `cold inbox benchmark cleans up fresh scratch dirs across multiple iterations`() = runTest {
        val cacheDir = File(tempDir, "cache_cold_multi")
        val session =
            openAndroidBenchSession(
                AndroidBenchConfig(scale = BenchScale.SMALL, cacheDir = cacheDir)
            )
        try {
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
        } finally {
            session.close()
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
                assertEquals(1L, c1["iters"])
                val totalNs = c1["total_ns"] as Long
                assertTrue(totalNs >= 0L, "Expected total_ns >= 0 for $id, got $totalNs")

                val parity1 = c1["parity"] as? String
                assertTrue(!parity1.isNullOrBlank(), "Missing parity on $id")
                assertEquals(parity1, c2["parity"], "Parity drift on $id")

                @Suppress("UNCHECKED_CAST") val extra1 = c1["extra_info"] as Map<String, Any?>
                assertEquals(extra1, c2["extra_info"], "extra_info drift on $id")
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
                val initCase = run1.initCases.first { it["id"] == kind.id }
                @Suppress("UNCHECKED_CAST") val diag = initCase["diagnostics"] as? Map<String, Any?>
                assertEquals(
                    false,
                    diag?.get("analyzed"),
                    "Expected analyzed diagnostic on ${kind.id}",
                )
                val plan = diag?.get("explain") as? String
                assertTrue(!plan.isNullOrBlank(), "Expected EXPLAIN diagnostic for ${kind.id}")
            }

            // Cached fixture DB must remain byte-for-byte immutable with zero -wal/-shm sidecars.
            assertArrayEquals(cachedBytesBefore, cachedDb.readBytes())
            assertFalse(File("${cachedDb.path}-wal").exists())
            assertFalse(File("${cachedDb.path}-shm").exists())

            val diaryIdx = run1.caseIds.indexOf(AndroidCaseKind.SEARCH_DIARY_NOTES_LIKE.id)
            @Suppress("UNCHECKED_CAST")
            val diaryExtra = run1.results[diaryIdx]["extra_info"] as Map<String, Any?>
            val diaryCount = diaryExtra["result_count"] as Int
            assertTrue(diaryCount > 0, "Expected diary search matches")

            val inProgIdx = run1.caseIds.indexOf(AndroidCaseKind.HOME_IN_PROGRESS_READER.id)
            @Suppress("UNCHECKED_CAST")
            val inProgExtra = run1.results[inProgIdx]["extra_info"] as Map<String, Any?>
            val inProgCount = inProgExtra["result_count"] as Int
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

    private data class CapturedStdio(val stdout: String, val stderr: String)

    private suspend fun runWithStdio(
        stdinText: String,
        block: suspend () -> Unit,
    ): CapturedStdio {
        val origIn = System.`in`
        val origOut = System.out
        val origErr = System.err
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        System.setIn(ByteArrayInputStream(stdinText.toByteArray(StandardCharsets.UTF_8)))
        System.setOut(PrintStream(outBuf, true, StandardCharsets.UTF_8))
        System.setErr(PrintStream(errBuf, true, StandardCharsets.UTF_8))
        try {
            block()
        } finally {
            System.setIn(origIn)
            System.setOut(origOut)
            System.setErr(origErr)
        }
        return CapturedStdio(
            stdout = outBuf.toString(StandardCharsets.UTF_8),
            stderr = errBuf.toString(StandardCharsets.UTF_8),
        )
    }

    private fun runWithStdioSync(
        stdinText: String,
        block: () -> Unit,
    ): CapturedStdio {
        val origIn = System.`in`
        val origOut = System.out
        val origErr = System.err
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        System.setIn(ByteArrayInputStream(stdinText.toByteArray(StandardCharsets.UTF_8)))
        System.setOut(PrintStream(outBuf, true, StandardCharsets.UTF_8))
        System.setErr(PrintStream(errBuf, true, StandardCharsets.UTF_8))
        try {
            block()
        } finally {
            System.setIn(origIn)
            System.setOut(origOut)
            System.setErr(origErr)
        }
        return CapturedStdio(
            stdout = outBuf.toString(StandardCharsets.UTF_8),
            stderr = errBuf.toString(StandardCharsets.UTF_8),
        )
    }

    private data class SmokePassOutput(
        val caseIds: List<String>,
        val initCases: List<Map<String, Any?>>,
        val results: List<Map<String, Any?>>,
    )

    private suspend fun runSmokePass(
        config: AndroidBenchConfig,
        initCtx: MelSuite.InitCtx,
    ): SmokePassOutput {
        val session = openAndroidBenchSession(config)
        val scratchDir = session.scratchDir
        try {
            val suite = MelSuite()
            registerAndroidCases(initCtx, suite, session)
            val initReply = suite.buildInitReply()
            @Suppress("UNCHECKED_CAST")
            val initCases = initReply["cases"] as List<Map<String, Any?>>
            val timingFd = MelTimingFd(null)
            val results =
                initCases.indices.map { idx ->
                    val id = initCases[idx]["id"] as String
                    suite.executeRun(
                        """{"cmd":"run","idx":$idx,"id":"$id","iters":1,"phase":"smoke"}""",
                        timingFd,
                    )
                }
            return SmokePassOutput(
                caseIds = initCases.map { it["id"] as String },
                initCases = initCases,
                results = results,
            )
        } finally {
            session.close()
            assertFalse(scratchDir.exists(), "Scratch directory was not deleted on close")
        }
    }
}
