@file:Suppress("MagicNumber")

package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.DiaryDao
import com.grayvines.roche.data.local.EpComponentCacheEntity
import com.grayvines.roche.ranking.EpRankingEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import uniffi.roche_core.Score as CoreScore
import uniffi.roche_core_ffi.FfiEpComponent
import uniffi.roche_core_ffi.FfiEpPair
import uniffi.roche_core_ffi.rankingDecodeEpComponentScores
import uniffi.roche_core_ffi.rankingEncodeEpComponentScores
import uniffi.roche_core_ffi.rankingEpComponentDigest

internal const val EP_CACHE_BLOB_VERSION: Byte = 1
internal const val MAX_PERSISTED_EP_COMPONENTS: Int = 1024
internal const val EP_CACHE_TOUCH_INTERVAL_SECS: Long = 3_600L

private val HEX_CHARS: CharArray = "0123456789abcdef".toCharArray()
private const val DIGEST_BYTE_LEN = 32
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
    fun digest(component: EpRankingEngine.EpComponent): ComponentDigest =
        computeComponentDigest(component)
}

internal fun computeComponentDigest(component: EpRankingEngine.EpComponent): ComponentDigest {
    val ffiComponent =
        FfiEpComponent(
            items = component.items,
            pairs = component.pairs.map { (w, l) -> FfiEpPair(w.toUInt(), l.toUInt()) },
        )
    return requireNotNull(ComponentDigest.fromBytes(rankingEpComponentDigest(ffiComponent)))
}

internal fun encodeComponentScores(scores: List<EpRankingEngine.Score>): ByteArray =
    rankingEncodeEpComponentScores(scores.map { CoreScore(mean = it.mean, variance = it.variance) })

internal fun decodeComponentScores(
    blob: ByteArray,
    storedItemCount: Int,
    expectedItemCount: Int,
): List<EpRankingEngine.Score>? {
    if (storedItemCount < 0 || expectedItemCount <= 0) return null
    return rankingDecodeEpComponentScores(
            blob = blob,
            storedItemCount = storedItemCount.toUInt(),
            expectedItemCount = expectedItemCount.toUInt(),
        )
        ?.map { EpRankingEngine.Score(mean = it.mean, variance = it.variance) }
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
