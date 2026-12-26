package com.grayvines.roche.core

import com.grayvines.roche.data.boards.BoardPreviewDiskCache
import com.grayvines.roche.data.boards.PREVIEW_AUTHORITATIVE_EMPTY_TTL_MS
import com.grayvines.roche.data.boards.PREVIEW_POSITIVE_STALE_TTL_MS
import com.grayvines.roche.data.boards.PersistedBoardPreview
import com.grayvines.roche.data.dearrow.DeArrowDiskCache
import com.grayvines.roche.data.dearrow.PersistedDeArrowBranding
import com.grayvines.roche.data.dearrow.PersistedDeArrowBucket
import java.io.File
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

@Serializable
private data class SampleCacheEntry(
    val fetchedAtMs: Long,
    val payload: String,
    val longLived: Boolean = true,
)

class BoundedJsonDiskCacheTest {

    @TempDir lateinit var tempDir: File

    @Test
    fun `handles versioned envelopes, legacy v1 files, reversed key order, unknown keys, and missing entries`() {
        val nowMs = 5_000_000L
        val file = File(tempDir, "sample.json")
        // Legacy v1 files serialized with encodeDefaults = false omit the default "version":1 key.
        file.writeText(
            """{"buckets":{"k1":{"fetchedAtMs":4999000,"payload":"legacy"}}}""",
            Charsets.UTF_8,
        )

        val v1Cache =
            sampleCache(fileName = "sample.json", version = 1, entriesFieldName = "buckets")
        assertEquals(
            mapOf("k1" to SampleCacheEntry(fetchedAtMs = 4_999_000L, payload = "legacy")),
            v1Cache.load(nowMs),
        )

        // A v2 cache rejects legacy v1 files that omitted "version".
        val v2Cache =
            sampleCache(fileName = "sample.json", version = 2, entriesFieldName = "buckets")
        assertTrue(v2Cache.load(nowMs).isEmpty())

        // Higher version is rejected by v1.
        file.writeText(
            """{"version":2,"buckets":{"k1":{"fetchedAtMs":4999000,"payload":"future"}}}""",
            Charsets.UTF_8,
        )
        assertTrue(v1Cache.load(nowMs).isEmpty())

        // Reversed key order (entries before version) and unknown top-level keys load cleanly.
        file.writeText(
            """{"extra":{"nested":true},"buckets":{"k1":{"fetchedAtMs":4999000,"payload":"rev"}},"version":1,"tail":42}""",
            Charsets.UTF_8,
        )
        assertEquals(
            mapOf("k1" to SampleCacheEntry(fetchedAtMs = 4_999_000L, payload = "rev")),
            v1Cache.load(nowMs),
        )

        // Missing entries field and legacy empty "{}" both load as emptyMap.
        file.writeText("""{"version":1}""", Charsets.UTF_8)
        assertTrue(v1Cache.load(nowMs).isEmpty())
        file.writeText("{}", Charsets.UTF_8)
        assertTrue(v1Cache.load(nowMs).isEmpty())

        // Saving writes explicit "version" and configured field name.
        v1Cache.save(
            mapOf("k2" to SampleCacheEntry(fetchedAtMs = nowMs, payload = "saved")),
            nowMs = nowMs,
        )
        val raw = file.readText(Charsets.UTF_8)
        assertTrue(raw.contains(""""version":1"""))
        assertTrue(raw.contains(""""buckets":{"""))
        assertEquals(setOf("k2"), v1Cache.load(nowMs).keys)
    }

