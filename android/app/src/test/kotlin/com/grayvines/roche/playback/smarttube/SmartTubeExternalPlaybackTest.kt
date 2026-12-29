package com.grayvines.roche.playback.smarttube

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import com.grayvines.roche.data.settings.AesGcmSecretKeyTokenCipher
import com.grayvines.roche.ui.player.CastFeatureController
import com.grayvines.roche.ui.player.VideoLaunchEffect
import com.grayvines.roche.ui.shell.MainAction
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class SmartTubeExternalPlaybackTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `metadata resolver prefers local library, falls back to cached oEmbed, and negative-caches 404`() =
        runTest {
            val httpCalls = AtomicInteger(0)
            var nowMs = 1_000L
            val resolver =
                DefaultSmartTubeVideoMetadataResolver(
                    transport =
                        HttpTransport { req ->
                            httpCalls.incrementAndGet()
                            when {
                                req.url.contains("extVid12345") ->
                                    HttpResponse(
                                        200,
                                        """{"title":"External TV Show","author_name":"TV Creator"}""",
                                    )
                                req.url.contains("missingVid9") -> HttpResponse(404, "Not Found")
                                else -> HttpResponse(500, "Error")
                            }
                        },
                    localLookup = { videoId ->
                        if (videoId == "dQw4w9WgXcQ") {
                            ResolvedSmartTubeVideoMeta(
                                entryId = "entry-local",
                                title = "Library Video",
                                channel = "Library Channel",
                            )
                        } else {
                            null
                        }
                    },
                    clockMs = { nowMs },
                )

            // Local hit skips oEmbed completely
            val local = resolver.resolve("dQw4w9WgXcQ")
            assertEquals("entry-local", local?.entryId)
            assertEquals("Library Video", local?.title)
            assertEquals("Library Channel", local?.channel)
            assertEquals(0, httpCalls.get())

            // External video calls oEmbed once and caches hit
            val ext1 = resolver.resolve("extVid12345")
            assertNull(ext1?.entryId)
            assertEquals("External TV Show", ext1?.title)
            assertEquals("TV Creator", ext1?.channel)
            assertEquals(1, httpCalls.get())

            val ext2 = resolver.resolve("extVid12345")
            assertEquals("External TV Show", ext2?.title)
            assertEquals(1, httpCalls.get())

            // 404 is negative-cached so repeated polls do not hammer oEmbed
            assertNull(resolver.resolve("missingVid9"))
            assertNull(resolver.resolve("missingVid9"))
            assertEquals(2, httpCalls.get())

            // After authoritative 15m TTL expiry, negative cache refreshes
            nowMs += 16L * 60L * 1_000L
            assertNull(resolver.resolve("missingVid9"))
            assertEquals(3, httpCalls.get())
        }

    @Test
    fun `metadata resolver backfills partial local channel, serves stale while offline or 5xx, and retries after short backoff`() =
        runTest {
            val httpCalls = AtomicInteger(0)
            var nowMs = 1_000L
            var offline = false
            var return500 = false
            val resolver =
                DefaultSmartTubeVideoMetadataResolver(
                    transport =
                        HttpTransport { req ->
                            httpCalls.incrementAndGet()
                            when {
                                return500 -> HttpResponse(500, "Server Error")
                                req.url.contains("partVid1234") ->
                                    HttpResponse(
                                        200,
                                        """{"title":"Ignored Oembed Title","author_name":"Backfilled Channel"}""",
                                    )
                                req.url.contains("staleVid123") ->
                                    HttpResponse(
                                        200,
                                        """{"title":"Cached Stale Title","author_name":"Stale Author"}""",
                                    )
                                else -> HttpResponse(404, "Not Found")
                            }
                        },
                    localLookup = { videoId ->
                        if (videoId == "partVid1234") {
                            ResolvedSmartTubeVideoMeta(
                                entryId = "entry-partial",
                                title = "Saved Local Title",
                                channel = "",
                            )
                        } else {
                            null
                        }
                    },
                    clockMs = { nowMs },
                    isOffline = { offline },
                )

            // Partial local hit keeps local entryId/title and backfills channel from oEmbed
            val partial = resolver.resolve("partVid1234")
            assertEquals("entry-partial", partial?.entryId)
            assertEquals("Saved Local Title", partial?.title)
            assertEquals("Backfilled Channel", partial?.channel)
            assertEquals(1, httpCalls.get())

            // Cache a positive external entry, then advance past 1h fresh TTL (within 24h stale
            // TTL)
            val fresh = resolver.resolve("staleVid123")
            assertEquals("Cached Stale Title", fresh?.title)
            assertEquals(2, httpCalls.get())

            nowMs += 2L * 60L * 60L * 1_000L
            // Offline mode serves stale entry without issuing any HTTP call
            offline = true
            assertEquals("Cached Stale Title", resolver.resolve("staleVid123")?.title)
            assertEquals(2, httpCalls.get())

            // Back online with transient 500: falls back to stale positive entry and backs off 30s
            offline = false
            return500 = true
            assertEquals("Cached Stale Title", resolver.resolve("staleVid123")?.title)
            assertEquals(3, httpCalls.get())
            assertEquals("Cached Stale Title", resolver.resolve("staleVid123")?.title)
            assertEquals(3, httpCalls.get())

            // After 31s backoff, retries and refreshes cleanly
            nowMs += 31_000L
            return500 = false
            assertEquals("Cached Stale Title", resolver.resolve("staleVid123")?.title)
            assertEquals(4, httpCalls.get())
        }

    @Test
    fun `connect discovers external playback and CastFeatureController prompts conflict instead of hijacking`() =
        runTest {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ctrlScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val setPlaylistCalls = AtomicInteger(0)
            val nowPlayingChunk =
                AtomicReference(
                    """[[0,["c","SID_1","",8]],[1,["S","GS_1"]],[2,["nowPlaying",{"videoId":"extVid12345","currentTime":"90.0","duration":"300.0","state":"1"}]]]"""
                )
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val store =
                SmartTubeDevicesStore(
                    PreferenceDataStoreFactory.create(scope = dataStoreScope) {
                        File(tempDir, "ext_discovery.preferences_pb")
                    },
                    AesGcmSecretKeyTokenCipher(key),
                )
            val client =
                SmartTubeLoungeClient(
                    transport =
                        HttpTransport { req ->
                            when {
                                req.url.contains("get_screen_availability") ->
                                    HttpResponse(200, """{"screens":[{"status":"online"}]}""")
                                req.body == "count=0" ->
                                    HttpResponse(200, frameBindChunk(nowPlayingChunk.get()))
                                req.body?.contains("setPlaylist") == true ->
                                    recordSetPlaylistResponse(setPlaylistCalls)
                                else -> HttpResponse(200, "")
                            }
                        },
                    clockMs = { 10_000L },
                )
            val controller =
                SmartTubeController(
                    scope = ctrlScope,
                    store = store,
                    client = client,
                    clockMs = { 10_000L },
                    metadataResolver = { videoId ->
                        if (videoId == "extVid12345") {
                            ResolvedSmartTubeVideoMeta(
                                entryId = null,
                                title = "Someone Else's Show",
                                channel = "Other Channel",
                            )
                        } else {
                            null
                        }
                    },
                )
            try {
                val dev =
                    PairedSmartTubeDevice(
                        "st-1",
                        "Living Room TV",
                        "scr-1",
                        "tok",
                        9_000_000_000_000L,
                    )
                store.upsertDevice(dev)
                controller.state.first { it.devices.any { d -> d.id == dev.id } }

                assertTrue(controller.connect(dev.id).isSuccess)
                runCurrent()

                val pb = controller.state.value.playback
                assertTrue(pb.isActive)
                assertTrue(pb.isExternal)
                assertEquals("extVid12345", pb.videoId)
                assertEquals("Someone Else's Show", pb.title)
                assertEquals("Other Channel", pb.channel)

                var openedConflict: Triple<String, SmartTubePlaybackState, SmartTubeVideoRequest>? =
                    null
                var openedRemoteCount = 0
                val messages = mutableListOf<String>()
                val feature =
                    CastFeatureController(
                        castSessionManager = null,
                        smartTubeController = controller,
                        showStatusMessage = messages::add,
                        onOpenSmartTubeConflict = { name, current, req ->
                            openedConflict = Triple(name, current, req)
                        },
                        onOpenSmartTubeRemote = { openedRemoteCount++ },
                    )

                // Tapping a different video must open conflict sheet instead of sending setPlaylist
                feature.execute(
                    MainAction.OpenVideo(
                        entryId = "entry-new",
                        url = "https://www.youtube.com/watch?v=newVid98765",
                        title = "My New Talk",
                    )
                )
                assertEquals(0, setPlaylistCalls.get())
                assertNotNull(openedConflict)
                assertEquals("Living Room TV", openedConflict?.first)
                assertEquals("Someone Else's Show", openedConflict?.second?.title)
                assertEquals("My New Talk", openedConflict?.third?.title)

                // Tapping the same video opens remote without restarting
                feature.execute(
                    MainAction.OpenVideo(
                        entryId = null,
                        url = "https://www.youtube.com/watch?v=extVid12345",
                        title = "Someone Else's Show",
                    )
                )
                assertEquals(0, setPlaylistCalls.get())
                assertEquals(1, openedRemoteCount)

                // Choosing "Open on phone" launches local URL without touching TV
                feature.execute(
                    MainAction.OpenVideoLocally("https://www.youtube.com/watch?v=newVid98765")
                )
                assertEquals(0, setPlaylistCalls.get())
                val effect = feature.videoLaunchEffects.first()
                assertEquals(
                    VideoLaunchEffect.OpenExternalUrl(
                        "https://www.youtube.com/watch?v=newVid98765"
                    ),
                    effect,
                )

                // Explicitly confirming replacement sends setPlaylist and marks origin ROCHE
                feature.execute(
                    MainAction.ConfirmReplaceSmartTubeVideo(
                        SmartTubeVideoRequest(
                            entryId = "entry-new",
                            url = "https://www.youtube.com/watch?v=newVid98765",
                            title = "My New Talk",
                        )
                    )
                )
                assertEquals(1, setPlaylistCalls.get())
                assertEquals("newVid98765", controller.state.value.playback.videoId)
                assertFalse(controller.state.value.playback.isExternal)
            } finally {
                ctrlScope.cancel()
                dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    @Test
    fun `external playback never regresses saved progress, failed stop rolls back, and refreshAvailability probes unconnected TVs`() =
        runTest {
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val ctrlScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val savedProgressCalls = mutableListOf<Pair<String, Double>>()
            var failStop = true
            val tv1Chunk =
                """[[0,["c","SID_1","",8]],[1,["S","GS_1"]],[2,["nowPlaying",{"videoId":"extLibVid01","currentTime":"10.0","duration":"200.0","state":"1"}]]]"""
            val tv2Chunk =
                """[[0,["c","SID_2","",8]],[1,["S","GS_2"]],[2,["nowPlaying",{"videoId":"bedroomVid1","currentTime":"45.0","duration":"300.0","state":"2"}]]]"""
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val store =
                SmartTubeDevicesStore(
                    PreferenceDataStoreFactory.create(scope = dataStoreScope) {
                        File(tempDir, "ext_progress_rollback.preferences_pb")
                    },
                    AesGcmSecretKeyTokenCipher(key),
                )
            val client =
                SmartTubeLoungeClient(
                    transport =
                        HttpTransport { req ->
                            when {
                                req.url.contains("get_screen_availability") ->
                                    HttpResponse(200, """{"screens":[{"status":"online"}]}""")
                                req.body?.contains("stopVideo") == true && failStop ->
                                    HttpResponse(500, "TV busy")
                                req.body == "count=0" &&
                                    req.headers["X-YouTube-LoungeId-Token"] == "tok-2" ->
                                    HttpResponse(200, frameBindChunk(tv2Chunk))
                                req.body == "count=0" -> HttpResponse(200, frameBindChunk(tv1Chunk))
                                else -> HttpResponse(200, "")
                            }
                        },
                    clockMs = { 10_000L },
                )
            val controller =
                SmartTubeController(
                    scope = ctrlScope,
                    store = store,
                    client = client,
                    onSaveVideoProgress = { entryId, progress ->
                        savedProgressCalls.add(entryId to progress)
                    },
                    clockMs = { 10_000L },
                    metadataResolver = { videoId ->
                        when (videoId) {
                            "extLibVid01" ->
                                ResolvedSmartTubeVideoMeta(
                                    entryId = "entry-lib",
                                    title = "Library Documentary",
                                    channel = "Doc Channel",
                                )
                            "bedroomVid1" ->
                                ResolvedSmartTubeVideoMeta(
                                    entryId = null,
                                    title = "Bedroom Show",
                                    channel = "Late Night",
                                )
                            else -> null
                        }
                    },
                )
            try {
                val tv1 =
                    PairedSmartTubeDevice(
                        "st-1",
                        "Living Room",
                        "scr-1",
                        "tok-1",
                        9_000_000_000_000L,
                    )
                val tv2 =
                    PairedSmartTubeDevice("st-2", "Bedroom", "scr-2", "tok-2", 9_000_000_000_000L)
                store.upsertDevice(tv1)
                store.upsertDevice(tv2)
                controller.state.first { it.devices.size == 2 }

                assertTrue(controller.connect(tv1.id).isSuccess)
                runCurrent()
                assertEquals("Library Documentary", controller.state.value.playback.title)
                assertTrue(controller.state.value.playback.isExternal)

                // Refresh availability discovers what unconnected Bedroom TV is playing too!
                controller.refreshAvailability()
                runCurrent()
                val bedroomPb = controller.state.value.playbackByDeviceId[tv2.id]
                assertNotNull(bedroomPb)
                assertEquals("Bedroom Show", bedroomPb?.title)

                // Failed stop rolls back playback so user can retry; external playback never saves
                // progress
                assertTrue(controller.stop().isFailure)
                assertTrue(controller.state.value.playback.isActive)
                assertEquals("extLibVid01", controller.state.value.playback.videoId)
                assertTrue(savedProgressCalls.isEmpty())

                // Disconnect also never writes external playback progress
                controller.disconnect()
                assertTrue(savedProgressCalls.isEmpty())
            } finally {
                ctrlScope.cancel()
                dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }

    private fun frameBindChunk(chunk: String): String = "${chunk.length}\n$chunk"

    private fun recordSetPlaylistResponse(counter: AtomicInteger): HttpResponse {
        counter.incrementAndGet()
        return HttpResponse(200, "")
    }
}
