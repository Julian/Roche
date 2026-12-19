package com.grayvines.roche.data.remote

import com.grayvines.roche.data.sync.CachedVpnTunnelProbe
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StrictGzipAndCapabilityTokenTest {
    @Test
    fun `PreValidatedServerHop is owner-bound and single-use against cross-transport and post-VPN replay`() =
        runTest {
            val vpnAChecks = AtomicInteger(0)
            val vpnAActive = AtomicBoolean(true)
            val vpnBActive = AtomicBoolean(false)
            val okJson = """{"server_peer_id":"srv-cap","sync_seq":1}"""
            val serverClient =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "application/json")
                            .body(okJson.toResponseBody())
                            .build()
                    }
                    .build()
            val transportA =
                ServerOkHttpTransport(
                    vpnCheck =
                        VpnTransportCheck {
                            vpnAChecks.incrementAndGet()
                            vpnAActive.get()
                        },
                    serverClient = serverClient,
                )
            val transportB =
                ServerOkHttpTransport(
                    vpnCheck = VpnTransportCheck { vpnBActive.get() },
                    serverClient = serverClient,
                )
            val tailnetUrl = "https://100.64.0.10/api/v1/sync/peer"
            try {
                val hopFromA = transportA.validateServerEndpoint(tailnetUrl)
                val checksAfterValidate = vpnAChecks.get()

                // 1. Passing Transport A's hop to Transport B forces live validation on B (fails
                //    because B's VPN is off) and does NOT consume the token for A.
                val crossTransportErr = runCatching {
                    transportB.executeStreamingJson(
                        request = HttpRequest("GET", tailnetUrl),
                        preValidatedFirstHop = hopFromA,
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                }
                    .exceptionOrNull()
                assertTrue(crossTransportErr is IOException)

                // 2. First use on owning Transport A succeeds without re-running VPN check.
                val firstOutcome =
                    transportA.executeStreamingJson(
                        request = HttpRequest("GET", tailnetUrl),
                        preValidatedFirstHop = hopFromA,
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                assertEquals("srv-cap", firstOutcome.parsedBody?.serverPeerId)
                assertEquals(checksAfterValidate, vpnAChecks.get())

                // 3. After VPN drops, replaying the SAME hop on Transport A must force live
                //    re-validation and fail closed.
                vpnAActive.set(false)
                val replayErr = runCatching {
                    transportA.executeStreamingJson(
                        request = HttpRequest("GET", tailnetUrl),
                        preValidatedFirstHop = hopFromA,
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                }
                    .exceptionOrNull()
                assertTrue(replayErr is IOException)
                assertTrue(vpnAChecks.get() > checksAfterValidate)
            } finally {
                transportA.close()
                transportB.close()
                shutdownOkHttpClient(serverClient)
            }
        }

    @Test
    fun `executeStreamingJson fails closed on cross-origin 307 redirect when gzip-only body has no uncompressed streamer`() =
        runTest {
            val publicHits = AtomicInteger(0)
            val mockServer =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(307)
                            .message("Temporary Redirect")
                            .header("Location", "https://public.example.com/sync-final")
                            .body(ByteArray(0).toResponseBody())
                            .build()
                    }
                    .build()
            val mockPublic =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        publicHits.incrementAndGet()
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("""{"server_peer_id":"bad","sync_seq":1}""".toResponseBody())
                            .build()
                    }
                    .build()
            val transport =
                ServerOkHttpTransport(
                    vpnCheck = VpnTransportCheck { true },
                    serverClient = mockServer,
                    publicClient = mockPublic,
                    allowCleartextLoopback = true,
                    publicHopClientBuilder = { base -> checkNotNull(base) },
                )
            try {
                val gzippedOnly =
                    encodeJsonWithGzipThreshold(thresholdBytes = 1) { out ->
                        out.write("""{"peer_id":"p1"}""".toByteArray())
                    }
                assertTrue(gzippedOnly.isGzipped)

                val err = runCatching {
                    transport.executeStreamingJson(
                        request =
                            HttpRequest(
                                method = "POST",
                                url = "http://127.0.0.1:8080/cross-307",
                                compressBodyGzip = true,
                            ),
                        preparedBody = gzippedOnly,
                        streamUncompressedBody = null,
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                }
                    .exceptionOrNull()
                assertTrue(err is IOException, "Expected IOException, got $err")
                assertTrue(err?.message.orEmpty().contains("gzip-only", ignoreCase = true))
                assertEquals(0, publicHits.get())
            } finally {
                transport.close()
                shutdownOkHttpClient(mockServer)
                shutdownOkHttpClient(mockPublic)
            }
        }

    @Test
    fun `StrictGzipInputStream handles exact DEFLATE-boundary chunk splits and rejects truncated trailers`() {
        val part1 = """{"part":1,"payload":"exact-deflate-boundary"}""".toByteArray()
        val part2 = """{"part":2,"payload":"second-member-boundary"}""".toByteArray()
        val (hd1, tr1) = buildSplitGzipMember(part1)
        val (hd2, tr2) = buildSplitGzipMember(part2)

        // Single member split right between DEFLATE end and 8-byte trailer
        val decodedSingle =
            StrictGzipInputStream(BoundaryChunkInputStream(listOf(hd1, tr1)), bufferSize = 64).use {
                it.readBytes()
            }
        assertArrayEquals(part1, decodedSingle)

        // Multi-member split right on every DEFLATE/trailer boundary
        val decodedMulti =
            StrictGzipInputStream(
                    BoundaryChunkInputStream(listOf(hd1, tr1, hd2, tr2)),
                    bufferSize = 64,
                )
                .use { it.readBytes() }
        assertArrayEquals(part1 + part2, decodedMulti)

        // Missing trailer (0 bytes after DEFLATE end) reports unexpected EOF in trailer
        val missingTrailerErr = runCatching {
            StrictGzipInputStream(BoundaryChunkInputStream(listOf(hd1)), bufferSize = 64).use {
                it.readBytes()
            }
        }
            .exceptionOrNull()
        assertTrue(missingTrailerErr is IOException)
        assertTrue(missingTrailerErr?.message.orEmpty().contains("unexpected EOF"))

        // Truncated 4-byte trailer after DEFLATE end also reports unexpected EOF
        val shortTrailerErr = runCatching {
            StrictGzipInputStream(
                    BoundaryChunkInputStream(listOf(hd1, tr1.copyOf(4))),
                    bufferSize = 64,
                )
                .use { it.readBytes() }
        }
            .exceptionOrNull()
        assertTrue(shortTrailerErr is IOException)
        assertTrue(shortTrailerErr?.message.orEmpty().contains("unexpected EOF"))
    }

    @Test
    fun `StrictGzipInputStream rejects corrupt trailer CRC32 ISIZE header FHCRC and reserved flag bits`() {
        val payload = """{"server_peer_id":"srv-neg","sync_seq":42}""".toByteArray()
        val (hd, tr) = buildSplitGzipMember(payload)

        // Corrupt CRC32
        val badCrcTrailer = tr.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        val crcErr = runCatching {
            StrictGzipInputStream(BoundaryChunkInputStream(listOf(hd, badCrcTrailer))).use {
                it.readBytes()
            }
        }
            .exceptionOrNull()
        assertTrue(crcErr is IOException)
        assertTrue(crcErr?.message.orEmpty().contains("CRC32"))

        // Corrupt ISIZE
        val badIsizeTrailer = tr.copyOf().apply { this[4] = (this[4].toInt() xor 0xFF).toByte() }
        val isizeErr = runCatching {
            StrictGzipInputStream(BoundaryChunkInputStream(listOf(hd, badIsizeTrailer))).use {
                it.readBytes()
            }
        }
            .exceptionOrNull()
        assertTrue(isizeErr is IOException)
        assertTrue(isizeErr?.message.orEmpty().contains("ISIZE"))

        // Corrupt FHCRC (2 bytes right after 10-byte base header)
        val (hcrcHd, hcrcTr) = buildSplitGzipMember(payload, includeHcrc = true)
        val validHcrcDecoded =
            StrictGzipInputStream(BoundaryChunkInputStream(listOf(hcrcHd, hcrcTr))).use {
                it.readBytes()
            }
        assertArrayEquals(payload, validHcrcDecoded)

        val badHcrcHd = hcrcHd.copyOf().apply { this[10] = (this[10].toInt() xor 0xFF).toByte() }
        val hcrcErr = runCatching {
            StrictGzipInputStream(BoundaryChunkInputStream(listOf(badHcrcHd, hcrcTr))).use {
                it.readBytes()
            }
        }
            .exceptionOrNull()
        assertTrue(hcrcErr is IOException)
        assertTrue(hcrcErr?.message.orEmpty().contains("header CRC16"))

        // Reserved flag bits (0x20, 0x40, 0x80)
        for (reservedBit in listOf(0x20, 0x40, 0x80)) {
            val (resHd, resTr) = buildSplitGzipMember(payload, extraFlags = reservedBit)
            val resErr = runCatching {
                StrictGzipInputStream(BoundaryChunkInputStream(listOf(resHd, resTr))).use {
                    it.readBytes()
                }
            }
                .exceptionOrNull()
            assertTrue(
                resErr is IOException,
                "Expected IOException for flag 0x${reservedBit.toString(16)}",
            )
            assertTrue(resErr?.message.orEmpty().contains("reserved header flag bits"))
        }
    }

    @Test
    fun `CachedVpnTunnelProbe CAS prevents slower older probe from overwriting fresher snapshot`() {
        val nowMs = AtomicLong(100L)
        val slowProbeEntered = CountDownLatch(1)
        val releaseSlowProbe = CountDownLatch(1)
        val probeCalls = AtomicInteger(0)
        val probe =
            CachedVpnTunnelProbe(
                probeTunnel = {
                    val call = probeCalls.incrementAndGet()
                    if (call == 1) {
                        slowProbeEntered.countDown()
                        assertTrue(releaseSlowProbe.await(5, TimeUnit.SECONDS))
                        true
                    } else {
                        false
                    }
                },
                monotonicClockMs = nowMs::get,
                ttlMs = 5_000L,
            )

        val slowResult = AtomicBoolean(false)
        val slowThread = Thread { slowResult.set(probe.isActive()) }.apply { start() }
        assertTrue(slowProbeEntered.await(5, TimeUnit.SECONDS))

        // Fresher probe at t=150 completes first with active=false
        nowMs.set(150L)
        assertFalse(probe.isActive())

        // Release slower older probe (capturedAtMs=100, active=true); CAS must NOT overwrite t=150
        releaseSlowProbe.countDown()
        slowThread.join(5_000L)
        assertTrue(slowResult.get())

        nowMs.set(200L)
        assertFalse(probe.isActive())
        assertEquals(2, probeCalls.get())
    }
}