    @Test
    fun `enforces maxEntries independently of char budget and applies per-entry retention and clock-skew pruning`() {
        val nowMs = 10_000_000L
        val shortTtlMs = 1_000L
        val longTtlMs = 10_000L
        val cache =
            sampleCache(
                fileName = "max_entries.json",
                maxEntries = 3,
                maxCacheChars = 64 * 1024,
                maxAgeMs = { if (it.longLived) longTtlMs else shortTtlMs },
            )

        val entries =
            mapOf(
                "expired-short" to
                    SampleCacheEntry(nowMs - 2_000L, payload = "a", longLived = false),
                "future-skew" to SampleCacheEntry(nowMs + 500L, payload = "b", longLived = true),
                "oldest-valid" to SampleCacheEntry(nowMs - 5_000L, payload = "1"),
                "second-oldest" to SampleCacheEntry(nowMs - 4_000L, payload = "2"),
                "middle-valid" to SampleCacheEntry(nowMs - 3_000L, payload = "3"),
                "newer-valid" to SampleCacheEntry(nowMs - 2_000L, payload = "4"),
                "newest-valid" to SampleCacheEntry(nowMs - 1_000L, payload = "5"),
            )
        cache.save(entries, nowMs = nowMs)

        val loaded = cache.load(nowMs)
        assertEquals(setOf("newest-valid", "newer-valid", "middle-valid"), loaded.keys)
        assertFalse("expired-short" in loaded)
        assertFalse("future-skew" in loaded)
        assertFalse("oldest-valid" in loaded)
        assertFalse("second-oldest" in loaded)
    }

    @Test
    fun `enforces maxCacheChars boundaries including size 1 overflow, size minus 1 fit, and tiny budget`() {
        val nowMs = 10_000_000L
        val emptyEnvelopeLen = """{"version":1,"entries":{}}""".length

        // 1. maxCacheChars smaller than empty envelope never writes an oversized file.
        val tinyFile = File(tempDir, "tiny.json")
        val tinyCache =
            sampleCache(
                fileName = "tiny.json",
                maxEntries = 10,
                maxCacheChars = emptyEnvelopeLen - 1,
            )
        tinyCache.save(emptyMap(), nowMs = nowMs)
        assertFalse(tinyFile.exists())
        tinyCache.save(
            mapOf("k1" to SampleCacheEntry(nowMs, payload = "v")),
            nowMs = nowMs,
        )
        assertFalse(tinyFile.exists())

        // 2. Single oversized entry (size == 1) falls back cleanly to valid empty envelope.
        val singleFile = File(tempDir, "single.json")
        val singleCache =
            sampleCache(
                fileName = "single.json",
                maxEntries = 10,
                maxCacheChars = emptyEnvelopeLen + 5,
            )
        singleCache.save(
            mapOf("only" to SampleCacheEntry(nowMs, payload = "x".repeat(40))),
            nowMs = nowMs,
        )
        assertTrue(singleFile.isFile)
        assertEquals("""{"version":1,"entries":{}}""", singleFile.readText(Charsets.UTF_8))
        assertTrue(singleCache.load(nowMs).isEmpty())

        // 3. Exact (size - 1) boundary: 3 entries exceed budget, newest 2 fit and reload cleanly.
        val probeCache =
            sampleCache(fileName = "probe.json", maxEntries = 10, maxCacheChars = 4_096)
        val e1 = "e1" to SampleCacheEntry(nowMs - 3_000L, payload = "a".repeat(25))
        val e2 = "e2" to SampleCacheEntry(nowMs - 2_000L, payload = "b".repeat(25))
        val e3 = "e3" to SampleCacheEntry(nowMs - 1_000L, payload = "c".repeat(25))
        probeCache.save(mapOf(e2, e3), nowMs = nowMs)
        val twoEntryChars = File(tempDir, "probe.json").readText(Charsets.UTF_8).length

        val exactCache =
            sampleCache(fileName = "exact.json", maxEntries = 10, maxCacheChars = twoEntryChars)
        exactCache.save(mapOf(e1, e2, e3), nowMs = nowMs)
        val exactRaw = File(tempDir, "exact.json").readText(Charsets.UTF_8)
        assertTrue(exactRaw.length <= twoEntryChars)
        assertEquals(setOf("e3", "e2"), exactCache.load(nowMs).keys)
    }

