package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmartTubeLoungeClientTest {
    @Test
    fun `fetchNowPlaying uses single count=0 bind with X-YouTube-LoungeId-Token header not query`() =
        runTest {
            val captured = CopyOnWriteArrayList<HttpRequest>()
            val transport = HttpTransport { req ->
                captured.add(req)
                val chunk =
                    """[[0,["c","SID_1","",8]],[1,["S","GS_1"]],[2,["nowPlaying",{"videoId":"dQw4w9WgXcQ","currentTime":"12.0","duration":"200.0","state":"1"}]]]"""
                HttpResponse(statusCode = 200, body = "${chunk.length}\n$chunk")
            }
            val client = SmartTubeLoungeClient(transport = transport, clockMs = { 10_000L })
            val result = client.fetchNowPlaying(sampleDevice(loungeToken = "secret-tok-header"))

            assertEquals(1, captured.size)
            val request = captured.single()
            assertEquals("count=0", request.body)
            assertEquals("secret-tok-header", request.headers["X-YouTube-LoungeId-Token"])
            assertFalse(request.url.contains("secret-tok-header"))
            assertFalse(request.url.contains("loungeIdToken="))
            assertEquals("dQw4w9WgXcQ", result.bindState.videoId)
            assertEquals(12.0, result.bindState.currentTimeSec)
        }

    @Test
    fun `fetchNowPlaying refreshes token and retries once on HTTP 410`() = runTest {
        val calls = CopyOnWriteArrayList<HttpRequest>()
        val bindAttempts = AtomicInteger(0)
        val transport = HttpTransport { req ->
            calls.add(req)
            if (req.url.contains("/pairing/get_lounge_token_batch")) {
                HttpResponse(
                    statusCode = 200,
                    body =
                        """{"screens":[{"screenId":"scr-1","loungeToken":"fresh-tok","expiration":9000000000000}]}""",
                )
            } else if (bindAttempts.incrementAndGet() == 1) {
                HttpResponse(statusCode = 410, body = "gone")
            } else {
                val c =
                    """[[0,["c","SID_2","",8]],[1,["S","GS_2"]],[2,["nowPlaying",{"videoId":"abc12345678","currentTime":"5.0","duration":"100.0","state":"1"}]]]"""
                HttpResponse(statusCode = 200, body = "${c.length}\n$c")
            }
        }
        val client = SmartTubeLoungeClient(transport = transport, clockMs = { 10_000L })
        var refreshedToken: String? = null
        val result =
            client.fetchNowPlaying(
                device = sampleDevice(loungeToken = "expired-tok"),
                onTokenRefreshed = { refreshedToken = it.loungeToken },
            )

        assertEquals("fresh-tok", result.device.loungeToken)
        assertEquals("fresh-tok", refreshedToken)
        assertEquals("abc12345678", result.bindState.videoId)
        assertEquals(3, calls.size)
        assertEquals("fresh-tok", calls.last().headers["X-YouTube-LoungeId-Token"])
    }

    @Test
    fun `per-device mutex serializes concurrent commands for the same screenId`() = runTest {
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val transport = HttpTransport { req ->
            val current = inFlight.incrementAndGet()
            maxConcurrent.accumulateAndGet(current, ::maxOf)
            try {
                delay(25L)
                if (req.body == "count=0") {
                    val c = """[[0,["c","SID_M","",8]],[1,["S","GS_M"]]]"""
                    HttpResponse(statusCode = 200, body = "${c.length}\n$c")
                } else {
                    HttpResponse(statusCode = 200, body = "")
                }
            } finally {
                inFlight.decrementAndGet()
            }
        }
        val client = SmartTubeLoungeClient(transport = transport, clockMs = { 10_000L })
        val device = sampleDevice()

        val jobs =
            listOf(
                async { client.bindAndSendCommand(device, SmartTubeLoungeClient.CMD_PLAY) },
                async { client.fetchNowPlaying(device) },
                async { client.bindAndSendCommand(device, SmartTubeLoungeClient.CMD_PAUSE) },
            )
        jobs.awaitAll()

        assertEquals(1, maxConcurrent.get())
    }

    @Test
    fun `token refresh clears cached bind session so next command rebinds cleanly`() = runTest {
        var nowMs = 10_000L
        val bindCount = AtomicInteger(0)
        val transport = HttpTransport { req ->
            when {
                req.url.contains("/pairing/get_lounge_token_batch") -> {
                    HttpResponse(
                        statusCode = 200,
                        body =
                            """{"screens":[{"screenId":"scr-1","loungeToken":"tok-v2","expiration":9000000000000}]}""",
                    )
                }
                req.url.contains("/pairing/get_screen_availability") -> {
                    HttpResponse(
                        statusCode = 200,
                        body = """{"screens":[{"status":"online"}]}""",
                    )
                }
                req.body == "count=0" -> {
                    val n = bindCount.incrementAndGet()
                    val c = """[[0,["c","SID_$n","",8]],[1,["S","GS_$n"]]]"""
                    HttpResponse(statusCode = 200, body = "${c.length}\n$c")
                }
                else -> {
                    HttpResponse(statusCode = 200, body = "")
                }
            }
        }
        val client = SmartTubeLoungeClient(transport = transport, clockMs = { nowMs })
        val device = sampleDevice(loungeToken = "tok-v1").copy(tokenExpiresAtMs = 500_000L)

        client.bindAndSendCommand(device, SmartTubeLoungeClient.CMD_PLAY)
        assertEquals(1, bindCount.get())

        nowMs = 500_001L
        val (refreshed, online) = client.checkAvailability(device)
        assertTrue(online)
        assertEquals("tok-v2", refreshed.loungeToken)

        client.bindAndSendCommand(refreshed, SmartTubeLoungeClient.CMD_PAUSE)
        assertEquals(2, bindCount.get())
    }

    @Test
    fun `sensitive lounge models redact secrets in toString and sanitizeSmartTubeError hides raw errors`() {
        val screen =
            ParsedLoungeScreen(
                screenId = "scr-secret",
                loungeToken = "tok-super-secret",
                name = "TV",
                tokenExpiresAtMs = 123L,
            )
        val refresh =
            ParsedLoungeTokenRefresh(
                screenId = "scr-secret",
                loungeToken = "tok-refresh-secret",
                tokenExpiresAtMs = 456L,
            )
        val bindState =
            ParsedLoungeBindState(
                sid = "SID_SECRET_999",
                gSessionId = "GSESSION_SECRET_888",
                videoId = "dQw4w9WgXcQ",
            )
        val session =
            LoungeBindSession(
                sid = "SID_SECRET_999",
                gSessionId = "GSESSION_SECRET_888",
            )

        assertFalse(screen.toString().contains("tok-super-secret"))
        assertFalse(refresh.toString().contains("tok-refresh-secret"))
        assertFalse(bindState.toString().contains("SID_SECRET_999"))
        assertFalse(bindState.toString().contains("GSESSION_SECRET_888"))
        assertFalse(session.toString().contains("SID_SECRET_999"))
        assertFalse(session.toString().contains("GSESSION_SECRET_888"))

        val rawError = IOException("HTTP failed for https://youtube.com?loungeIdToken=leak123")
        val sanitized = sanitizeSmartTubeError(rawError, fallback = "Could not reach TV")
        assertEquals("Could not reach TV", sanitized)
        assertFalse(sanitized.contains("leak123"))

        val userErr = SmartTubeUserException("Invalid pairing code")
        assertEquals("Invalid pairing code", sanitizeSmartTubeError(userErr, fallback = "Fallback"))
    }

    @Test
    fun `formatLoungeSeconds matches core lounge formatting and bounds`() {
        assertEquals("0", SmartTubeLoungeClient.formatLoungeSeconds(0.0))
        assertEquals("0", SmartTubeLoungeClient.formatLoungeSeconds(-0.0))
        assertEquals("0", SmartTubeLoungeClient.formatLoungeSeconds(-12.5))
        assertEquals("0", SmartTubeLoungeClient.formatLoungeSeconds(Double.NaN))
        assertEquals("0", SmartTubeLoungeClient.formatLoungeSeconds(Double.POSITIVE_INFINITY))
        assertEquals("0", SmartTubeLoungeClient.formatLoungeSeconds(Double.NEGATIVE_INFINITY))
        assertEquals("0", SmartTubeLoungeClient.formatLoungeSeconds(0.001))
        assertEquals("1.1", SmartTubeLoungeClient.formatLoungeSeconds(1.10))
        assertEquals("42", SmartTubeLoungeClient.formatLoungeSeconds(42.0))
        assertEquals("42", SmartTubeLoungeClient.formatLoungeSeconds(42.0000001))
        assertEquals("12.5", SmartTubeLoungeClient.formatLoungeSeconds(12.5))
        assertEquals("12.25", SmartTubeLoungeClient.formatLoungeSeconds(12.25))
        assertEquals("13", SmartTubeLoungeClient.formatLoungeSeconds(12.999))
        assertEquals("1000000", SmartTubeLoungeClient.formatLoungeSeconds(2_000_000.0))

        val playlist = SmartTubeLoungeClient.setPlaylistParams("dQw4w9WgXcQ", 42.0)
        assertEquals("dQw4w9WgXcQ", playlist["videoId"])
        assertEquals("dQw4w9WgXcQ", playlist["videoIds"])
        assertEquals("42", playlist["currentTime"])
        assertEquals("0", playlist["currentIndex"])
        assertEquals("Living Room", sanitizeCustomTvName("Living\u0000 Room\n"))
        assertEquals(120, sanitizeCustomTvName("a".repeat(200))?.length)
    }

    @Test
    fun `bindAndSendCommand encodes videoId and videoIds with t=1 and no AID=0`() = runTest {
        val captured = CopyOnWriteArrayList<HttpRequest>()
        val transport = HttpTransport { req ->
            captured.add(req)
            if (req.body == "count=0") {
                val c = """[[0,["c","SID_P","",8]],[1,["S","GS_P"]]]"""
                HttpResponse(statusCode = 200, body = "${c.length}\n$c")
            } else {
                HttpResponse(statusCode = 200, body = "")
            }
        }
        val client = SmartTubeLoungeClient(transport = transport, clockMs = { 10_000L })
        client.bindAndSendCommand(
            device = sampleDevice(),
            command = SmartTubeLoungeClient.CMD_SET_PLAYLIST,
            params = SmartTubeLoungeClient.setPlaylistParams("dQw4w9WgXcQ", 30.0),
        )

        assertEquals(2, captured.size)
        val bindReq = captured[0]
        assertTrue(bindReq.url.contains("t=1"))
        assertTrue(bindReq.url.contains("ui=1"))
        val cmdReq = captured[1]
        assertTrue(cmdReq.url.contains("t=1"))
        assertFalse(cmdReq.url.contains("AID="))
        assertTrue(cmdReq.body?.contains("req0_videoId=dQw4w9WgXcQ") == true)
        assertTrue(cmdReq.body?.contains("req0_videoIds=dQw4w9WgXcQ") == true)
        assertTrue(cmdReq.body?.contains("req0_currentTime=30") == true)
    }

    @Test
    fun `loungeScreenDisconnected on initial bind fails fast without sending command or refreshing token`() =
        runTest {
            val captured = CopyOnWriteArrayList<HttpRequest>()
            val transport = HttpTransport { req ->
                captured.add(req)
                val c =
                    """[[0,["c","SID_D","",8]],[1,["S","GS_D"]],[2,["loungeScreenDisconnected",{}]]]"""
                HttpResponse(statusCode = 200, body = "${c.length}\n$c")
            }
            val client = SmartTubeLoungeClient(transport = transport, clockMs = { 10_000L })
            val err = runCatching {
                client.bindAndSendCommand(
                    device = sampleDevice(),
                    command = SmartTubeLoungeClient.CMD_SET_PLAYLIST,
                    params = SmartTubeLoungeClient.setPlaylistParams("dQw4w9WgXcQ", 0.0),
                )
            }
                .exceptionOrNull()
            assertTrue(err is SmartTubeScreenDisconnectedException)
            assertEquals(1, captured.size)

            val pollResult = client.fetchNowPlaying(sampleDevice())
            assertTrue(pollResult.bindState.screenDisconnected)
            assertEquals(2, captured.size)
        }

    @Test
    fun `transient transport failure does not advance ofs or RID on cached session`() = runTest {
        val captured = CopyOnWriteArrayList<HttpRequest>()
        val cmdAttempts = AtomicInteger(0)
        val transport = HttpTransport { req ->
            captured.add(req)
            if (req.body == "count=0") {
                val c = """[[0,["c","SID_OFS","",8]],[1,["S","GS_OFS"]]]"""
                HttpResponse(statusCode = 200, body = "${c.length}\n$c")
            } else if (cmdAttempts.incrementAndGet() == 1) {
                throw IOException("transient timeout")
            } else {
                HttpResponse(statusCode = 200, body = "")
            }
        }
        val client = SmartTubeLoungeClient(transport = transport, clockMs = { 10_000L })
        val device = sampleDevice()

        val firstErr = runCatching {
            client.bindAndSendCommand(device, SmartTubeLoungeClient.CMD_PAUSE)
        }
            .exceptionOrNull()
        assertTrue(firstErr is IOException)

        client.bindAndSendCommand(device, SmartTubeLoungeClient.CMD_PAUSE)
        val failedCmd = captured[1]
        val retryCmd = captured[2]
        assertTrue(failedCmd.body?.contains("ofs=0") == true)
        assertTrue(retryCmd.body?.contains("ofs=0") == true)
    }

    @Test
    fun `checkAvailability refreshes expired token on HTTP 401 and succeeds without screenId`() =
        runTest {
            val attempts = AtomicInteger(0)
            val transport = HttpTransport { req ->
                when {
                    req.url.contains("/pairing/get_lounge_token_batch") ->
                        HttpResponse(
                            statusCode = 200,
                            body =
                                """{"screens":[{"screenId":"scr-1","loungeToken":"fresh-avail","expiration":9000000000000}]}""",
                        )
                    attempts.incrementAndGet() == 1 -> HttpResponse(statusCode = 401, body = "")
                    else ->
                        HttpResponse(
                            statusCode = 200,
                            body = """{"screens":[{"status":"online"}]}""",
                        )
                }
            }
            val client = SmartTubeLoungeClient(transport = transport, clockMs = { 10_000L })
            var savedToken: String? = null
            val (updated, online) =
                client.checkAvailability(
                    device = sampleDevice(loungeToken = "expired"),
                    onTokenRefreshed = { savedToken = it.loungeToken },
                )
            assertTrue(online)
            assertEquals("fresh-avail", updated.loungeToken)
            assertEquals("fresh-avail", savedToken)
        }

    internal fun sampleDevice(loungeToken: String = "valid-tok"): PairedSmartTubeDevice =
        PairedSmartTubeDevice(
            id = "st-scr-1",
            name = "Living Room TV",
            screenId = "scr-1",
            loungeToken = loungeToken,
            tokenExpiresAtMs = 9_000_000_000_000L,
        )
}
