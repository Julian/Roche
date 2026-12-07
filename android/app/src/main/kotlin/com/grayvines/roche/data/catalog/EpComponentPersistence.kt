@file:Suppress("MagicNumber", "TooManyFunctions")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DiaryDao
import com.grayvines.roche.data.local.EpComponentCacheEntity
import com.grayvines.roche.ranking.EpRankingEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

internal const val EP_CACHE_BLOB_VERSION: Byte = 1
internal const val MAX_PERSISTED_EP_COMPONENTS: Int = 1024
internal const val EP_CACHE_TOUCH_INTERVAL_SECS: Long = 3_600L

private val EP_DIGEST_DOMAIN_TAG: ByteArray = "roche-ep-v1".toByteArray(Charsets.UTF_8)
private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()
private const val DIGEST_BYTE_LEN = 32
private const val DIGEST_BUFFER_BYTES = 4096
private const val SCORE_RECORD_BYTES = 16
private const val HEADER_BYTES = 2
private const val NIBBLE_MASK = 0x0f
private const val HIGH_NIBBLE_SHIFT = 4

/**
 * Compact 32-byte SHA-256 component digest keyed by 4 `Long` words for O(1) equality/hashing
 * without allocating 64-char hex strings.
 */
internal class ComponentDigest(
    val h0: Long,
    val h1: Long,
    val h2: Long,
    val h3: Long,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ComponentDigest) return false
        return h0 == other.h0 && h1 == other.h1 && h2 == other.h2 && h3 == other.h3
    }

    override fun hashCode(): Int {
        var result = h0.hashCode()
        result = 31 * result + h1.hashCode()
        result = 31 * result + h2.hashCode()
        result = 31 * result + h3.hashCode()
        return result
    }

    fun toHexString(): String {
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt()
            chars[i * 2] = HEX_CHARS[v ushr HIGH_NIBBLE_SHIFT and NIBBLE_MASK]
            chars[i * 2 + 1] = HEX_CHARS[v and NIBBLE_MASK]
        }
        return String(chars)
    }

    companion object {
        fun fromBytes(raw: ByteArray): ComponentDigest? {
            if (raw.size != DIGEST_BYTE_LEN) return null
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            return ComponentDigest(
                h0 = buf.getLong(0),
                h1 = buf.getLong(8),
                h2 = buf.getLong(16),
                h3 = buf.getLong(24),
                bytes = raw,
            )
        }
    }
}

internal class EpDigestHasher {
    private val md: MessageDigest = MessageDigest.getInstance("SHA-256")
    private val buf: ByteBuffer =
        ByteBuffer.allocate(DIGEST_BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN)

    fun digest(component: EpRankingEngine.EpComponent): ComponentDigest {
        md.reset()
        buf.clear()
        putBytes(EP_DIGEST_DOMAIN_TAG)
        putInt(EpRankingEngine.EP_SOLVER_VERSION)
        putLong(EpRankingEngine.PRIOR_ALPHA.toRawBits())
        putLong(component.items.size.toLong())
        for (item in component.items) {
            val utf8 = item.toByteArray(Charsets.UTF_8)
            putLong(utf8.size.toLong())
            putBytes(utf8)
        }
        putLong(component.pairs.size.toLong())
        for ((a, b) in component.pairs) {
            putLong(a.toLong())
            putLong(b.toLong())
        }
        flushBuffer()
        val raw = md.digest()
        return requireNotNull(ComponentDigest.fromBytes(raw))
    }

    private fun putInt(value: Int) {
        if (buf.remaining() < Int.SIZE_BYTES) flushBuffer()
        buf.putInt(value)
    }

    private fun putLong(value: Long) {
        if (buf.remaining() < Long.SIZE_BYTES) flushBuffer()
        buf.putLong(value)
    }

    private fun putBytes(data: ByteArray) {
        if (data.size <= buf.remaining()) {
            buf.put(data)
        } else {
            flushBuffer()
            if (data.size <= buf.capacity()) {
                buf.put(data)
            } else {
                md.update(data)
            }
        }
    }

    private fun flushBuffer() {
        val len = buf.position()
        if (len > 0) {
            md.update(buf.array(), 0, len)
            buf.clear()
        }
    }
}

internal fun computeComponentDigest(component: EpRankingEngine.EpComponent): ComponentDigest =
    EpDigestHasher().digest(component)