    @Test
    fun `handles corrupt or oversized files, null cacheDir, and rejects invalid constructor arguments`() {
        val nowMs = 10_000_000L
        val file = File(tempDir, "corrupt.json")
        val cache = sampleCache(fileName = "corrupt.json", maxEntries = 10, maxCacheChars = 128)

        file.writeText("[1,2,3]", Charsets.UTF_8)
        assertTrue(cache.load(nowMs).isEmpty())
        file.writeText(
            """{"version":1,"entries":{"big":{"fetchedAtMs":$nowMs,"payload":"${"a".repeat(300)}"}}}""",
            Charsets.UTF_8,
        )
        assertTrue(cache.load(nowMs).isEmpty())

        val nullDirCache = sampleCache(cacheDir = null, fileName = "ignored.json")
        nullDirCache.save(mapOf("k" to SampleCacheEntry(nowMs, payload = "v")), nowMs = nowMs)
        assertTrue(nullDirCache.load(nowMs).isEmpty())

        assertThrows(IllegalArgumentException::class.java) {
            sampleCache(maxEntries = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            sampleCache(maxCacheChars = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            sampleCache(fileName = "   ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            sampleCache(entriesFieldName = "")
        }
        assertThrows(IllegalArgumentException::class.java) {
            sampleCache(entriesFieldName = "version")
        }
    }

    @Test
    fun `DeArrowDiskCache and BoardPreviewDiskCache stay wire-compatible with legacy on-disk JSON`() {
        val nowMs = 50_000_000L
        val deArrowFile = File(tempDir, "dearrow_branding_cache.json")
        deArrowFile.writeText(
            """{"buckets":{"abcd":{"fetchedAtMs":${nowMs - 1_000L},"entries":{"vid1":{"videoId":"vid1","title":"Clean"}}}}}""",
            Charsets.UTF_8,
        )
        val deArrowCache = DeArrowDiskCache(tempDir)
        assertEquals(
            mapOf(
                "abcd" to
                    PersistedDeArrowBucket(
                        fetchedAtMs = nowMs - 1_000L,
                        entries =
                            mapOf(
                                "vid1" to
                                    PersistedDeArrowBranding(videoId = "vid1", title = "Clean")
                            ),
                    )
            ),
            deArrowCache.load(nowMs),
        )

        val previewFile = File(tempDir, "board_link_preview_cache.json")
        previewFile.writeText(
            """{"entries":{"https://a.example/1":{"fetchedAtMs":${nowMs - 1_000L},"thumbnailUrl":"https://cdn.example/1.jpg"},"https://a.example/empty-stale":{"fetchedAtMs":${nowMs - PREVIEW_AUTHORITATIVE_EMPTY_TTL_MS - 1_000L}},"https://a.example/pos-fresh":{"fetchedAtMs":${nowMs - PREVIEW_POSITIVE_STALE_TTL_MS + 1_000L},"thumbnailUrl":"https://cdn.example/2.jpg"}}}""",
            Charsets.UTF_8,
        )
        val previewCache = BoardPreviewDiskCache(tempDir)
        val loadedPreviews = previewCache.load(nowMs)
        assertEquals(
            setOf("https://a.example/1", "https://a.example/pos-fresh"),
            loadedPreviews.keys,
        )
        assertEquals(
            PersistedBoardPreview(
                fetchedAtMs = nowMs - 1_000L,
                thumbnailUrl = "https://cdn.example/1.jpg",
            ),
            loadedPreviews["https://a.example/1"],
        )
    }

    private fun sampleCache(
        cacheDir: File? = tempDir,
        fileName: String = "sample.json",
        version: Int = 1,
        entriesFieldName: String = "entries",
        maxEntries: Int = 10,
        maxCacheChars: Int = 4_096,
        maxAgeMs: (SampleCacheEntry) -> Long = { 60_000L },
    ): BoundedJsonDiskCache<SampleCacheEntry> =
        BoundedJsonDiskCache(
            cacheDir = cacheDir,
            fileName = fileName,
            version = version,
            entriesFieldName = entriesFieldName,
            valueSerializer = SampleCacheEntry.serializer(),
            maxEntries = maxEntries,
            maxCacheChars = maxCacheChars,
            timestampMs = { it.fetchedAtMs },
            maxAgeMs = maxAgeMs,
        )
}
