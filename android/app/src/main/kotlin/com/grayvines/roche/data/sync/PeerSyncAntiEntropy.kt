@file:Suppress("TooManyFunctions")

package com.grayvines.roche.data.sync

import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.isSyncableItemUrl
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SyncCollectionMembershipDigestRow
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.SyncCollectionMembershipsSnapshotDto
import com.grayvines.roche.data.settings.Settings
import java.security.MessageDigest

internal const val FLAG_RECONCILED_MEMBER_PAIR = "reconciled_member_digest_pair"

private const val SHA256_ALGORITHM = "SHA-256"
private const val DIGEST_SEPARATOR_BYTE: Byte = 0x1F
private const val DIGEST_NEWLINE_BYTE: Byte = '\n'.code.toByte()
private const val HEX_DIGITS = "0123456789abcdef"
private const val BYTE_MASK = 0xFF
private const val HIGH_NIBBLE_SHIFT = 4
private const val LOW_NIBBLE_MASK = 0x0F

private val PAIR_UTF8_COMPARATOR =
    Comparator<Pair<String, String>> { a, b ->
        val firstCmp = compareUtf8Bytes(a.first, b.first)
        if (firstCmp != 0) firstCmp else compareUtf8Bytes(a.second, b.second)
    }

internal data class PullResyncResult(
    val caughtUp: Boolean,
    val syncSeq: Long = 0L,
    val idRemap: Map<String, String> = emptyMap(),
)

internal data class ReconcileHooks(
    val onDeltaCatchup: suspend (Long) -> PullResyncResult,
    val onFullPullResync: suspend () -> PullResyncResult,
)

internal data class ReconcileContext(
    val dao: RocheDao,
    val writeLock: DbWriteLock,
    val serverApi: RocheServerApi,
    val settings: Settings,
    val hooks: ReconcileHooks,
)

internal data class MemberReconcileOutcome(
    val prunedCount: Int = 0,
    val ranPullResync: Boolean = false,
)

private data class ValidatedSnapshot(
    val syncSeq: Long,
    val digest: String,
    val sortedPairs: List<Pair<String, String>>,
)

private data class PruneApplyResult(
    val prunedCount: Int,
    val clearedDanglingGenerator: Boolean,
    val finalDigest: String,
)

/**
 * Computes the canonical lowercase SHA-256 hex digest over `(collectionId, entryId)` pairs ordered
 * by `(collectionId, entryId)` in UTF-8 binary order. Mirrors the server's
 * `compute_collection_memberships_digest` byte-for-byte.
 */
internal fun computeMembershipsDigest(pairs: List<Pair<String, String>>): String {
    val digest = MessageDigest.getInstance(SHA256_ALGORITHM)
    val sep = byteArrayOf(DIGEST_SEPARATOR_BYTE)
    val nl = byteArrayOf(DIGEST_NEWLINE_BYTE)
    for ((collectionId, entryId) in pairs) {
        digest.update(collectionId.toByteArray(Charsets.UTF_8))
        digest.update(sep)
        digest.update(entryId.toByteArray(Charsets.UTF_8))
        digest.update(nl)
    }
    return toLowerHex(digest.digest())
}

private fun toLowerHex(bytes: ByteArray): String {
    val chars = CharArray(bytes.size * 2)
    for (idx in bytes.indices) {
        val value = bytes[idx].toInt() and BYTE_MASK
        chars[idx * 2] = HEX_DIGITS[value ushr HIGH_NIBBLE_SHIFT]
        chars[idx * 2 + 1] = HEX_DIGITS[value and LOW_NIBBLE_MASK]
    }
    return String(chars)
}

private fun compareUtf8Bytes(a: String, b: String): Int {
    val bytesA = a.toByteArray(Charsets.UTF_8)
    val bytesB = b.toByteArray(Charsets.UTF_8)
    val minLen = minOf(bytesA.size, bytesB.size)
    for (i in 0 until minLen) {
        val cmp = (bytesA[i].toInt() and BYTE_MASK) - (bytesB[i].toInt() and BYTE_MASK)
        if (cmp != 0) return cmp
    }
    return bytesA.size - bytesB.size
}

internal suspend fun reconcileMembershipsIfNeeded(
    ctx: ReconcileContext,
    serverDigest: String,
): MemberReconcileOutcome {
    val trimmedDigest = serverDigest.trim()
    if (trimmedDigest.isEmpty()) return MemberReconcileOutcome()
    if (!shouldFetchSnapshot(ctx, trimmedDigest)) return MemberReconcileOutcome()
    val snapshot = fetchValidatedSnapshot(ctx) ?: return MemberReconcileOutcome()
    return runPullThenPrune(ctx, snapshot)
}

