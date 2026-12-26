package com.grayvines.roche.playback.smarttube

import com.grayvines.roche.data.remote.HttpRequest
import com.grayvines.roche.data.remote.HttpResponse
import com.grayvines.roche.data.remote.HttpTransport
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SmartTubeLoungeParserTest {
    @Test
    fun `pairing code normalization strips spaces and hyphens and enforces 9 to 16 ASCII digits`() {
        assertEquals(
            "123456789012",
            SmartTubeLoungeParser.parsePairingCode("123 456 789 012"),
        )
        assertEquals(
            "123456789012",
            SmartTubeLoungeParser.parsePairingCode("123-456-789-012"),
        )
        assertEquals(
            "123456789",
            SmartTubeLoungeParser.parsePairingCode(" 123 456\u00A0789 "),
        )
        assertEquals(
            "1234567890123456",
            SmartTubeLoungeParser.parsePairingCode("1234-5678-9012-3456"),
        )

        assertNull(SmartTubeLoungeParser.parsePairingCode(""))
        assertNull(SmartTubeLoungeParser.parsePairingCode("12345678"))
        assertNull(SmartTubeLoungeParser.parsePairingCode("12345678901234567"))
        assertNull(SmartTubeLoungeParser.parsePairingCode("123-456-78A-012"))
        assertNull(SmartTubeLoungeParser.parsePairingCode("١٢٣٤٥٦٧٨٩٠١٢"))
    }

    @Test
    fun `parseGetScreenResponse extracts screenId, loungeToken, name, and expiration`() {
        val json =
            """{"screen":{"screenId":"scr-abc-123","loungeToken":"tok-secret-xyz","name":"Living Room SmartTube","expiration":1800000000000}}"""

        val parsed = SmartTubeLoungeParser.parseGetScreenResponse(json, nowMs = 1_000L)
        assertNotNull(parsed)
        assertEquals("scr-abc-123", parsed!!.screenId)
        assertEquals("tok-secret-xyz", parsed.loungeToken)
        assertEquals("Living Room SmartTube", parsed.name)
        assertEquals(1_800_000_000_000L, parsed.tokenExpiresAtMs)

        val minimalJson = """{"screen":{"screenId":"scr-2","loungeToken":"tok-2"}}"""
        val fallback = SmartTubeLoungeParser.parseGetScreenResponse(minimalJson, nowMs = 5_000L)
        assertNotNull(fallback)
        assertEquals("Linked TV", fallback!!.name)
        assertTrue(fallback.tokenExpiresAtMs > 5_000L)

        assertNull(
            SmartTubeLoungeParser.parseGetScreenResponse("""{"screen":{"screenId":"only"}}""")
        )
        assertNull(SmartTubeLoungeParser.parseGetScreenResponse("not json"))
    }

    @Test
    fun `parseLoungeTokenBatchResponse extracts refreshed token for expected screen`() {
        val json =
            """{"screens":[{"screenId":"other","loungeToken":"other-tok","expiration":"1700000000000"},{"screenId":"scr-1","loungeToken":"fresh-tok-999","expiration":1900000000000}]}"""

        val refreshed =
            SmartTubeLoungeParser.parseLoungeTokenBatchResponse(
                body = json,
                expectedScreenId = "scr-1",
                nowMs = 1_000L,
            )
        assertNotNull(refreshed)
        assertEquals("scr-1", refreshed!!.screenId)
        assertEquals("fresh-tok-999", refreshed.loungeToken)
        assertEquals(1_900_000_000_000L, refreshed.tokenExpiresAtMs)

        assertNull(
            SmartTubeLoungeParser.parseLoungeTokenBatchResponse(
                body = json,
                expectedScreenId = "missing",
            )
        )
    }

    @Test
    fun `parseAvailabilityResponse distinguishes online from offline screens`() {
        val onlineJson = """{"screens":[{"screenId":"scr-1","status":"online"}]}"""
        val offlineJson = """{"screens":[{"screenId":"scr-1","status":"offline"}]}"""

        assertTrue(SmartTubeLoungeParser.parseAvailabilityResponse(onlineJson, "scr-1"))
        assertFalse(SmartTubeLoungeParser.parseAvailabilityResponse(offlineJson, "scr-1"))
        assertFalse(SmartTubeLoungeParser.parseAvailabilityResponse(onlineJson, "scr-2"))
        assertFalse(SmartTubeLoungeParser.parseAvailabilityResponse("{}", "scr-1"))
    }

    @Test
    fun `parseLoungeBindChunks parses length-prefixed c, S, nowPlaying, onStateChange, and volume events`() {
        val chunk1 = """[[0,["c","SID_ABC_123","",8]],[1,["S","GSESS_XYZ_789"]]]"""
        val chunk2 =
            """[[2,["nowPlaying",{"videoId":"dQw4w9WgXcQ","currentTime":"42.5","duration":"213.0","state":"1"}]],[3,["onVolumeChanged",{"volume":"65","muted":"false"}]]]"""
        val chunk3 =
            """[[4,["onStateChange",{"currentTime":"55.0","duration":"213.0","state":"2"}]]]"""
        val wireBody =
            listOf(chunk1, chunk2, chunk3).joinToString(separator = "\n") { c -> "${c.length}\n$c" }

        val parsed = SmartTubeLoungeParser.parseLoungeBindChunks(wireBody)
        assertEquals("SID_ABC_123", parsed.sid)
        assertEquals("GSESS_XYZ_789", parsed.gSessionId)
        assertEquals("dQw4w9WgXcQ", parsed.videoId)
        assertEquals(55.0, parsed.currentTimeSec)
        assertEquals(213.0, parsed.durationSec)
        assertEquals(SmartTubePlayerStatus.PAUSED, parsed.playerStatus)
        assertEquals(65, parsed.volume)
        assertFalse(parsed.screenDisconnected)

        val disconnectChunk = """[[5,["loungeScreenDisconnected",{}]]]"""
        val disconnected =
            SmartTubeLoungeParser.parseLoungeBindChunks(
                "${disconnectChunk.length}\n$disconnectChunk"
            )
        assertTrue(disconnected.screenDisconnected)

        val clearedChunk = """[[6,["nowPlaying",{}]]]"""
        val cleared =
            SmartTubeLoungeParser.parseLoungeBindChunks("${clearedChunk.length}\n$clearedChunk")
        assertTrue(cleared.playbackCleared)
        assertEquals(SmartTubePlayerStatus.IDLE, cleared.playerStatus)
    }

    @Test
    fun `lounge parsers enforce shared control-char, utf8 framing, and playback bounds guards`() {
        assertNull(
            SmartTubeLoungeParser.parseGetScreenResponse(
                """{"screen":{"screenId":"scr\r\n1","loungeToken":"tok-1"}}"""
            )
        )
        val oversized = "a".repeat(2049)
        assertNull(
            SmartTubeLoungeParser.parseGetScreenResponse(
                """{"screen":{"screenId":"scr-1","loungeToken":"$oversized"}}"""
            )
        )

        val emojiChunk =
            """[[0,["nowPlaying",{"videoId":"dQw4w9WgXcQ","title":"🎵 [日本語] \"🎬\"","currentTime":"18","duration":"120","state":"1"}]]]"""
        val charFramed = "${emojiChunk.codePointCount(0, emojiChunk.length)}\n$emojiChunk\n"
        val parsedEmoji = SmartTubeLoungeParser.parseLoungeBindChunks(charFramed)
        assertEquals("dQw4w9WgXcQ", parsedEmoji.videoId)
        assertEquals(18.0, parsedEmoji.currentTimeSec)
        assertEquals(SmartTubePlayerStatus.PLAYING, parsedEmoji.playerStatus)

        val badChunk =
            """[[0,["c","SID\r\nBAD","",8]],[1,["S","GS\u0000BAD"]],[2,["nowPlaying",{"videoId":"bad id!","currentTime":"-5","duration":"2000000","state":"1"}]]]"""
        val parsedBad = SmartTubeLoungeParser.parseLoungeBindChunks(badChunk)
        assertNull(parsedBad.sid)
        assertNull(parsedBad.gSessionId)
        assertNull(parsedBad.videoId)
        assertEquals(0.0, parsedBad.currentTimeSec)
        assertEquals(1_000_000.0, parsedBad.durationSec)

        // Trailing empty / idle onStateChange after nowPlaying: {} preserves playbackCleared.
        val clearedWire =
            listOf(
                    """[[0,["nowPlaying",{}]]]""",
                    """[[1,["onStateChange",{}]]]""",
                    """[[2,["onStateChange",{"state":"0"}]]]""",
                )
                .joinToString("\n") { "${it.length}\n$it" }
        val clearedState = SmartTubeLoungeParser.parseLoungeBindChunks(clearedWire)
        assertTrue(clearedState.playbackCleared)
        assertEquals(SmartTubePlayerStatus.IDLE, clearedState.playerStatus)
    }

    @Test
    fun `parsed lounge models redact secrets in toString`() {
        val screen =
            requireNotNull(
                SmartTubeLoungeParser.parseGetScreenResponse(
                    """{"screen":{"screenId":"scr-1","loungeToken":"tok-secret-screen","name":"TV"}}""",
                    nowMs = 1_000L,
                )
            )
        val refresh =
            requireNotNull(
                SmartTubeLoungeParser.parseLoungeTokenBatchResponse(
                    """{"screens":[{"screenId":"scr-1","loungeToken":"tok-secret-refresh"}]}""",
                    expectedScreenId = "scr-1",
                    nowMs = 1_000L,
                )
            )
        val bindState =
            SmartTubeLoungeParser.parseLoungeBindChunks(
                """[[0,["c","SID-SECRET-1","",8]],[1,["S","GSID-SECRET-2"]]]"""
            )

        assertFalse(screen.toString().contains("tok-secret-screen"))
        assertTrue(screen.toString().contains("<redacted>"))
        assertFalse(refresh.toString().contains("tok-secret-refresh"))
        assertTrue(refresh.toString().contains("<redacted>"))
        assertFalse(bindState.toString().contains("SID-SECRET-1"))
        assertFalse(bindState.toString().contains("GSID-SECRET-2"))
        assertTrue(bindState.toString().contains("<redacted>"))
    }

    @Test
    fun `PairedSmartTubeDevice toString redacts loungeToken`() {
        val device =
            PairedSmartTubeDevice(
                id = "st-scr-1",
                name = "Bedroom TV",
                screenId = "scr-1",
                loungeToken = "super-secret-lounge-token-12345",
                tokenExpiresAtMs = 999_999L,
            )
        val rendered = device.toString()
        assertFalse(rendered.contains("super-secret-lounge-token-12345"))
        assertTrue(rendered.contains("<redacted>"))
        assertTrue(rendered.contains("Bedroom TV"))
    }

    @Test
    fun `computeResumeStartSeconds resumes only for mid-video progress with valid duration`() {
        assertEquals(0.0, SmartTubeLoungeParser.computeResumeStartSeconds(0.0, 600L))
        assertEquals(0.0, SmartTubeLoungeParser.computeResumeStartSeconds(0.005, 600L))
        assertEquals(0.0, SmartTubeLoungeParser.computeResumeStartSeconds(0.029, 600L))
        assertEquals(18.0, SmartTubeLoungeParser.computeResumeStartSeconds(0.03, 600L), 0.001)
        assertEquals(300.0, SmartTubeLoungeParser.computeResumeStartSeconds(0.5, 600L), 0.001)
        assertEquals(587.4, SmartTubeLoungeParser.computeResumeStartSeconds(0.979, 600L), 0.001)
        assertEquals(0.0, SmartTubeLoungeParser.computeResumeStartSeconds(0.98, 600L))
        assertEquals(0.0, SmartTubeLoungeParser.computeResumeStartSeconds(0.99, 600L))
        assertEquals(0.0, SmartTubeLoungeParser.computeResumeStartSeconds(0.5, null))
        assertEquals(0.0, SmartTubeLoungeParser.computeResumeStartSeconds(0.5, 0L))
    }

    @Test
    fun `parseAvailabilityResponse treats omitted screenId as online and rejects explicit mismatch`() {
        assertTrue(
            SmartTubeLoungeParser.parseAvailabilityResponse(
                body = """{"screens":[{"status":"online"}]}""",
                expectedScreenId = "scr-1",
            )
        )
        assertFalse(
            SmartTubeLoungeParser.parseAvailabilityResponse(
                body = """{"screens":[{"status":"offline"}]}""",
                expectedScreenId = "scr-1",
            )
        )
        assertFalse(
            SmartTubeLoungeParser.parseAvailabilityResponse(
                body = """{"screens":[{"screenId":"scr-other","status":"online"}]}""",
                expectedScreenId = "scr-1",
            )
        )
    }

    @Test
    fun `SmartTubeLoungeClient refreshes token and retries once on HTTP 401`() = runTest {
        val calls = CopyOnWriteArrayList<HttpRequest>()
        var bindCount = 0
        val transport = HttpTransport { req ->
            calls.add(req)
            buildRetryMockResponse(req) {
                bindCount++
                bindCount
            }
        }
        val client = SmartTubeLoungeClient(transport = transport, clockMs = { 10_000L })
        val device =
            PairedSmartTubeDevice(
                id = "st-scr-1",
                name = "TV",
                screenId = "scr-1",
                loungeToken = "stale-tok",
                tokenExpiresAtMs = 9_000_000_000_000L,
            )
        var persistedToken: String? = null
        val result =
            client.bindAndSendCommand(
                device = device,
                command = SmartTubeLoungeClient.CMD_PLAY,
                onTokenRefreshed = { persistedToken = it.loungeToken },
            )
        assertEquals("refreshed-tok", result.device.loungeToken)
        assertEquals("refreshed-tok", persistedToken)
        assertTrue(calls.any { it.url.contains("/pairing/get_lounge_token_batch") })
        assertTrue(calls.last().body.orEmpty().contains("req0__sc=play"))
    }

    private fun buildRetryMockResponse(
        req: HttpRequest,
        nextBindAttempt: () -> Int,
    ): HttpResponse =
        when {
            req.url.contains("/pairing/get_lounge_token_batch") ->
                HttpResponse(
                    statusCode = 200,
                    body =
                        """{"screens":[{"screenId":"scr-1","loungeToken":"refreshed-tok","expiration":9000000000000}]}""",
                )
            req.url.contains("/bc/bind") && req.body == "count=0" ->
                if (nextBindAttempt() == 1) {
                    HttpResponse(statusCode = 401, body = "expired")
                } else {
                    val c = """[[0,["c","SID-NEW","",8]],[1,["S","GS-NEW"]]]"""
                    HttpResponse(statusCode = 200, body = "${c.length}\n$c")
                }
            else -> HttpResponse(statusCode = 200, body = "")
        }
}
