package com.grayvines.roche.data.remote

import com.grayvines.roche.data.sync.CachedVpnTunnelProbe
import com.grayvines.roche.data.sync.VPN_TUNNEL_CACHE_TTL_MS
import com.grayvines.roche.data.sync.VpnTopologyTracker
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TransportStreamingPerfTest {
    @Test
    fun `cold-start optimistic gzip compresses large request 1 handles 415 fallback and matches codec bytes`() =
        runTest {
            val capturedEncodings = CopyOnWriteArrayList<String?>()
            val capturedPayloads = CopyOnWriteArrayList<ByteArray>()
            val failNextGzipWith415 = AtomicBoolean(false)
            val mockClient =
                buildStreamingMockClient(
                    capturedEncodings = capturedEncodings,
                    capturedPayloads = capturedPayloads,
                    failNextGzipWith415 = failNextGzipWith415,
                )
            val persistedStore = InMemoryGzipCapabilityStore()
            val vpnCheck = VpnTransportCheck { true }
            val transport = ServerOkHttpTransport(vpnCheck = vpnCheck, serverClient = mockClient)
            try {
                val api =
                    RocheServerApi(
                        vpnCheck = vpnCheck,
                        optimisticGzip = true,
                        gzipCapabilityStore = persistedStore,
                        transport = transport,
                    )
                val largeReq = buildLargeSyncRequest()
                val expectedJson = buildPeerSyncRequestPayload(largeReq)

                // Request #1 on cold start streams gzipped JSON immediately without handshake RTT.
                val resp1 = api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, largeReq)
                assertNotNull(resp1)
                assertEquals("gzip", capturedEncodings[0])
                assertEquals(expectedJson, gunzipToString(capturedPayloads[0]))
                assertEquals(true, persistedStore.get(LOOPBACK_ORIGIN_KEY))

                // Small payload stays uncompressed even when gzip is supported.
                val smallReq = PeerSyncRequestDto(peerId = "android-stream")
                api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, smallReq)
                assertNull(capturedEncodings[1])
                assertEquals(
                    buildPeerSyncRequestPayload(smallReq),
                    capturedPayloads[1].toString(Charsets.UTF_8),
                )

                // HTTP 415 caches unsupported and immediately retries uncompressed.
                failNextGzipWith415.set(true)
                val after415 = api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, largeReq)
                assertNotNull(after415)
                assertEquals("gzip", capturedEncodings[2])
                assertNull(capturedEncodings[3])
                assertEquals(expectedJson, capturedPayloads[3].toString(Charsets.UTF_8))
                assertEquals(false, persistedStore.get(LOOPBACK_ORIGIN_KEY))

                // Fresh RocheServerApi instance with persisted false skips gzip from Request #1.
                val restartedApi =
                    RocheServerApi(
                        vpnCheck = vpnCheck,
                        optimisticGzip = true,
                        gzipCapabilityStore = persistedStore,
                        transport = transport,
                    )
                restartedApi.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, largeReq)
                assertNull(capturedEncodings[4])
                assertEquals(expectedJson, capturedPayloads[4].toString(Charsets.UTF_8))
            } finally {
                transport.close()
                shutdownOkHttpClient(mockClient)
            }
        }

    @Test
    fun `streaming inbound sync JSON handles identity BOM gzip multi-member gzip br and enforces security errors`() =
        runTest {
            val peerJson =
                """{"server_peer_id":"srv-1","sync_seq":7,"server_hlc":"001795100000007-0000-srv-1","sync_timestamp":"2026-09-01T00:00:00Z","accepts_gzip_requests":true}"""
            val snapshotDigest = "a".repeat(64)
            val snapshotJson =
                """{"sync_seq":7,"digest":"$snapshotDigest","collections":[{"collection_id":"col-1","entry_ids":["e-1","e-2"]}]}"""
            val repairJson =
                """{"server_peer_id":"srv-1","sync_seq":8,"server_hlc":"001795100000008-0000-srv-1","sync_timestamp":"2026-09-01T00:01:00Z","entries":[]}"""
            val utf8BomPeerBytes = TRANSPORT_UTF8_BOM_BYTES + peerJson.toByteArray(Charsets.UTF_8)
            val multiMemberGzip =
                gzipRawBytes(peerJson.substring(0, 40).toByteArray(Charsets.UTF_8)) +
                    gzipRawBytes(peerJson.substring(40).toByteArray(Charsets.UTF_8))
            val gzipBomb = gzipRawBytes(ByteArray(32_768) { 'A'.code.toByte() })

            val mode = AtomicInteger(0)
            val mockClient =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.url.encodedPath) {
                            "/api/v1/sync/collection-memberships" ->
                                mockJsonResponse(
                                    req = req,
                                    bodyBytes = gzipRawBytes(snapshotJson.toByteArray()),
                                    headers = listOf("Content-Encoding" to "gzip"),
                                )
                            "/api/v1/sync/collection-memberships/repair" ->
                                mockJsonResponse(
                                    req = req,
                                    bodyBytes = gzipRawBytes(repairJson.toByteArray()),
                                    headers = listOf("Content-Encoding" to "gzip"),
                                )
                            "/api/v1/sync/peer" ->
                                buildPeerModeResponse(
                                    req = req,
                                    mode = mode.get(),
                                    utf8BomPeerBytes = utf8BomPeerBytes,
                                    multiMemberGzip = multiMemberGzip,
                                    gzipBomb = gzipBomb,
                                    peerJson = peerJson,
                                )
                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    }
                    .build()

            val vpnCheck = VpnTransportCheck { true }
            val transport = ServerOkHttpTransport(vpnCheck = vpnCheck, serverClient = mockClient)
            try {
                val api = RocheServerApi(vpnCheck = vpnCheck, transport = transport)
                val req = PeerSyncRequestDto(peerId = "android-1")

                // 0: identity + UTF-8 BOM
                mode.set(0)
                val bomResp = checkNotNull(api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, req))
                assertEquals("srv-1", bomResp.serverPeerId)
                assertEquals(7L, bomResp.syncSeq)

                // 1: multi-member gzip
                mode.set(1)
                val gzResp = checkNotNull(api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, req))
                assertEquals("srv-1", gzResp.serverPeerId)

                // 2: Brotli fallback via UniFFI
                mode.set(2)
                val brResp = checkNotNull(api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, req))
                assertEquals("srv-br", brResp.serverPeerId)

                // 3: gzip membership snapshot + repair streaming
                val snap =
                    checkNotNull(api.fetchMembershipSnapshot(LOOPBACK_SERVER_URL, TEST_TOKEN))
                assertEquals(snapshotDigest, snap.digest)
                assertEquals(listOf("e-1", "e-2"), snap.collections.single().entryIds)
                val repaired =
                    checkNotNull(
                        api.repairMembershipSnapshot(
                            LOOPBACK_SERVER_URL,
                            TEST_TOKEN,
                            SyncMembershipRepairRequestDto(
                                pairs = listOf(SyncMembershipRepairPairDto("col-1", "e-1"))
                            ),
                        )
                    )
                assertEquals(8L, repaired.syncSeq)

                // 4: malformed JSON throws ApiProtocolException
                mode.set(4)
                val malformedErr = runCatching {
                    api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, req)
                }
                    .exceptionOrNull()
                assertTrue(malformedErr is ApiProtocolException)

                // 5: trailing garbage after JSON throws ApiProtocolException
                mode.set(5)
                val trailingErr = runCatching {
                    api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, req)
                }
                    .exceptionOrNull()
                assertTrue(trailingErr is ApiProtocolException)

                // 6: corrupt gzip stream throws IOException (not ApiProtocolException)
                mode.set(6)
                val corruptErr = runCatching {
                    api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, req)
                }
                    .exceptionOrNull()
                assertTrue(corruptErr is IOException)
                assertFalse(corruptErr is ApiProtocolException)
                assertFalse(corruptErr is ResponseTooLargeException)

                // 7: unsupported encoding throws IOException
                mode.set(7)
                val unsupportedErr = runCatching {
                    api.syncPeer(LOOPBACK_SERVER_URL, TEST_TOKEN, req)
                }
                    .exceptionOrNull()
                assertTrue(unsupportedErr is IOException)
                assertTrue(unsupportedErr?.message.orEmpty().contains("Unsupported"))

                // 8: gzip decompression bomb enforces maxResponseBytes with
                // ResponseTooLargeException
                mode.set(8)
                val bombErr = runCatching {
                    transport.executeStreamingJson(
                        request =
                            HttpRequest(
                                method = "POST",
                                url = "$LOOPBACK_SERVER_URL/api/v1/sync/peer",
                                maxResponseBytes = 512,
                            ),
                        decodeStream = ::parsePeerSyncResponseStream,
                        decodeString = ::parsePeerSyncResponseJson,
                    )
                }
                    .exceptionOrNull()
                assertTrue(bombErr is ResponseTooLargeException)
                assertEquals(512L, (bombErr as ResponseTooLargeException).maxBytes)
            } finally {
                transport.close()
                shutdownOkHttpClient(mockClient)
            }
        }

    @Test
    fun `drainStreamWithinBudget safely caps pre-allocation on lying Content-Length and caches syncServerClient`() =
        runTest {
            assertEquals(
                MAX_INITIAL_PREALLOC_BYTES,
                computeInitialStreamBufferSize(
                    maxBytes = MAX_RESPONSE_CHARS,
                    declaredLength = 60_000_000L,
                ),
            )
            assertEquals(
                MAX_INITIAL_PREALLOC_BYTES,
                computeInitialStreamBufferSize(
                    maxBytes = MAX_RESPONSE_CHARS,
                    declaredLength = Long.MAX_VALUE,
                ),
            )
            assertEquals(
                4_096,
                computeInitialStreamBufferSize(maxBytes = 100_000, declaredLength = 4_096L),
            )
            assertEquals(
                READ_BUFFER_CHARS,
                computeInitialStreamBufferSize(maxBytes = 100_000, declaredLength = -1L),
            )

            // Lying declaredLength=60MB for a tiny 10-byte stream must NOT OOM and returns exact
            // bytes.
            val payload = "0123456789".toByteArray(Charsets.UTF_8)
            val drained =
                drainStreamWithinBudget(
                    stream = ByteArrayInputStream(payload),
                    maxBytes = MAX_RESPONSE_CHARS,
                    declaredLength = 60_000_000L,
                )
            assertArrayEquals(payload, drained)

            // Pre-built cached syncServerClient is reused on every sync request without rebuilding.
            ServerOkHttpTransport().use { transport ->
                val syncReq =
                    HttpRequest(
                        method = "POST",
                        url = "$LOOPBACK_SERVER_URL/api/v1/sync/peer",
                        readTimeoutMs = SYNC_READ_TIMEOUT_MS,
                        writeTimeoutMs = SYNC_WRITE_TIMEOUT_MS,
                        callTimeoutMs = SYNC_CALL_TIMEOUT_MS,
                    )
                val first =
                    transport.resolveHopClient(transport.executeServerClient, syncReq, false)
                val second =
                    transport.resolveHopClient(transport.executeServerClient, syncReq, false)
                assertSame(transport.syncServerClient, first)
                assertSame(first, second)
                assertEquals(SYNC_READ_TIMEOUT_MS.toInt(), first.readTimeoutMillis)
                assertEquals(SYNC_WRITE_TIMEOUT_MS.toInt(), first.writeTimeoutMillis)
                assertEquals(SYNC_CALL_TIMEOUT_MS.toInt(), first.callTimeoutMillis)
            }
        }

    @Test
    fun `ensureSafeServerEndpoint is deduplicated for shared VpnTransportCheck and stays fail-closed when mismatched`() =
        runTest {
            val vpnChecks = AtomicInteger(0)
            val sharedVpn = VpnTransportCheck {
                vpnChecks.incrementAndGet()
                true
            }
            val mockClient =
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        mockJsonResponse(chain.request(), """{"status":"ok"}""".toByteArray())
                    }
                    .build()
            val transport = ServerOkHttpTransport(vpnCheck = sharedVpn, serverClient = mockClient)
            try {
                val api = RocheServerApi(vpnCheck = sharedVpn, transport = transport)
                api.exportOpml(serverUrl = "https://roche.tail9876.ts.net", token = TEST_TOKEN)
                assertEquals(1, vpnChecks.get())

                // Mismatched fail-closed VpnTransportCheck on RocheServerApi MUST still block!
                val failClosedApi =
                    RocheServerApi(vpnCheck = VpnTransportCheck { false }, transport = transport)
                val err = runCatching {
                    failClosedApi.exportOpml(
                        serverUrl = "https://roche.tail9876.ts.net",
                        token = TEST_TOKEN,
                    )
                }
                    .exceptionOrNull()
                assertTrue(err is IOException)
            } finally {
                transport.close()
                shutdownOkHttpClient(mockClient)
            }
        }

    @Test
    fun `discoverServer probes candidates concurrently returns fast healthy candidate and cancels slow probes`() =
        runTest {
            val slowProbeStarted = CompletableDeferred<Unit>()
            val slowProbeCancelled = AtomicBoolean(false)
            val neverEnding = CompletableDeferred<Unit>()

            val api =
                RocheServerApi(vpnCheck = VpnTransportCheck { true }) { request ->
                    when (request.url) {
                        "https://slow-candidate.tail9876.ts.net/health" -> {
                            slowProbeStarted.complete(Unit)
                            try {
                                neverEnding.await()
                            } finally {
                                slowProbeCancelled.set(true)
                            }
                            HttpResponse(statusCode = 504, body = "{}")
                        }
                        "https://fast-candidate.tail9876.ts.net/health" -> {
                            slowProbeStarted.await()
                            HttpResponse(
                                statusCode = 200,
                                body =
                                    """{"status":"ok","service":"roche","version":"1.2.3","canonical_url":"https://fast-candidate.tail9876.ts.net"}""",
                            )
                        }
                        else -> {
                            HttpResponse(statusCode = 404, body = "{}")
                        }
                    }
                }

            val discovered =
                api.discoverServer(
                    extraCandidates =
                        listOf(
                            "https://slow-candidate.tail9876.ts.net",
                            "https://fast-candidate.tail9876.ts.net",
                        )
                )
            assertEquals("https://fast-candidate.tail9876.ts.net", discovered?.preferredUrl)
            assertEquals("1.2.3", discovered?.version)
            assertTrue(slowProbeCancelled.get())

            val noneApi =
                RocheServerApi(vpnCheck = VpnTransportCheck { true }) {
                    HttpResponse(statusCode = 404, body = "{}")
                }
            assertNull(
                noneApi.discoverServer(
                    extraCandidates =
                        listOf("https://dead-a.tail9876.ts.net", "https://dead-b.tail9876.ts.net")
                )
            )
        }

    @Test
    fun `CachedVpnTunnelProbe caches within TTL expires fails closed on error and invalidates on topology events`() {
        var nowMs = 1_000L
        var tunnelUp = true
        var shouldThrow = false
        val probeCalls = AtomicInteger(0)
        val probe =
            CachedVpnTunnelProbe(
                probeTunnel = {
                    probeCalls.incrementAndGet()
                    if (shouldThrow) error("netlink permission error")
                    tunnelUp
                },
                monotonicClockMs = { nowMs },
                ttlMs = VPN_TUNNEL_CACHE_TTL_MS,
            )

        // Cached within TTL
        assertTrue(probe.isActive())
        assertTrue(probe.isActive())
        nowMs += VPN_TUNNEL_CACHE_TTL_MS - 1L
        assertTrue(probe.isActive())
        assertEquals(1, probeCalls.get())

        // Expires at TTL boundary
        nowMs += 1L
        tunnelUp = false
        assertFalse(probe.isActive())
        assertEquals(2, probeCalls.get())

        // VpnTopologyTracker immediately invalidates cache on onAvailable, onCapabilitiesChanged,
        // and onLost so stale true NEVER persists after VPN drops.
        val activeNetworks = ConcurrentHashMap.newKeySet<String>()
        val vpnState = MutableStateFlow(false)
        val tracker =
            VpnTopologyTracker(
                activeVpnNetworks = activeNetworks,
                vpnActiveState = vpnState,
                onTopologyChanged = probe::invalidate,
            )

        tunnelUp = true
        nowMs += VPN_TUNNEL_CACHE_TTL_MS
        assertTrue(probe.isActive())
        assertEquals(3, probeCalls.get())

        // VPN drops via onLost -> cache invalidated immediately, re-probes and sees false!
        tunnelUp = false
        tracker.onAvailable("vpn-1")
        assertTrue(vpnState.value)
        tracker.onLost("vpn-1")
        assertFalse(vpnState.value)
        assertFalse(probe.isActive())
        assertEquals(4, probeCalls.get())

        // onCapabilitiesChanged dropping TRANSPORT_VPN also invalidates immediately
        tunnelUp = true
        tracker.onCapabilitiesChanged("vpn-2", hasVpnTransport = true)
        assertTrue(vpnState.value)
        assertTrue(probe.isActive())
        assertEquals(5, probeCalls.get())
        tunnelUp = false
        tracker.onCapabilitiesChanged("vpn-2", hasVpnTransport = false)
        assertFalse(vpnState.value)
        assertFalse(probe.isActive())
        assertEquals(6, probeCalls.get())

        // Exception fails closed and clears cache
        shouldThrow = true
        nowMs += VPN_TUNNEL_CACHE_TTL_MS
        assertFalse(probe.isActive())
        shouldThrow = false
        tunnelUp = true
        assertTrue(probe.isActive())

        // Concurrent invalidation during an in-flight probe does not retain stale true
        var racingProbeRef: CachedVpnTunnelProbe? = null
        val raceTracker =
            VpnTopologyTracker(
                activeVpnNetworks = ConcurrentHashMap.newKeySet<String>(),
                vpnActiveState = MutableStateFlow(false),
                onTopologyChanged = { racingProbeRef?.invalidate() },
            )
        val racingProbe =
            CachedVpnTunnelProbe(
                probeTunnel = {
                    if (tunnelUp) {
                        tunnelUp = false
                        raceTracker.onLost("vpn-race")
                        true
                    } else {
                        false
                    }
                },
                monotonicClockMs = { nowMs },
                ttlMs = VPN_TUNNEL_CACHE_TTL_MS,
            )
        racingProbeRef = racingProbe
        tunnelUp = true
        assertTrue(racingProbe.isActive())
        // Next call MUST re-probe instead of returning stale true!
        assertFalse(racingProbe.isActive())
    }
}

