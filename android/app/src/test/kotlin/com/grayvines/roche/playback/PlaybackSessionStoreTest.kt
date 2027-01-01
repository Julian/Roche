package com.grayvines.roche.playback

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PlaybackSessionStoreTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `atomic save and load round-trips all fields without leaving temp files`() = runTest {
        val file = File(tempDir, "playback_session_v1.json")
        val store = FilePlaybackSessionStore(file = file, scope = backgroundScope)
        val expected =
            PersistedPlaybackSession(
                version = PersistedPlaybackSession.CURRENT_VERSION,
                entryId = "ep-roundtrip-1",
                positionMs = 412_345L,
                durationMs = 1_800_000L,
                savedAtEpochMs = 1_750_000_000_000L,
                pausedAtEpochMs = 1_749_999_990_000L,
                wasPlaying = false,
                wasArchivedAtSave = true,
                lastPersistedRoomProgress = 0.229,
            )

        store.scheduleSave(expected)
        store.awaitPendingWrites()

        assertTrue(file.exists())
        val leftoverTemps = tempDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftoverTemps.isEmpty(), "Expected no leftover temp files: $leftoverTemps")
        assertTrue(file.readText().contains("\"version\":1"))

        val reloaded = FilePlaybackSessionStore(file = file, scope = backgroundScope).load()
        assertEquals(expected, reloaded)
    }

    @Test
    fun `load ignores unknown JSON fields and decodes minimal v1 payload`() = runTest {
        val file = File(tempDir, "playback_session_v1.json")
        file.writeText(
            """{"version":1,"entryId":"ep-future-fields","positionMs":95000,"durationMs":600000,"savedAtEpochMs":1750000000000,"futureExperimentalFlag":true,"nestedExtra":{"a":1}}"""
        )
        val store = FilePlaybackSessionStore(file = file, scope = backgroundScope)

        val loaded = store.load()
        assertEquals(
            PersistedPlaybackSession(
                version = 1,
                entryId = "ep-future-fields",
                positionMs = 95_000L,
                durationMs = 600_000L,
                savedAtEpochMs = 1_750_000_000_000L,
                pausedAtEpochMs = null,
                wasPlaying = false,
                wasArchivedAtSave = false,
                lastPersistedRoomProgress = null,
            ),
            loaded,
        )
    }

    @Test
    fun `load catches corrupt or truncated JSON, deletes file, and returns null`() = runTest {
        val file = File(tempDir, "playback_session_v1.json")
        file.writeText("""{"version":1,"entryId":"ep-broken","positionMs":""")
        val store = FilePlaybackSessionStore(file = file, scope = backgroundScope)

        assertNull(store.load())
        assertFalse(file.exists(), "Corrupt session file should be deleted")
    }

    @Test
    fun `load rejects invalid version, blank entryId, negative timings, and out-of-range progress`() =
        runTest {
            val invalidPayloads =
                listOf(
                    """{"version":2,"entryId":"ep-1","positionMs":1000,"durationMs":60000,"savedAtEpochMs":1000}""",
                    """{"version":1,"entryId":"   ","positionMs":1000,"durationMs":60000,"savedAtEpochMs":1000}""",
                    """{"version":1,"entryId":"ep-1","positionMs":-1,"durationMs":60000,"savedAtEpochMs":1000}""",
                    """{"version":1,"entryId":"ep-1","positionMs":1000,"durationMs":-5,"savedAtEpochMs":1000}""",
                    """{"version":1,"entryId":"ep-1","positionMs":1000,"durationMs":60000,"savedAtEpochMs":-1}""",
                    """{"version":1,"entryId":"ep-1","positionMs":1000,"durationMs":60000,"savedAtEpochMs":1000,"pausedAtEpochMs":-50}""",
                    """{"version":1,"entryId":"ep-1","positionMs":1000,"durationMs":60000,"savedAtEpochMs":1000,"lastPersistedRoomProgress":1.5}""",
                )

            invalidPayloads.forEachIndexed { idx, json ->
                val file = File(tempDir, "invalid_$idx.json")
                file.writeText(json)
                val store = FilePlaybackSessionStore(file = file, scope = backgroundScope)
                assertNull(store.load(), "Payload #$idx should be rejected")
                assertFalse(file.exists(), "Invalid session file #$idx should be deleted")
            }
        }

    @Test
    fun `rapid saves coalesce to latest snapshot and clear strictly supersedes prior saves`() =
        runTest {
            val file = File(tempDir, "playback_session_v1.json")
            val store =
                FilePlaybackSessionStore(
                    file = file,
                    scope = backgroundScope,
                    ioDispatcher = Dispatchers.IO,
                )

            for (i in 1..40) {
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "ep-coalesce",
                        positionMs = i * 1_000L,
                        durationMs = 100_000L,
                        savedAtEpochMs = 1_000L + i,
                        wasPlaying = true,
                    )
                )
            }
            store.awaitPendingWrites()
            assertEquals(40_000L, store.load()?.positionMs)

            // Schedule burst of saves followed immediately by clear -> clear must win with no
            // resurrection!
            for (i in 1..25) {
                store.scheduleSave(
                    PersistedPlaybackSession(
                        entryId = "ep-race",
                        positionMs = i * 2_000L,
                        durationMs = 100_000L,
                        savedAtEpochMs = 2_000L + i,
                    )
                )
            }
            store.scheduleClear()
            store.awaitPendingWrites()

            assertFalse(file.exists(), "Clear with higher seq must delete the session file")
            assertNull(store.load())

            // A subsequent save after clear writes cleanly again
            val fresh =
                PersistedPlaybackSession(
                    entryId = "ep-after-clear",
                    positionMs = 5_000L,
                    durationMs = 120_000L,
                    savedAtEpochMs = 9_000L,
                )
            store.scheduleSave(fresh)
            store.awaitPendingWrites()
            assertEquals(fresh, store.load())
        }

    @Test
    fun `load rejects oversized session files exceeding 64KB, deletes file, and returns null`() =
        runTest {
            val file = File(tempDir, "oversized_session.json")
            val padding = "x".repeat(70 * 1024)
            file.writeText(
                """{"version":1,"entryId":"ep-big","positionMs":1000,"durationMs":60000,"savedAtEpochMs":1000,"pad":"$padding"}"""
            )
            assertTrue(file.length() > 64L * 1024L)
            val store = FilePlaybackSessionStore(file = file, scope = backgroundScope)

            assertNull(store.load())
            assertFalse(file.exists(), "Oversized session file should be deleted")
        }

    @Test
    fun `NoOpPlaybackSessionPersistence is a safe no-op`() = runTest {
        NoOpPlaybackSessionPersistence.scheduleSave(
            PersistedPlaybackSession(
                entryId = "ep-noop",
                positionMs = 1_000L,
                durationMs = 10_000L,
                savedAtEpochMs = 1_000L,
            )
        )
        NoOpPlaybackSessionPersistence.scheduleClear()
        assertNull(NoOpPlaybackSessionPersistence.load())
    }
}