internal fun encodeComponentScores(scores: List<EpRankingEngine.Score>): ByteArray {
    val out = ByteArray(HEADER_BYTES + scores.size * SCORE_RECORD_BYTES)
    out[0] = EP_CACHE_BLOB_VERSION
    out[1] = 1
    val buf =
        ByteBuffer.wrap(out, HEADER_BYTES, out.size - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    for (score in scores) {
        buf.putDouble(score.mean)
        buf.putDouble(score.variance)
    }
    return out
}

internal fun decodeComponentScores(
    blob: ByteArray,
    storedItemCount: Int,
    expectedItemCount: Int,
): List<EpRankingEngine.Score>? {
    val expectedLen = expectedItemCount.toLong() * SCORE_RECORD_BYTES.toLong() + HEADER_BYTES
    val headerValid =
        storedItemCount == expectedItemCount &&
            expectedItemCount > 0 &&
            blob.size >= HEADER_BYTES &&
            blob[0] == EP_CACHE_BLOB_VERSION &&
            blob[1] == 1.toByte() &&
            blob.size.toLong() == expectedLen
    if (!headerValid) return null
    val buf =
        ByteBuffer.wrap(blob, HEADER_BYTES, blob.size - HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    val scores = ArrayList<EpRankingEngine.Score>(expectedItemCount)
    var valid = true
    for (i in 0 until expectedItemCount) {
        val mean = buf.double
        val variance = buf.double
        if (!mean.isFinite() || !variance.isFinite() || variance < 0.0) {
            valid = false
            break
        }
        scores.add(EpRankingEngine.Score(mean = mean, variance = variance))
    }
    return if (valid) scores else null
}

internal data class PersistedComponentHit(
    val itemCount: Int,
    val scoresBlob: ByteArray,
    val updatedAt: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PersistedComponentHit) return false
        return itemCount == other.itemCount &&
            scoresBlob.contentEquals(other.scoresBlob) &&
            updatedAt == other.updatedAt
    }

    override fun hashCode(): Int {
        var result = itemCount
        result = 31 * result + scoresBlob.contentHashCode()
        result = 31 * result + updatedAt.hashCode()
        return result
    }
}

internal suspend fun loadPersistedComponentScores(
    dao: DiaryDao,
    digests: List<ComponentDigest>,
): Map<ComponentDigest, PersistedComponentHit> {
    if (digests.isEmpty()) return emptyMap()
    val out = HashMap<ComponentDigest, PersistedComponentHit>(digests.size)
    for (chunk in digests.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
        val rows = runSuspendCatching {
            dao.getEpComponentCacheEntries(chunk.map { it.bytes })
        }
            .getOrDefault(emptyList())
        for (row in rows) {
            val digest = ComponentDigest.fromBytes(row.digest) ?: continue
            out[digest] = PersistedComponentHit(row.itemCount, row.scoresBlob, row.updatedAt)
        }
    }
    return out
}

internal suspend fun touchPersistedComponents(
    dao: DiaryDao,
    digests: List<ByteArray>,
    nowEpochSec: Long,
    writeLock: DbWriteLock? = null,
) {
    if (digests.isEmpty()) return
    val writeOp: suspend () -> Unit = {
        runSuspendCatching {
            for (chunk in digests.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
                dao.touchEpComponentCacheEntries(chunk, nowEpochSec)
            }
        }
    }
    if (writeLock != null) {
        writeLock.tryWithLock(writeOp)
    } else {
        writeOp()
    }
}

internal suspend fun persistSolvedComponents(
    dao: DiaryDao,
    entries: List<EpComponentCacheEntity>,
    maxEntries: Int = MAX_PERSISTED_EP_COMPONENTS,
    writeLock: DbWriteLock? = null,
) {
    if (entries.isEmpty()) return
    val writeOp: suspend () -> Unit = {
        runSuspendCatching {
            for (chunk in entries.chunked(CATALOG_SQL_BIND_CHUNK_SIZE)) {
                dao.upsertEpComponentCacheEntries(chunk)
            }
            val total = dao.countEpComponentCacheEntries()
            val excess = total - maxEntries.coerceAtLeast(1)
            if (excess > 0) {
                dao.pruneOldestEpCacheEntries(excess)
            }
        }
    }
    if (writeLock != null) {
        writeLock.tryWithLock(writeOp)
    } else {
        writeOp()
    }
}
