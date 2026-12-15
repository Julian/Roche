package com.grayvines.roche.data.sync

import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isSyncableTombstone
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SyncCollectionMembershipDigestRow
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.SyncCollectionMembershipsSnapshotDto
import com.grayvines.roche.data.settings.Settings
import uniffi.roche_core_ffi.FfiMembershipPair
import uniffi.roche_core_ffi.canonicalizeAndDigestMemberships

internal const val FLAG_RECONCILED_MEMBER_PAIR = "reconciled_member_digest_pair"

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
    val pairs: Set<Pair<String, String>>,
)

private data class PruneApplyResult(
    val prunedCount: Int,
    val clearedDanglingGenerator: Boolean,
    val finalDigest: String,
)

/**
 * Computes the canonical lowercase SHA-256 hex digest over `(collectionId, entryId)` pairs by
 * trimming whitespace, dropping blanks, sorting in UTF-8 binary order, and deduplicating via
 * `roche_core::identity::canonicalize_and_digest_memberships`.
 */
internal fun computeMembershipsDigest(pairs: List<Pair<String, String>>): String =
    canonicalizeAndDigestMemberships(
        pairs.map { (collectionId, entryId) -> FfiMembershipPair(collectionId, entryId) }
    )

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
    val syncableRows = loadSyncableDigestRows(ctx.dao)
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
    val uniquePairs = extractUniquePairs(snapshot)
    val computedDigest = computeMembershipsDigest(uniquePairs.toList())
    return if (computedDigest.equals(snapshot.digest, ignoreCase = true)) {
        ValidatedSnapshot(syncSeq = snapshot.syncSeq, digest = snapshot.digest, pairs = uniquePairs)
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
        didFullPull = ctx.hooks.onFullPullResync().let { true }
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
    var effectivePairs: Set<Pair<String, String>> = snapshot.pairs.toHashSet()
    if (!hasMissingServerPairs(ctx.dao, effectivePairs)) {
        return PrePrunePullOutcome(effectivePairs, didFullPull = false, shouldAbortPrune = false)
    }
    if (snapshot.syncSeq > cursor) {
        val delta = ctx.hooks.onDeltaCatchup(cursor)
        if (!delta.caughtUp || delta.syncSeq > snapshot.syncSeq) {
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
        val freshRows = loadSyncableDigestRows(ctx.dao)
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
    val localPairs = loadSyncableDigestRows(dao).mapTo(HashSet()) { it.collectionId to it.entryId }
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
    dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_COLLECTION_ENTRY).any {
        isSyncableTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, it)
    } ||
        dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_ENTRY).any {
            isSyncableTombstone(TOMBSTONE_ENTITY_ENTRY, it)
        }

private suspend fun clearReconciledFlagIfSet(ctx: ReconcileContext) {
    if (ctx.dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR) != null) {
        ctx.writeLock.withWriteTx(ctx.dao) {
            ctx.dao.deleteLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR)
        }
    }
}

private fun extractUniquePairs(
    snapshot: SyncCollectionMembershipsSnapshotDto
): Set<Pair<String, String>> {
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
    return unique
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

private suspend fun loadSyncableDigestRows(dao: RocheDao): List<SyncCollectionMembershipDigestRow> {
    val feedSources = dao.getAllFeedSources()
    val nonPublicFeedIds =
        feedSources
            .filterNot { isSyncablePublicUrl(it.feedUrl) }
            .mapTo(HashSet()) { it.collectionId }
    return dao.getSyncManualMemberships().filter { row ->
        isSyncableDigestRow(row, nonPublicFeedIds)
    }
}

internal fun isSyncableDigestRow(
    row: SyncCollectionMembershipDigestRow,
    nonPublicFeedIds: Set<String> = emptySet(),
): Boolean =
    !isLocalPdfUrl(row.entryUrl) &&
        row.collectionId !in nonPublicFeedIds &&
        row.entryId !in nonPublicFeedIds

private fun List<SyncCollectionMembershipDigestRow>.toIdPairs(): List<Pair<String, String>> = map {
    it.collectionId to it.entryId
}