private class BoundaryChunkInputStream(private val chunks: List<ByteArray>) : InputStream() {
    private var chunkIndex = 0
    private var chunkOffset = 0

    override fun available(): Int = 0

    override fun read(): Int {
        val single = ByteArray(1)
        val count = read(single, 0, 1)
        return if (count == -1) -1 else single[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        while (chunkIndex < chunks.size && chunkOffset >= chunks[chunkIndex].size) {
            chunkIndex++
            chunkOffset = 0
        }
        if (chunkIndex >= chunks.size) return -1
        val chunk = chunks[chunkIndex]
        val count = minOf(len, chunk.size - chunkOffset)
        System.arraycopy(chunk, chunkOffset, b, off, count)
        chunkOffset += count
        return count
    }
}

private fun buildSplitGzipMember(
    plain: ByteArray,
    includeHcrc: Boolean = false,
    extraFlags: Int = 0,
): Pair<ByteArray, ByteArray> {
    val hcrcFlag = if (includeHcrc) 0x02 else 0
    val flags = hcrcFlag or extraFlags
    val headerOut = ByteArrayOutputStream()
    headerOut.write(
        byteArrayOf(0x1F, 0x8B.toByte(), 0x08, flags.toByte(), 0, 0, 0, 0, 0, 0xFF.toByte())
    )
    if (includeHcrc) {
        val headerCrc = CRC32().apply { update(headerOut.toByteArray()) }.value.toInt() and 0xFFFF
        headerOut.write(headerCrc and 0xFF)
        headerOut.write(headerCrc ushr 8 and 0xFF)
    }
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
    val deflated = ByteArrayOutputStream()
    try {
        deflater.setInput(plain)
        deflater.finish()
        val buf = ByteArray(1_024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) deflated.write(buf, 0, n)
        }
    } finally {
        deflater.end()
    }
    val payloadCrc = CRC32().apply { update(plain) }.value
    val trailer = ByteArrayOutputStream()
    for (shift in listOf(0, 8, 16, 24)) {
        trailer.write((payloadCrc ushr shift and 0xFF).toInt())
    }
    val isize = plain.size.toLong() and 0xFFFF_FFFFL
    for (shift in listOf(0, 8, 16, 24)) {
        trailer.write((isize ushr shift and 0xFF).toInt())
    }
    val headerAndDeflate = headerOut.toByteArray() + deflated.toByteArray()
    return headerAndDeflate to trailer.toByteArray()
}