private class InMemoryGzipCapabilityStore : OriginGzipCapabilityStore {
    private val map = ConcurrentHashMap<String, Boolean>()

    override fun get(originKey: String): Boolean? = map[originKey]

    override fun put(originKey: String, supported: Boolean) {
        map[originKey] = supported
    }
}

private fun buildStreamingMockClient(
    capturedEncodings: CopyOnWriteArrayList<String?>,
    capturedPayloads: CopyOnWriteArrayList<ByteArray>,
    failNextGzipWith415: AtomicBoolean,
): OkHttpClient =
    OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            val encoding = req.header("Content-Encoding")
            capturedEncodings.add(encoding)
            val buf = Buffer()
            req.body?.writeTo(buf)
            capturedPayloads.add(buf.readByteArray())
            if (failNextGzipWith415.get() && encoding == "gzip") {
                failNextGzipWith415.set(false)
                mockJsonResponse(req, "Unsupported Media Type".toByteArray(), code = 415)
            } else {
                val body =
                    """{"server_peer_id":"server","sync_seq":1,"server_hlc":"001795100000001-0000-server","sync_timestamp":"2026-09-01T00:00:00Z","accepts_gzip_requests":true}"""
                mockJsonResponse(
                    req = req,
                    bodyBytes = gzipRawBytes(body.toByteArray()),
                    headers = listOf("Content-Encoding" to "gzip"),
                )
            }
        }
        .build()