private suspend fun shouldFetchSnapshot(
    ctx: ReconcileContext,
    trimmedDigest: String,
): Boolean {
    val syncableRows = ctx.dao.getSyncManualMemberships().filter(::isSyncableDigestRow)
    val hasPendingLocalEdits =
        syncableRows.any { it.isMembershipDirty || it.isCollectionDirty } ||
            hasDirtyTombstones(ctx.dao)
    if (hasPendingLocalEdits) return false
    val localDigest = computeMembershipsDigest(syncableRows.toIdPairs())
    if (localDigest.equals(trimmedDigest, ignoreCase = true)) {
        clearReconciledFlagIfSet(ctx)
        return false
    }
    val attemptKey = "$trimmedDigest:$localDigest"
    return ctx.dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR) != attemptKey
}

private suspend fun fetchValidatedSnapshot(ctx: ReconcileContext): ValidatedSnapshot? {
    val snapshot = runSuspendCatching {
        ctx.serverApi.fetchMembershipSnapshot(
            serverUrl = ctx.settings.serverUrl,
            token = ctx.settings.bearerToken,
        )
    }
        .getOrNull()
    val cursor = parseSyncSeqCursor(ctx.settings.lastPeerSyncCursor)
    if (snapshot == null || snapshot.syncSeq < cursor) return null
    val sortedPairs = extractSortedUniquePairs(snapshot)
    val computedDigest = computeMembershipsDigest(sortedPairs)
    return if (computedDigest.equals(snapshot.digest, ignoreCase = true)) {
        ValidatedSnapshot(
            syncSeq = snapshot.syncSeq,
            digest = snapshot.digest,
            sortedPairs = sortedPairs,
        )
    } else {
        null
    }
}

private data class PrePrunePullOutcome(
    val effectiveServerPairs: Set<Pair<String, String>>,
    val didFullPull: Boolean,
    val shouldAbortPrune: Boolean,
)

private suspend fun runPullThenPrune(
    ctx: ReconcileContext,
    snapshot: ValidatedSnapshot,
): MemberReconcileOutcome {
    val pullOutcome = pullMissingBeforePrune(ctx, snapshot)
    if (pullOutcome.shouldAbortPrune) {
        return MemberReconcileOutcome(ranPullResync = pullOutcome.didFullPull)
    }
    var didFullPull = pullOutcome.didFullPull
    val pruneResult = applyPruneInTx(ctx, pullOutcome.effectiveServerPairs, snapshot.digest)
    if (pruneResult.clearedDanglingGenerator && !didFullPull) {
        ctx.hooks.onFullPullResync()
        didFullPull = true
    }
    return MemberReconcileOutcome(
        prunedCount = pruneResult.prunedCount,
        ranPullResync = didFullPull,
    )
}

private suspend fun pullMissingBeforePrune(
    ctx: ReconcileContext,
    snapshot: ValidatedSnapshot,
): PrePrunePullOutcome {
    val cursor = parseSyncSeqCursor(ctx.settings.lastPeerSyncCursor)
    var effectivePairs: Set<Pair<String, String>> = snapshot.sortedPairs.toHashSet()
    if (!hasMissingServerPairs(ctx.dao, effectivePairs)) {
        return PrePrunePullOutcome(effectivePairs, didFullPull = false, shouldAbortPrune = false)
    }
    if (snapshot.syncSeq > cursor) {
        val delta = ctx.hooks.onDeltaCatchup(cursor)
        if (delta.syncSeq > snapshot.syncSeq) {
            return PrePrunePullOutcome(effectivePairs, didFullPull = false, shouldAbortPrune = true)
        }
        effectivePairs = remapPairs(effectivePairs, delta.idRemap)
    }
    val needsFullPull = hasMissingServerPairs(ctx.dao, effectivePairs)
    var shouldAbort = false
    if (needsFullPull) {
        val pull = ctx.hooks.onFullPullResync()
        shouldAbort = !pull.caughtUp || pull.syncSeq > snapshot.syncSeq
        if (!shouldAbort) {
            effectivePairs = remapPairs(effectivePairs, pull.idRemap)
        }
    }
    return PrePrunePullOutcome(
        effectiveServerPairs = effectivePairs,
        didFullPull = needsFullPull,
        shouldAbortPrune = shouldAbort,
    )
}

