@file:Suppress("MagicNumber", "StringLiteralDuplication")

package com.grayvines.roche.playback.smarttube

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.settings.AesGcmSecretKeyTokenCipher
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class SmartTubeControllerTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `pair updates state synchronously and increments pairSuccessCount only on success`() =
        runTest {
            var failPair = true
            val harness =
                createHarness(
                    testName = "pair_sync",
                    scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
                    handler = { req ->
                        if (req.url.contains("/pairing/get_screen")) {
                            if (failPair) {
                                HttpResponse(statusCode = 404, body = "{}")
                            } else {
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        """{"screen":{"screenId":"scr-pair","loungeToken":"tok-pair","name":"Den TV","expiration":9000000000000}}""",
                                )
                            }
                        } else {
                            HttpResponse(statusCode = 200, body = "{}")
                        }
                    },
                )
            try {
                val failed = harness.controller.pair(code = "123456789012")
                assertTrue(failed.isFailure)
                assertEquals(0, harness.controller.state.value.pairSuccessCount)
                assertNull(harness.controller.state.value.connectedDevice)

                failPair = false
                val ok = harness.controller.pair(code = "123456789012", customName = "My TV")
                assertTrue(ok.isSuccess)
                assertEquals(1, harness.controller.state.value.pairSuccessCount)
                assertEquals("My TV", harness.controller.state.value.connectedDevice?.name)
            } finally {
                harness.close()
            }
        }

    @Test
    fun `generation counter discards stale in-flight poll from Video A after casting Video B`() =
        runTest {
            val pollStarted = CompletableDeferred<Unit>()
            val releaseStalePoll = CompletableDeferred<Unit>()
            val pollResponse =
                AtomicReference(
                    bindChunk(
                        """[[0,["c","SID_1","",8]],[1,["S","GS_1"]],[2,["nowPlaying",{"videoId":"aaaaaaaaaaa","currentTime":"95.0","duration":"200.0","state":"1"}]]]"""
                    )
                )
            var blockNextBind = false
            val harness =
                createHarness(
                    testName = "gen_race",
                    scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
                    handler = { req ->
                        if (req.body == "count=0" && blockNextBind) {
                            blockNextBind = false
                            pollStarted.complete(Unit)
                            releaseStalePoll.await()
                            HttpResponse(statusCode = 200, body = pollResponse.get())
                        } else if (req.body == "count=0") {
                            HttpResponse(
                                statusCode = 200,
                                body = bindChunk("""[[0,["c","SID_1","",8]],[1,["S","GS_1"]]]"""),
                            )
                        } else {
                            HttpResponse(statusCode = 200, body = "")
                        }
                    },
                )
            try {
                seedConnectedDevice(harness)
                harness.controller.castVideo(videoRequest(entryId = "e-a", videoId = "aaaaaaaaaaa"))
                blockNextBind = true
                val stalePollJob = async { harness.controller.pollOnce() }
                pollStarted.await()

                val castBJob = async {
                    harness.controller.castVideo(
                        videoRequest(entryId = "e-b", videoId = "bbbbbbbbbbb", title = "Video B")
                    )
                }
                runCurrent()
                releaseStalePoll.complete(Unit)
                stalePollJob.await()
                castBJob.await()

                val playback = harness.controller.state.value.playback
                assertEquals("bbbbbbbbbbb", playback.videoId)
                assertEquals("e-b", playback.entryId)
                assertEquals("Video B", playback.title)
                assertFalse(harness.savedProgress.any { it.first == "e-b" && it.second > 0.4 })
            } finally {
                harness.close()
            }
        }

    @Test
    fun `TV auto-advance flushes Video A progress and clears entryId for Video B`() = runTest {
        val nextBind = AtomicReference(bindChunk("""[[0,["c","SID_1","",8]],[1,["S","GS_1"]]]"""))
        val harness =
            createHarness(
                testName = "auto_advance",
                scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
                handler = { req ->
                    if (req.body == "count=0") {
                        HttpResponse(statusCode = 200, body = nextBind.get())
                    } else {
                        HttpResponse(statusCode = 200, body = "")
                    }
                },
            )
        try {
            seedConnectedDevice(harness)
            harness.controller.castVideo(
                videoRequest(
                    entryId = "entry-a",
                    videoId = "aaaaaaaaaaa",
                    title = "Video A",
                    durationSeconds = 200L,
                    readProgress = 0.25,
                )
            )
            harness.controller.queueVideo(
                url = "https://www.youtube.com/watch?v=bbbbbbbbbbb",
                title = "Queued Video B",
            )

            nextBind.set(
                bindChunk(
                    """[[0,["c","SID_2","",8]],[1,["S","GS_2"]],[2,["nowPlaying",{"videoId":"bbbbbbbbbbb","currentTime":"30.0","duration":"300.0","state":"1"}]]]"""
                )
            )
            harness.controller.pollOnce()

            assertTrue(harness.savedProgress.any { it.first == "entry-a" && it.second >= 0.24 })
            assertFalse(harness.savedProgress.any { it.first == "entry-b" })
            val pb = harness.controller.state.value.playback
            assertEquals("bbbbbbbbbbb", pb.videoId)
            assertNull(pb.entryId)
            assertEquals("Queued Video B", pb.title)
            assertEquals("", pb.channel)
            assertEquals(300.0, pb.durationSec)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `empty nowPlaying resets playback to IDLE and screenDisconnected marks TV offline`() =
        runTest {
            val nextBind =
                AtomicReference(bindChunk("""[[0,["c","SID_1","",8]],[1,["S","GS_1"]]]"""))
            val harness =
                createHarness(
                    testName = "empty_and_disconnect",
                    scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
                    handler = { req ->
                        if (req.body == "count=0") {
                            HttpResponse(statusCode = 200, body = nextBind.get())
                        } else {
                            HttpResponse(statusCode = 200, body = "")
                        }
                    },
                )
            try {
                val device = seedConnectedDevice(harness)
                harness.controller.castVideo(videoRequest(entryId = "e1", videoId = "aaaaaaaaaaa"))
                assertTrue(harness.controller.state.value.isCastingVideo)

                nextBind.set(
                    bindChunk("""[[0,["c","SID_2","",8]],[1,["S","GS_2"]],[2,["nowPlaying",{}]]]""")
                )
                harness.controller.pollOnce()
                assertFalse(harness.controller.state.value.isCastingVideo)
                assertEquals(
                    SmartTubePlayerStatus.IDLE,
                    harness.controller.state.value.playback.status,
                )

                nextBind.set(bindChunk("""[[0,["c","SID_3","",8]],[1,["S","GS_3"]]]"""))
                harness.controller.castVideo(videoRequest(entryId = "e2", videoId = "bbbbbbbbbbb"))
                nextBind.set(
                    bindChunk(
                        """[[0,["c","SID_4","",8]],[1,["S","GS_4"]],[2,["loungeScreenDisconnected",{}]]]"""
                    )
                )
                harness.controller.pollOnce()
                assertFalse(harness.controller.state.value.isCastingVideo)
                assertEquals(
                    false,
                    harness.controller.state.value.availabilityByDeviceId[device.id],
                )
            } finally {
                harness.close()
            }
        }

    @Test
    fun `setAppForeground pauses and resumes polling and three poll failures stop polling`() =
        runTest {
            val pollBindCount = AtomicInteger(0)
            var failPolls = false
            val harness =
                createHarness(
                    testName = "foreground_backoff",
                    scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
                    handler = { req ->
                        if (req.body == "count=0") {
                            val n = pollBindCount.incrementAndGet()
                            if (failPolls) {
                                HttpResponse(statusCode = 500, body = "err")
                            } else {
                                HttpResponse(
                                    statusCode = 200,
                                    body =
                                        bindChunk(
                                            """[[0,["c","SID_$n","",8]],[1,["S","GS_$n"]],[2,["nowPlaying",{"videoId":"aaaaaaaaaaa","currentTime":"10.0","duration":"200.0","state":"1"}]]]"""
                                        ),
                                )
                            }
                        } else {
                            HttpResponse(statusCode = 200, body = "")
                        }
                    },
                )
            try {
                seedConnectedDevice(harness)
                harness.controller.castVideo(videoRequest(entryId = "e1", videoId = "aaaaaaaaaaa"))
                runCurrent()
                val afterCastCount = pollBindCount.get()

                harness.controller.setAppForeground(false)
                advanceTimeBy(15_000L)
                runCurrent()
                assertEquals(afterCastCount, pollBindCount.get())

                harness.controller.setAppForeground(true)
                advanceTimeBy(6_000L)
                runCurrent()
                assertTrue(pollBindCount.get() > afterCastCount)

                failPolls = true
                val beforeFailures = pollBindCount.get()
                advanceTimeBy(30_000L)
                runCurrent()
                val afterBackoff = pollBindCount.get()
                // 3 failed polls (each retries once with token refresh -> fails), then polling
                // stops.
                advanceTimeBy(30_000L)
                runCurrent()
                assertEquals(afterBackoff, pollBindCount.get())
                assertTrue(afterBackoff > beforeFailures)
            } finally {
                harness.close()
            }
        }

    internal suspend fun seedConnectedDevice(harness: ControllerHarness): PairedSmartTubeDevice {
        val device =
            PairedSmartTubeDevice(
                id = "st-scr-1",
                name = "Living Room TV",
                screenId = "scr-1",
                loungeToken = "valid-tok",
                tokenExpiresAtMs = 9_000_000_000_000L,
            )
        harness.store.upsertDevice(device)
        harness.controller.state.first { it.devices.any { d -> d.id == device.id } }
        val connected = harness.controller.connect(device.id)
        assertTrue(connected.isSuccess)
        assertEquals(device.id, harness.controller.state.value.connectedDevice?.id)
        return device
    }

    internal fun videoRequest(
        entryId: String,
        videoId: String,
        title: String = "Video Title",
        durationSeconds: Long = 200L,
        readProgress: Double = 0.0,
    ): SmartTubeVideoRequest =
        SmartTubeVideoRequest(
            entryId = entryId,
            url = "https://www.youtube.com/watch?v=$videoId",
            title = title,
            channel = "Channel",
            durationSeconds = durationSeconds,
            readProgress = readProgress,
        )

    internal fun bindChunk(chunk: String): String = "${chunk.length}\n$chunk"

    internal fun createHarness(
        testName: String,
        scope: CoroutineScope,
        handler: suspend (HttpRequest) -> HttpResponse,
    ): ControllerHarness {
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore =
            PreferenceDataStoreFactory.create(
                scope = dataStoreScope,
                produceFile = { File(tempDir, "$testName.preferences_pb") },
            )
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = SmartTubeDevicesStore(dataStore, AesGcmSecretKeyTokenCipher(key))
        val client =
            SmartTubeLoungeClient(transport = HttpTransport(handler), clockMs = { 10_000L })
        val savedProgress = CopyOnWriteArrayList<Pair<String, Double>>()
        val controller =
            SmartTubeController(
                store = store,
                client = client,
                scope = scope,
                onSaveVideoProgress = { id, progress -> savedProgress.add(id to progress) },
                clockMs = { 10_000L },
            )
        return ControllerHarness(
            store = store,
            controller = controller,
            savedProgress = savedProgress,
            scope = scope,
            dataStoreScope = dataStoreScope,
        )
    }

    internal class ControllerHarness(
        val store: SmartTubeDevicesStore,
        val controller: SmartTubeController,
        val savedProgress: CopyOnWriteArrayList<Pair<String, Double>>,
        private val scope: CoroutineScope,
        private val dataStoreScope: CoroutineScope,
    ) {
        suspend fun close() {
            scope.cancel()
            dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}