private fun buildPeerModeResponse(
    req: Request,
    mode: Int,
    utf8BomPeerBytes: ByteArray,
    multiMemberGzip: ByteArray,
    gzipBomb: ByteArray,
    peerJson: String,
): Response =
    when (mode) {
        0 -> mockJsonResponse(req, utf8BomPeerBytes)
        1 -> mockJsonResponse(req, multiMemberGzip, headers = listOf("Content-Encoding" to "gzip"))
        2 ->
            mockJsonResponse(
                req = req,
                bodyBytes = decodeHexBytes(BROTLI_PEER_SYNC_HEX),
                headers = listOf("Content-Encoding" to "br"),
            )
        4 -> mockJsonResponse(req, "{not-valid-json".toByteArray())
        5 -> mockJsonResponse(req, "$peerJson trailing-garbage".toByteArray())
        6 ->
            mockJsonResponse(
                req = req,
                bodyBytes = "not-a-gzip-stream".toByteArray(),
                headers = listOf("Content-Encoding" to "gzip"),
            )
        7 ->
            mockJsonResponse(
                req = req,
                bodyBytes = byteArrayOf(1, 2, 3),
                headers = listOf("Content-Encoding" to "bogus"),
            )
        8 -> mockJsonResponse(req, gzipBomb, headers = listOf("Content-Encoding" to "gzip"))
        else -> mockJsonResponse(req, peerJson.toByteArray())
    }