private suspend fun applyPruneInTx(
    ctx: ReconcileContext,
    effectiveServerPairs: Set<Pair<String, String>>,
    snapshotDigest: String,
): PruneApplyResult =
    ctx.writeLock.withWriteTx(ctx.dao) {
        val resolvedServerPairs = resolveWithLocalRedirects(ctx.dao, effectiveServerPairs)
        val freshRows = ctx.dao.getSyncManualMemberships().filter(::isSyncableDigestRow)
        val prunedPairs = HashSet<Pair<String, String>>()
        val survivingRows = ArrayList<SyncCollectionMembershipDigestRow>(freshRows.size)
        for (row in freshRows) {
            val key = row.collectionId to row.entryId
            val isProtected = row.isMembershipDirty || row.isCollectionDirty
            if (!isProtected && key !in resolvedServerPairs) {
                ctx.dao.deleteCollectionEntry(row.collectionId, row.entryId)
                prunedPairs.add(key)
            } else {
                survivingRows.add(row)
            }
        }
        val clearedDanglingGenerator = clearDanglingGeneratorsInTx(ctx.dao, prunedPairs)
        val finalDigest = computeMembershipsDigest(survivingRows.toIdPairs())
        if (finalDigest.equals(snapshotDigest, ignoreCase = true)) {
            ctx.dao.deleteLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR)
        } else {
            ctx.dao.upsertLocalSyncFlag(
                LocalSyncFlagEntity(FLAG_RECONCILED_MEMBER_PAIR, "$snapshotDigest:$finalDigest")
            )
        }
        PruneApplyResult(
            prunedCount = prunedPairs.size,
            clearedDanglingGenerator = clearedDanglingGenerator,
            finalDigest = finalDigest,
        )
    }

private suspend fun clearDanglingGeneratorsInTx(
    dao: RocheDao,
    prunedPairs: Set<Pair<String, String>>,
): Boolean {
    if (prunedPairs.isEmpty()) return false
    var cleared = false
    for (gen in dao.getAllCollectionGenerators()) {
        val currentId = gen.currentEntryId?.trim().orEmpty()
        val genPair = gen.collectionId to currentId
        if (!gen.isLocalDirty && currentId.isNotEmpty() && genPair in prunedPairs) {
            dao.upsertCollectionGenerator(
                gen.copy(currentEntryId = null, drawnAt = null, isLocalDirty = false)
            )
            cleared = true
        }
    }
    return cleared
}

private suspend fun hasMissingServerPairs(
    dao: RocheDao,
    serverPairs: Set<Pair<String, String>>,
): Boolean {
    val resolvedServerPairs = resolveWithLocalRedirects(dao, serverPairs)
    val localPairs =
        dao.getSyncManualMemberships().filter(::isSyncableDigestRow).mapTo(HashSet()) {
            it.collectionId to it.entryId
        }
    val dirtyMemberKeys =
        dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_COLLECTION_ENTRY).toHashSet()
    val dirtyEntryKeys = dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_ENTRY).toHashSet()
    return resolvedServerPairs.any { pair ->
        pair !in localPairs &&
            collectionEntryNaturalKey(pair.first, pair.second) !in dirtyMemberKeys &&
            pair.first !in dirtyEntryKeys &&
            pair.second !in dirtyEntryKeys
    }
}

private suspend fun resolveWithLocalRedirects(
    dao: RocheDao,
    pairs: Set<Pair<String, String>>,
): Set<Pair<String, String>> {
    if (pairs.isEmpty()) return pairs
    val redirects = MergeRedirectIndex.load(dao)
    return pairs.mapTo(HashSet(pairs.size)) { (colId, entryId) ->
        redirects.resolve(colId) to redirects.resolve(entryId)
    }
}

private suspend fun hasDirtyTombstones(dao: RocheDao): Boolean =
    dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_COLLECTION_ENTRY).isNotEmpty() ||
        dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_ENTRY).isNotEmpty()

private suspend fun clearReconciledFlagIfSet(ctx: ReconcileContext) {
    if (ctx.dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR) != null) {
        ctx.writeLock.withWriteTx(ctx.dao) {
            ctx.dao.deleteLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR)
        }
    }
}

private fun extractSortedUniquePairs(
    snapshot: SyncCollectionMembershipsSnapshotDto
): List<Pair<String, String>> {
    val unique = LinkedHashSet<Pair<String, String>>()
    for (group in snapshot.collections) {
        val colId = group.collectionId.trim()
        if (colId.isNotEmpty()) {
            for (rawEntryId in group.entryIds) {
                val entryId = rawEntryId.trim()
                if (entryId.isNotEmpty()) {
                    unique.add(colId to entryId)
                }
            }
        }
    }
    return unique.sortedWith(PAIR_UTF8_COMPARATOR)
}

private fun remapPairs(
    pairs: Set<Pair<String, String>>,
    idRemap: Map<String, String>,
): Set<Pair<String, String>> {
    if (idRemap.isEmpty()) return pairs
    return pairs.mapTo(HashSet(pairs.size)) { (colId, entryId) ->
        (idRemap[colId] ?: colId) to (idRemap[entryId] ?: entryId)
    }
}

internal fun isSyncableDigestRow(row: SyncCollectionMembershipDigestRow): Boolean {
    val rawUrl = row.entryUrl?.trim().orEmpty()
    return rawUrl.isEmpty() || isSyncableItemUrl(rawUrl)
}

private fun List<SyncCollectionMembershipDigestRow>.toIdPairs(): List<Pair<String, String>> = map {
    it.collectionId to it.entryId
}
