package com.grayvines.roche.core

import com.grayvines.roche.data.sync.BoardItemStateSnapshot
import com.grayvines.roche.data.sync.normalizeInboxState
import com.grayvines.roche.data.sync.resolveMergedBoardItemState
import java.net.Inet6Address
import java.net.InetAddress
import java.time.Instant
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val BASE_NOW_MS = 1_750_000_000_000L
private const val SAMPLE_LOG_TS_MS = 1_750_000_000_000L

class IdentityUrlHlcParityTest {
    @Test
    fun `identity normalization and deterministic UUIDs are invariant under Turkish locale`() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ROOT)
            val rootSnapshot = computeLocaleSensitiveSnapshot()

            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val turkishSnapshot = computeLocaleSensitiveSnapshot()

            assertEquals(rootSnapshot, turkishSnapshot)
            assertEquals("imdb", normalizeIdentifierScheme("IMDB"))
            assertEquals("dismissed", normalizeInboxState("DISMISSED", "unread"))
        } finally {
            Locale.setDefault(original)
        }
    }

    private fun computeLocaleSensitiveSnapshot(): List<String> =
        listOf(
            normalizeIdentifierScheme("IMDB-ID"),
            normalizeIdentifierValueRaw("MOVIE", "TAG", "INDIE"),
            normalizeIdentifierValueRaw("ARTIST", "SPOTIFY", "spotify:ARTIST:abc123"),
            normalizeIdentifierValueRaw("COLLECTION", "SPOTIFY", "spotify:PLAYLIST:abc123"),
            normalizeIdentifierValueRaw("ARTIST", "SPOTIFY", "abc123"),
            normalizeIdentifierValueRaw(
                "ARTIST",
                "SPOTIFY",
                "https://OPEN.SPOTIFY.COM/ARTIST/abc123",
            ),
            deterministicTagId("INDIE"),
            systemCollectionUuid("LIST_INDEX"),
            deterministicTitleEntryId("MOVIE", "IN THE MOOD"),
            deterministicConsumptionLogId("entry-1", SAMPLE_LOG_TS_MS, "IN_PROGRESS"),
            chooseDeterministicEntryIdRaw(
                explicitId = null,
                kindWireValue = "ALBUM",
                title = "IN RAINBOWS (LIMITED EDITION)",
                creators = listOf("INDIGO GIRLS"),
                identifiers = emptyList(),
            ),
            stripAlbumEditionSuffix("IN RAINBOWS (LIMITED EDITION)"),
            mergeDiscussionIntoMetadata(
                null,
                DiscussionLink(
                    source = "INDIE_WEB",
                    url = "https://news.ycombinator.com/item?id=42",
                ),
            ),
            normalizeInboxState("DISMISSED", "unread"),
        )

    @Test
    fun `canonicalizeSyncUrl preserves double slashes port zero empty port and RFC 5952 IPv6`() {
        val cases =
            listOf(
                "https://example.com/a//b" to "https://example.com/a//b",
                "https://example.com///" to "https://example.com///",
                "https://example.com/a//.." to "https://example.com/a/",
                "https://example.com/a/b/.." to "https://example.com/a/",
                "https://example.com/a/./b" to "https://example.com/a/b",
                "http://example.com:0/foo" to "http://example.com:0/foo",
                "http://example.com:/foo" to "http://example.com/foo",
                "http://[::1]:/foo" to "http://[::1]/foo",
                "http://[0:0:0:0:0:0:0:1]:80/test" to "http://[::1]/test",
                "http://[2001:0db8:0000:0000:0000:0000:0000:0001]:80/a" to "http://[2001:db8::1]/a",
                "http://[2001:db8:0:1:1:1:1:1]/a" to "http://[2001:db8:0:1:1:1:1:1]/a",
                "http://[::ffff:192.0.2.128]/a" to "http://[::ffff:c000:280]/a",
                "http://[0000:0000:0000:0000:0000:0000:0000:0000]:8080" to "http://[::]:8080/",
                "http://[2001:0:0:1:0:0:2:3]/a" to "http://[2001::1:0:0:2:3]/a",
                "http://[2001:0:0:1:0:0:0:1]/a" to "http://[2001:0:0:1::1]/a",
                "http://[1:0:0:0:0:0:0:0]/a" to "http://[1::]/a",
                "http://[1::2:3:4:5:6:7]/a" to "http://[1:0:2:3:4:5:6:7]/a",
            )
        for ((raw, expected) in cases) {
            assertEquals(expected, canonicalizeSyncUrl(raw), "input=$raw")
        }
    }

    @Test
    fun `canonicalizeSyncUrl and isSyncablePublicUrl reject malformed ports colons and IPv6`() {
        val malformedUrls =
            listOf(
                "http://example.com::/foo",
                "http://example.com:6379:/foo",
                "http://example.com:80:80/foo",
                "http://2001:db8::/foo",
                "http://example.com:+80/foo",
                "http://example.com:-1/foo",
                "http://example.com:65536/foo",
                "http://[::1]:+80/foo",
            )
        for (raw in malformedUrls) {
            assertEquals(raw, canonicalizeSyncUrl(raw), "fallback mismatch for $raw")
            assertFalse(isSyncablePublicUrl(raw), "should reject $raw")
        }
        assertTrue(isSyncablePublicUrl("http://example.com:/foo"))
        assertFalse(isSyncablePublicUrl("http://example.com:0/foo"))
        assertFalse(isSyncablePublicUrl("http://nas.local:80:/foo"))
        assertFalse(isSyncablePublicUrl("http://my-node.tail1234.ts.net:443:/foo"))
        assertFalse(isSyncablePublicUrl("http://router.home.arpa:80:/foo"))

        val invalidIpv6 =
            listOf(
                "[2001:db8::1%25eth0]",
                "[1:2:3:4:5:6:7:8:9]",
                "[2001::db8::1]",
                "[::ffff:01.0.0.1]",
                "[::ffff:256.0.0.1]",
                "[1:2:3:4:5:6::1.2.3.4]",
                "[:::]",
            )
        for (raw in invalidIpv6) {
            assertFalse(isPublicHost(raw), "should reject IPv6 host $raw")
            val rawUrl = "http://$raw/foo"
            assertFalse(isSyncablePublicUrl(rawUrl), "should reject IPv6 URL $rawUrl")
            assertEquals(rawUrl.lowercase(Locale.ROOT), canonicalizeSyncUrl(rawUrl))
        }

        val publicV6Bytes = InetAddress.getByName("2606:4700:4700::1111").address
        assertTrue(isPublicInetAddress(Inet6Address.getByAddress(null, publicV6Bytes, 0)))
        assertFalse(isPublicInetAddress(Inet6Address.getByAddress(null, publicV6Bytes, 1)))
        assertTrue(isPublicInetAddress(InetAddress.getByName("93.184.216.34")))
        assertFalse(isPublicInetAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(isPublicInetAddress(InetAddress.getByName("100.64.0.1")))

        val parserDifferentialHosts =
            listOf(
                "0127.0.0.1",
                "010.0.0.1",
                "0100.0100.0.1",
                "0172.020.0.1",
                "0x5db8d822",
                "1572395042",
                "93.12113954",
                "example.com..",
            )
        for (host in parserDifferentialHosts) {
            assertFalse(isPublicHost(host), "should reject non-canonical host $host")
            assertFalse(isSyncablePublicUrl("https://$host/feed"), "should reject $host")
        }
        val parserDifferentialUrls =
            listOf(
                "https://example.com\\@127.0.0.1/admin",
                "https://example.com/a\r\nX-Injected: 1",
                "ht\ttps://example.com/feed",
                "https:example.com/feed",
                "https:///example.com/feed",
                "https:\\\\example.com/feed",
                "https://@example.com/feed",
                "https://:@example.com/feed",
            )
        for (bad in parserDifferentialUrls) {
            assertFalse(isSyncablePublicUrl(bad), "isSyncablePublicUrl must reject $bad")
            assertFalse(isSyncableItemUrl(bad), "isSyncableItemUrl must reject $bad")
            assertNull(sanitizePublicHttpUrl(bad), "sanitizePublicHttpUrl must reject $bad")
        }
        assertTrue(resolveFaviconCandidates(siteUrl = "localpdf://tax-return-2025.pdf").isEmpty())
        assertTrue(resolveFaviconCandidates(siteUrl = "ftp://example.com/file").isEmpty())
    }

    @Test
    fun `canonicalArxivAbstractUrl handles uppercase PDF extension and trailing dot host`() {
        assertEquals(
            "https://arxiv.org/abs/1706.03762",
            canonicalArxivAbstractUrl("https://arxiv.org/pdf/1706.03762v5.PDF"),
        )
        assertEquals(
            "https://arxiv.org/abs/2301.07041",
            canonicalArxivAbstractUrl("https://arxiv.org./pdf/2301.07041v2.pdf"),
        )
        assertEquals(
            "https://arxiv.org/abs/hep-th/9901001",
            canonicalArxivAbstractUrl("http://export.arxiv.org/pdf/hep-th/9901001v2.pdf"),
        )
        assertNull(canonicalArxivAbstractUrl("https://arxiv.org/html/2301.07041v1"))
    }

    @Test
    fun `HlcTimestamp parse rejects invalid or oversized node IDs`() {
        val validMaxNode = "a".repeat(64)
        assertNotNull(HlcTimestamp.parse("001750000000000-0000-$validMaxNode"))
        assertNull(HlcTimestamp.parse("001750000000000-0000-${"a".repeat(65)}"))
        assertNull(HlcTimestamp.parse("001750000000000-0000-bad node"))
        assertNull(HlcTimestamp.parse("001750000000000-0000-bad@node"))
        assertNull(HlcTimestamp.parse("001750000000000-0000-node\nline"))
        assertNull(HlcTimestamp.parse("001750000000000-0000-nödé"))
    }

    @Test
    fun `HlcClock witness clamps drift on prev remote and counter overflow identically to Rust`() {
        val maxAllowed = BASE_NOW_MS + MAX_CLOCK_DRIFT_MS

        // 1. Counter overflow at maxAllowedWall must NOT advance past maxAllowedWall.
        val clockAtBoundary = HlcClock("android")
        val remoteBoundary = HlcTimestamp.create(maxAllowed, MAX_HLC_COUNTER, "server")
        val witnessedBoundary = clockAtBoundary.witness(remoteBoundary, BASE_NOW_MS)
        assertEquals(maxAllowed, witnessedBoundary.wallMs)
        assertEquals(MAX_HLC_COUNTER, witnessedBoundary.counter)

        // 2. Far-future `prev` is clamped down to maxAllowedWall instead of poisoning future ticks.
        val farFuture = BASE_NOW_MS + MAX_CLOCK_DRIFT_MS * 10
        val poisonedInitial = HlcTimestamp.create(farFuture, 42, "android").encode()
        val clockWithFuturePrev = HlcClock("android", initial = poisonedInitial)
        val normalRemote = HlcTimestamp.create(BASE_NOW_MS, 5, "server")
        val witnessedAfterPoison = clockWithFuturePrev.witness(normalRemote, BASE_NOW_MS)
        assertEquals(maxAllowed, witnessedAfterPoison.wallMs)
        assertEquals(1, witnessedAfterPoison.counter)

        // 3. Overflow with previous at maxAllowedWall also stays capped at (maxAllowed, 0xffff).
        val prevAtBoundary = HlcTimestamp.create(maxAllowed, MAX_HLC_COUNTER, "android").encode()
        val clockPrevBoundary = HlcClock("android", initial = prevAtBoundary)
        val witnessedBothMax = clockPrevBoundary.witness(remoteBoundary, BASE_NOW_MS)
        assertEquals(maxAllowed, witnessedBothMax.wallMs)
        assertEquals(MAX_HLC_COUNTER, witnessedBothMax.counter)
    }

    @Test
    fun `HlcClock witness normalizes directly constructed HlcTimestamp and compareTo matches Rust`() {
        val maxAllowed = BASE_NOW_MS + MAX_CLOCK_DRIFT_MS

        // Unvalidated HlcTimestamp with overflow wallMs (> MAX_HLC_WALL_MS) and dirty nodeId must
        // normalize and advance causally to maxAllowed instead of being dropped as unparseable.
        val overflowClock = HlcClock("android")
        val overflowRemote = HlcTimestamp(MAX_HLC_WALL_MS + 10_000L, 99_999, "bad node!")
        val witnessedOverflow = overflowClock.witness(overflowRemote, BASE_NOW_MS)
        assertEquals(maxAllowed, witnessedOverflow.wallMs)
        assertEquals(1, witnessedOverflow.counter)

        // Ahead remote with dirty/blank nodeId still advances wallMs & counter causally.
        val aheadMs = BASE_NOW_MS + 5_000L
        val dirtyNodeClock = HlcClock("android")
        val dirtyRemote = HlcTimestamp(aheadMs, 7, "   ")
        val witnessedDirty = dirtyNodeClock.witness(dirtyRemote, BASE_NOW_MS)
        assertEquals(aheadMs, witnessedDirty.wallMs)
        assertEquals(8, witnessedDirty.counter)

        // Negative wallMs/counter and empty nodeId normalize cleanly without failing.
        val negClock = HlcClock("android")
        val witnessedNeg = negClock.witness(HlcTimestamp(-500L, -3, ""), BASE_NOW_MS)
        assertEquals(BASE_NOW_MS, witnessedNeg.wallMs)
        assertEquals(0, witnessedNeg.counter)

        // HlcTimestamp.compareTo clamps counter like Rust u16 and compares nodeId in UTF-8 byte
        // order.
        assertEquals(
            0,
            HlcTimestamp(BASE_NOW_MS, -5, "a").compareTo(HlcTimestamp(BASE_NOW_MS, 0, "a")),
        )
        assertEquals(
            0,
            HlcTimestamp(BASE_NOW_MS, MAX_HLC_COUNTER + 50, "a")
                .compareTo(HlcTimestamp(BASE_NOW_MS, MAX_HLC_COUNTER, "a")),
        )
        // UTF-8 byte order puts U+E000 (0xEE..) before U+10000 (0xF0..), unlike UTF-16 code units.
        assertTrue(
            HlcTimestamp(BASE_NOW_MS, 0, "\uE000") < HlcTimestamp(BASE_NOW_MS, 0, "\uD800\uDC00")
        )
    }

    @Test
    fun `extreme Instant MAX and MIN do not overflow across FFI timestamp clamping`() {
        val sampleIso = "2026-06-15T11:05:00Z"
        assertEquals(sampleIso, clampIncomingTimestampIso(sampleIso, Instant.MAX))
        assertEquals(
            "1970-01-01T00:00:00Z",
            clampIncomingTimestampIso(sampleIso, Instant.MIN),
        )

        val snap =
            BoardItemStateSnapshot(
                seenAt = sampleIso,
                dismissedAt = null,
                lastSeenInSnapshotAt = sampleIso,
                updatedAt = sampleIso,
                hlc = "001781524200000-0001-peer-a",
            )
        val mergedAtMax = resolveMergedBoardItemState(null, snap, Instant.MAX)
        assertEquals(sampleIso, mergedAtMax.lastSeenInSnapshotAt)
        val mergedAtMin = resolveMergedBoardItemState(null, snap, Instant.MIN)
        assertEquals("1970-01-01T00:00:00Z", mergedAtMin.lastSeenInSnapshotAt)

        assertEquals(
            MAX_HLC_WALL_MS,
            HlcTimestamp.create(Instant.MAX.toSafeEpochMilli(), 0, "android").wallMs,
        )
        assertEquals(
            0L,
            HlcTimestamp.create(Instant.MIN.toSafeEpochMilli(), 0, "android").wallMs,
        )
        assertEquals(
            "001750000000000-0001-peer-a",
            resolveOrSynthesizeHlc(
                rawHlc = "001750000000000-0001-peer-a",
                fallbackIso = "not-a-date",
                nowIso = "not-a-date",
                peerId = "android",
                nowMs = BASE_NOW_MS,
            ),
        )
    }
}