private fun buildLargeSyncRequest(): PeerSyncRequestDto =
    PeerSyncRequestDto(
        peerId = "android-stream",
        deviceName = "Pixel",
        entries =
            listOf(
                SyncEntryRecordDto(
                    id = "large-entry-1",
                    kind = "article",
                    title = "Large Sync Payload",
                    summary = "p".repeat(6_000),
                )
            ),
    )

private fun mockJsonResponse(
    req: Request,
    bodyBytes: ByteArray,
    code: Int = 200,
    headers: List<Pair<String, String>> = emptyList(),
): Response {
    val builder =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .header("Content-Type", "application/json")
            .body(bodyBytes.toResponseBody())
    headers.forEach { (k, v) -> builder.addHeader(k, v) }
    return builder.build()
}

private fun gzipRawBytes(raw: ByteArray): ByteArray =
    ByteArrayOutputStream().use { bos ->
        GZIPOutputStream(bos).use { it.write(raw) }
        bos.toByteArray()
    }

private fun gunzipToString(compressed: ByteArray): String =
    GZIPInputStream(ByteArrayInputStream(compressed)).bufferedReader(Charsets.UTF_8).use { reader ->
        reader.readText()
    }

private fun decodeHexBytes(hex: String): ByteArray =
    ByteArray(hex.length / 2) { idx -> hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte() }

private const val LOOPBACK_SERVER_URL = "http://127.0.0.1:8080"
private const val LOOPBACK_ORIGIN_KEY = "http://127.0.0.1:8080"
private const val TEST_TOKEN = "tok-stream"

// Valid RFC 7932 Brotli encoding of:
// {"server_peer_id":"srv-br","sync_seq":9}
private const val BROTLI_PEER_SYNC_HEX =
    "8f13807b227365727665725f706565725f6964223a227372762d6272222c2273796e635f736571223a397d03"
