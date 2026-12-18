package com.grayvines.roche.data.sync

import com.grayvines.roche.core.RocheLog
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.isLocalPdfUrl
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.isSyncableTombstone
import com.grayvines.roche.core.runSuspendCatching
import com.grayvines.roche.data.catalog.CatalogSyncPort
import com.grayvines.roche.data.local.DbWriteLock
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.SyncCollectionMembershipDigestRow
import com.grayvines.roche.data.remote.RocheServerApi
import com.grayvines.roche.data.remote.SyncCollectionMembershipsSnapshotDto
import com.grayvines.roche.data.remote.SyncMembershipRepairPairDto
import com.grayvines.roche.data.remote.SyncMembershipRepairRequestDto
import com.grayvines.roche.data.remote.toPeerSyncResponseDto
import com.grayvines.roche.data.settings.Settings
import java.util.Locale
import uniffi.roche_core_ffi.FfiMembershipPair
import uniffi.roche_core_ffi.canonicalizeAndDigestMemberships

internal const val FLAG_RECONCILED_MEMBER_PAIR = "reconciled_member_digest_pair"
internal const val FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL = "reconciled_member_cooldown_until_ms"
internal const val MAX_TARGETED_REPAIR_PAIRS = 2_000
internal const val REPAIR_PAIR_CHUNK_SIZE = 500
internal const val REPAIR_GENERATOR_CHUNK_SIZE = 200
internal const val ANTI_ENTROPY_COOLDOWN_MS = 15L * 60L * 1_000L
private const val ANTI_ENTROPY_LOG_TAG = "AntiEntropy"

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
    val catalogStore: CatalogSyncPort? = null,
    val clockMs: () -> Long = System::currentTimeMillis,
)

internal data class MemberReconcileOutcome(
    val prunedCount: Int = 0,
    val ranPullResync: Boolean = false,
    val usedTargetedRepair: Boolean = false,
)

private data class ValidatedSnapshot(
    val syncSeq: Long,
    val digest: String,
    val pairs: Set<Pair<String, String>>,
)

private data class PruneApplyResult(
    val prunedCount: Int,
    val clearedDanglingGeneratorIds: List<String>,
)

private sealed interface TargetedRepairResult {
    data class Repaired(val idRemap: Map<String, String>, val maxSyncSeq: Long) :
        TargetedRepairResult

    data object EndpointUnsupported : TargetedRepairResult

    data object Failed : TargetedRepairResult
}

private data class MissingRecoveryOutcome(
    val idRemap: Map<String, String>,
    val observedMaxSyncSeq: Long,
    val initialMissingCount: Int,
    val usedTargetedRepair: Boolean,
    val didFullPull: Boolean,
    val aborted: Boolean,
)

private data class GeneratorRepairOutcome(
    val usedTargetedRepair: Boolean = false,
    val didFullPull: Boolean = false,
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
    val normalizedDigest = serverDigest.trim().lowercase(Locale.ROOT)
    if (normalizedDigest.isEmpty()) return MemberReconcileOutcome()
    if (!shouldFetchSnapshot(ctx, normalizedDigest)) return MemberReconcileOutcome()
    val minCursor = parseSyncSeqCursor(ctx.settings.lastPeerSyncCursor)
    val snapshot = fetchValidatedSnapshot(ctx, minCursor) ?: return MemberReconcileOutcome()
    return runRecoveryThenPrune(ctx, snapshot)
}

private suspend fun shouldFetchSnapshot(ctx: ReconcileContext, normalizedDigest: String): Boolean {
    val syncableRows = loadSyncableDigestRows(ctx.dao)
    val hasPendingLocalEdits =
        syncableRows.any { it.isMembershipDirty || it.isCollectionDirty } ||
            hasDirtyTombstones(ctx.dao)
    if (hasPendingLocalEdits) return false
    val localDigest = computeMembershipsDigest(syncableRows.toIdPairs()).lowercase(Locale.ROOT)
    return if (localDigest == normalizedDigest) {
        clearReconciledFlagsIfSet(ctx)
        false
    } else {
        isMismatchEligibleForSnapshot(ctx, normalizedDigest, localDigest)
    }
}

private suspend fun isMismatchEligibleForSnapshot(
    ctx: ReconcileContext,
    serverDigest: String,
    localDigest: String,
): Boolean {
    val attemptKey = "$serverDigest:$localDigest"
    val storedPair = ctx.dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR)
    if (storedPair?.equals(attemptKey, ignoreCase = true) == true) return false
    val cooldownUntil =
        ctx.dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL)?.toLongOrNull() ?: 0L
    val nowMs = ctx.clockMs()
    return nowMs >= cooldownUntil || cooldownUntil - nowMs > ANTI_ENTROPY_COOLDOWN_MS
}

private suspend fun fetchValidatedSnapshot(
    ctx: ReconcileContext,
    minSyncSeq: Long,
): ValidatedSnapshot? {
    val snapshot = runSuspendCatching {
        ctx.serverApi.fetchMembershipSnapshot(
            serverUrl = ctx.settings.serverUrl,
            token = ctx.settings.bearerToken,
        )
    }
        .getOrNull()
    if (snapshot == null || snapshot.syncSeq < minSyncSeq) return null
    val normalizedDigest = snapshot.digest.trim().lowercase(Locale.ROOT)
    val uniquePairs = extractUniquePairs(snapshot)
    val computedDigest = computeMembershipsDigest(uniquePairs.toList()).lowercase(Locale.ROOT)
    return if (computedDigest == normalizedDigest) {
        ValidatedSnapshot(
            syncSeq = snapshot.syncSeq,
            digest = normalizedDigest,
            pairs = uniquePairs,
        )
    } else {
        null
    }
}

private suspend fun runRecoveryThenPrune(
    ctx: ReconcileContext,
    snapshot: ValidatedSnapshot,
): MemberReconcileOutcome {
    val recovery = recoverMissingPairs(ctx, snapshot)
    return if (recovery.aborted) {
        setAntiEntropyCooldown(ctx)
        RocheLog.warn(
            ANTI_ENTROPY_LOG_TAG,
            formatReconcileDiag(
                status = "aborted",
                missing = recovery.initialMissingCount,
                usedTargetedRepair = recovery.usedTargetedRepair,
                didFullPull = recovery.didFullPull,
            ),
        )
        MemberReconcileOutcome(
            ranPullResync = recovery.didFullPull,
            usedTargetedRepair = recovery.usedTargetedRepair,
        )
    } else {
        resolveSnapshotAndFinalizePrune(ctx, snapshot, recovery)
    }
}

private suspend fun recoverMissingPairs(
    ctx: ReconcileContext,
    snapshot: ValidatedSnapshot,
): MissingRecoveryOutcome {
    val cursor = parseSyncSeqCursor(ctx.settings.lastPeerSyncCursor)
    val initialMissing = findMissingServerPairs(ctx.dao, snapshot.pairs, emptyMap())
    return if (initialMissing.isEmpty()) {
        MissingRecoveryOutcome(
            idRemap = emptyMap(),
            observedMaxSyncSeq = cursor,
            initialMissingCount = 0,
            usedTargetedRepair = false,
            didFullPull = false,
            aborted = false,
        )
    } else {
        recoverNonEmptyMissingPairs(ctx, snapshot, cursor, initialMissing)
    }
}

private suspend fun recoverNonEmptyMissingPairs(
    ctx: ReconcileContext,
    snapshot: ValidatedSnapshot,
    cursor: Long,
    initialMissing: List<Pair<String, String>>,
): MissingRecoveryOutcome {
    val accumulatedRemap = HashMap<String, String>()
    var observedMaxSeq = cursor
    var remainingMissing = initialMissing
    if (snapshot.syncSeq > cursor) {
        val delta = ctx.hooks.onDeltaCatchup(cursor)
        if (!delta.caughtUp) {
            return MissingRecoveryOutcome(
                idRemap = accumulatedRemap,
                observedMaxSyncSeq = maxOf(observedMaxSeq, delta.syncSeq),
                initialMissingCount = initialMissing.size,
                usedTargetedRepair = false,
                didFullPull = false,
                aborted = true,
            )
        }
        mergeIdRemaps(accumulatedRemap, delta.idRemap)
        observedMaxSeq = maxOf(observedMaxSeq, delta.syncSeq)
        remainingMissing = findMissingServerPairs(ctx.dao, snapshot.pairs, accumulatedRemap)
    }
    return if (remainingMissing.isEmpty()) {
        MissingRecoveryOutcome(
            idRemap = accumulatedRemap,
            observedMaxSyncSeq = observedMaxSeq,
            initialMissingCount = initialMissing.size,
            usedTargetedRepair = false,
            didFullPull = false,
            aborted = false,
        )
    } else {
        repairOrFullPullMissingPairs(
            ctx = ctx,
            missingPairs = remainingMissing,
            initialMissingCount = initialMissing.size,
            minSyncSeq = snapshot.syncSeq,
            accumulatedRemap = accumulatedRemap,
            observedMaxSeq = observedMaxSeq,
        )
    }
}

private suspend fun repairOrFullPullMissingPairs(
    ctx: ReconcileContext,
    missingPairs: List<Pair<String, String>>,
    initialMissingCount: Int,
    minSyncSeq: Long,
    accumulatedRemap: MutableMap<String, String>,
    observedMaxSeq: Long,
): MissingRecoveryOutcome {
    val targetedResult =
        if (missingPairs.size <= MAX_TARGETED_REPAIR_PAIRS) {
            attemptTargetedPairRepair(ctx, missingPairs, minSyncSeq)
        } else {
            TargetedRepairResult.EndpointUnsupported
        }
    return when (targetedResult) {
        is TargetedRepairResult.Repaired -> {
            mergeIdRemaps(accumulatedRemap, targetedResult.idRemap)
            MissingRecoveryOutcome(
                idRemap = accumulatedRemap,
                observedMaxSyncSeq = maxOf(observedMaxSeq, targetedResult.maxSyncSeq),
                initialMissingCount = initialMissingCount,
                usedTargetedRepair = true,
                didFullPull = false,
                aborted = false,
            )
        }
        TargetedRepairResult.Failed -> {
            MissingRecoveryOutcome(
                idRemap = accumulatedRemap,
                observedMaxSyncSeq = observedMaxSeq,
                initialMissingCount = initialMissingCount,
                usedTargetedRepair = false,
                didFullPull = false,
                aborted = true,
            )
        }
        TargetedRepairResult.EndpointUnsupported -> {
            val pull = ctx.hooks.onFullPullResync()
            mergeIdRemaps(accumulatedRemap, pull.idRemap)
            MissingRecoveryOutcome(
                idRemap = accumulatedRemap,
                observedMaxSyncSeq = maxOf(observedMaxSeq, pull.syncSeq),
                initialMissingCount = initialMissingCount,
                usedTargetedRepair = false,
                didFullPull = true,
                aborted = !pull.caughtUp,
            )
        }
    }
}

private suspend fun resolveSnapshotAndFinalizePrune(
    ctx: ReconcileContext,
    initialSnapshot: ValidatedSnapshot,
    recovery: MissingRecoveryOutcome,
): MemberReconcileOutcome {
    val serverAdvanced = recovery.observedMaxSyncSeq > initialSnapshot.syncSeq
    val preRefetchExtraCount =
        if (serverAdvanced) {
            countExtraLocalPairs(ctx.dao, initialSnapshot.pairs, recovery.idRemap)
        } else {
            null
        }
    val needsFreshSnapshot = preRefetchExtraCount != null && preRefetchExtraCount > 0
    val activeSnapshot =
        if (needsFreshSnapshot) {
            fetchValidatedSnapshot(ctx, minSyncSeq = recovery.observedMaxSyncSeq)
        } else {
            initialSnapshot
        }
    return if (activeSnapshot == null) {
        setAntiEntropyCooldown(ctx)
        RocheLog.warn(
            ANTI_ENTROPY_LOG_TAG,
            formatReconcileDiag(
                status = "deferred",
                missing = recovery.initialMissingCount,
                usedTargetedRepair = recovery.usedTargetedRepair,
                didFullPull = recovery.didFullPull,
                extra = preRefetchExtraCount,
            ),
        )
        MemberReconcileOutcome(
            ranPullResync = recovery.didFullPull,
            usedTargetedRepair = recovery.usedTargetedRepair,
        )
    } else {
        finalizePruneAndGenerators(ctx, activeSnapshot, recovery)
    }
}

private suspend fun finalizePruneAndGenerators(
    ctx: ReconcileContext,
    activeSnapshot: ValidatedSnapshot,
    recovery: MissingRecoveryOutcome,
): MemberReconcileOutcome {
    val allowDelete = recovery.observedMaxSyncSeq <= activeSnapshot.syncSeq
    val pruneResult =
        applyPruneInTx(
            ctx = ctx,
            rawServerPairs = activeSnapshot.pairs,
            idRemap = recovery.idRemap,
            snapshotDigest = activeSnapshot.digest,
            allowDelete = allowDelete,
        )
    val generatorOutcome =
        repairDanglingGeneratorsIfNeeded(
            ctx = ctx,
            clearedGeneratorIds = pruneResult.clearedDanglingGeneratorIds,
            minSyncSeq = activeSnapshot.syncSeq,
            didFullPull = recovery.didFullPull,
        )
    val finalUsedTargetedRepair = recovery.usedTargetedRepair || generatorOutcome.usedTargetedRepair
    val finalDidFullPull = recovery.didFullPull || generatorOutcome.didFullPull
    RocheLog.info(
        ANTI_ENTROPY_LOG_TAG,
        formatReconcileDiag(
            status = "complete",
            missing = recovery.initialMissingCount,
            usedTargetedRepair = finalUsedTargetedRepair,
            didFullPull = finalDidFullPull,
            extra = pruneResult.prunedCount,
            pruned = pruneResult.prunedCount,
        ),
    )
    return MemberReconcileOutcome(
        prunedCount = pruneResult.prunedCount,
        ranPullResync = finalDidFullPull,
        usedTargetedRepair = finalUsedTargetedRepair,
    )
}

private fun formatReconcileDiag(
    status: String,
    missing: Int,
    usedTargetedRepair: Boolean,
    didFullPull: Boolean,
    extra: Int? = null,
    pruned: Int? = null,
): String =
    listOfNotNull(
            "Membership reconcile $status: missing=$missing",
            extra?.let { "extra=$it" },
            pruned?.let { "pruned=$it" },
            "usedTargetedRepair=$usedTargetedRepair",
            "didFullPull=$didFullPull",
        )
        .joinToString(", ")

private suspend fun repairDanglingGeneratorsIfNeeded(
    ctx: ReconcileContext,
    clearedGeneratorIds: List<String>,
    minSyncSeq: Long,
    didFullPull: Boolean,
): GeneratorRepairOutcome {
    if (clearedGeneratorIds.isEmpty() || didFullPull) return GeneratorRepairOutcome()
    return when (attemptTargetedGeneratorRepair(ctx, clearedGeneratorIds, minSyncSeq)) {
        is TargetedRepairResult.Repaired -> {
            GeneratorRepairOutcome(usedTargetedRepair = true)
        }
        TargetedRepairResult.EndpointUnsupported -> {
            val pull = ctx.hooks.onFullPullResync()
            if (!pull.caughtUp) {
                setAntiEntropyCooldown(ctx)
            }
            GeneratorRepairOutcome(didFullPull = true)
        }
        TargetedRepairResult.Failed -> {
            setAntiEntropyCooldown(ctx)
            GeneratorRepairOutcome()
        }
    }
}

private suspend fun attemptTargetedPairRepair(
    ctx: ReconcileContext,
    missingPairs: List<Pair<String, String>>,
    minSyncSeq: Long,
): TargetedRepairResult =
    executeRepairChunks(
        ctx = ctx,
        requests =
            missingPairs.chunked(REPAIR_PAIR_CHUNK_SIZE).map { chunk ->
                SyncMembershipRepairRequestDto(
                    pairs =
                        chunk.map { (colId, entryId) ->
                            SyncMembershipRepairPairDto(collectionId = colId, entryId = entryId)
                        }
                )
            },
        minSyncSeq = minSyncSeq,
        allowLocalAutoAdvanceOnLastChunk = false,
    )

private suspend fun attemptTargetedGeneratorRepair(
    ctx: ReconcileContext,
    generatorCollectionIds: List<String>,
    minSyncSeq: Long,
): TargetedRepairResult =
    executeRepairChunks(
        ctx = ctx,
        requests =
            generatorCollectionIds.chunked(REPAIR_GENERATOR_CHUNK_SIZE).map { chunk ->
                SyncMembershipRepairRequestDto(generatorCollectionIds = chunk)
            },
        minSyncSeq = minSyncSeq,
        allowLocalAutoAdvanceOnLastChunk = true,
    )

private suspend fun executeRepairChunks(
    ctx: ReconcileContext,
    requests: List<SyncMembershipRepairRequestDto>,
    minSyncSeq: Long,
    allowLocalAutoAdvanceOnLastChunk: Boolean,
): TargetedRepairResult {
    val accumulatedRemap = HashMap<String, String>()
    var maxRepairSeq = 0L
    val lastIndex = requests.lastIndex
    for ((index, request) in requests.withIndex()) {
        val hasMore = !allowLocalAutoAdvanceOnLastChunk || index < lastIndex
        val step = executeRepairChunk(ctx, request, minSyncSeq, hasMore)
        if (step !is TargetedRepairResult.Repaired) return step
        mergeIdRemaps(accumulatedRemap, step.idRemap)
        maxRepairSeq = maxOf(maxRepairSeq, step.maxSyncSeq)
    }
    return TargetedRepairResult.Repaired(idRemap = accumulatedRemap, maxSyncSeq = maxRepairSeq)
}

private suspend fun executeRepairChunk(
    ctx: ReconcileContext,
    request: SyncMembershipRepairRequestDto,
    minSyncSeq: Long,
    hasMore: Boolean,
): TargetedRepairResult {
    val callResult = runSuspendCatching {
        ctx.serverApi.repairMembershipSnapshot(
            serverUrl = ctx.settings.serverUrl,
            token = ctx.settings.bearerToken,
            request = request,
        )
    }
    val err = callResult.exceptionOrNull()
    val response = callResult.getOrNull()
    return when {
        err != null -> {
            RocheLog.warn(ANTI_ENTROPY_LOG_TAG, "Targeted membership repair request failed", err)
            TargetedRepairResult.Failed
        }
        response == null -> {
            TargetedRepairResult.EndpointUnsupported
        }
        response.syncSeq < minSyncSeq -> {
            RocheLog.warn(
                ANTI_ENTROPY_LOG_TAG,
                "Targeted membership repair returned stale sync_seq=${response.syncSeq} < $minSyncSeq",
            )
            TargetedRepairResult.Failed
        }
        else -> {
            val remap =
                reconcilePeerSyncResponse(
                    dao = ctx.dao,
                    response = response.toPeerSyncResponseDto(hasMore = hasMore),
                    writeLock = ctx.writeLock,
                    localPeerId = ctx.settings.peerId,
                    catalogStore = ctx.catalogStore,
                )
            TargetedRepairResult.Repaired(idRemap = remap, maxSyncSeq = response.syncSeq)
        }
    }
}

private suspend fun applyPruneInTx(
    ctx: ReconcileContext,
    rawServerPairs: Set<Pair<String, String>>,
    idRemap: Map<String, String>,
    snapshotDigest: String,
    allowDelete: Boolean,
): PruneApplyResult =
    ctx.writeLock.withWriteTx(ctx.dao) {
        val freshRows = loadSyncableDigestRows(ctx.dao)
        val prunedPairs = HashSet<Pair<String, String>>()
        val survivingRows =
            if (allowDelete) {
                pruneExtraRowsInTx(ctx.dao, freshRows, rawServerPairs, idRemap, prunedPairs)
            } else {
                freshRows
            }
        val clearedGeneratorIds = clearDanglingGeneratorsInTx(ctx.dao, prunedPairs)
        val finalDigest = computeMembershipsDigest(survivingRows.toIdPairs())
        persistReconcileFlagsInTx(ctx.dao, snapshotDigest, finalDigest)
        PruneApplyResult(
            prunedCount = prunedPairs.size,
            clearedDanglingGeneratorIds = clearedGeneratorIds,
        )
    }

private suspend fun pruneExtraRowsInTx(
    dao: RocheDao,
    freshRows: List<SyncCollectionMembershipDigestRow>,
    rawServerPairs: Set<Pair<String, String>>,
    idRemap: Map<String, String>,
    prunedPairs: MutableSet<Pair<String, String>>,
): List<SyncCollectionMembershipDigestRow> {
    val resolvedServerPairs = resolveEffectivePairs(dao, rawServerPairs, idRemap)
    val survivingRows = ArrayList<SyncCollectionMembershipDigestRow>(freshRows.size)
    for (row in freshRows) {
        val key = row.collectionId to row.entryId
        val isProtected = row.isMembershipDirty || row.isCollectionDirty
        if (!isProtected && key !in resolvedServerPairs) {
            dao.deleteCollectionEntry(row.collectionId, row.entryId)
            prunedPairs.add(key)
        } else {
            survivingRows.add(row)
        }
    }
    return survivingRows
}

private suspend fun persistReconcileFlagsInTx(
    dao: RocheDao,
    snapshotDigest: String,
    finalDigest: String,
) {
    val normSnapshot = snapshotDigest.trim().lowercase(Locale.ROOT)
    val normFinal = finalDigest.trim().lowercase(Locale.ROOT)
    dao.deleteLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL)
    if (normFinal == normSnapshot) {
        dao.deleteLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR)
    } else {
        dao.upsertLocalSyncFlag(
            LocalSyncFlagEntity(FLAG_RECONCILED_MEMBER_PAIR, "$normSnapshot:$normFinal")
        )
    }
}

private suspend fun clearDanglingGeneratorsInTx(
    dao: RocheDao,
    prunedPairs: Set<Pair<String, String>>,
): List<String> {
    if (prunedPairs.isEmpty()) return emptyList()
    val clearedIds = ArrayList<String>()
    for (gen in dao.getAllCollectionGenerators()) {
        val currentId = gen.currentEntryId?.trim().orEmpty()
        val genPair = gen.collectionId to currentId
        if (!gen.isLocalDirty && currentId.isNotEmpty() && genPair in prunedPairs) {
            dao.upsertCollectionGenerator(
                gen.copy(currentEntryId = null, drawnAt = null, isLocalDirty = false)
            )
            clearedIds.add(gen.collectionId)
        }
    }
    return clearedIds
}

private suspend fun findMissingServerPairs(
    dao: RocheDao,
    rawServerPairs: Set<Pair<String, String>>,
    idRemap: Map<String, String>,
): List<Pair<String, String>> {
    if (rawServerPairs.isEmpty()) return emptyList()
    val redirects = loadCombinedRedirects(dao, idRemap)
    val localPairs = loadSyncableDigestRows(dao).mapTo(HashSet()) { it.collectionId to it.entryId }
    val dirtyMemberKeys =
        dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_COLLECTION_ENTRY).toHashSet()
    val dirtyEntryKeys = dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_ENTRY).toHashSet()
    val missing = ArrayList<Pair<String, String>>()
    for (rawPair in rawServerPairs) {
        val resolvedPair = redirects.resolve(rawPair.first) to redirects.resolve(rawPair.second)
        val blocked =
            isPairBlockedByDirtyTombstone(rawPair, resolvedPair, dirtyMemberKeys, dirtyEntryKeys)
        if (resolvedPair !in localPairs && !blocked) {
            missing.add(rawPair)
        }
    }
    return missing
}

private fun isPairBlockedByDirtyTombstone(
    rawPair: Pair<String, String>,
    resolvedPair: Pair<String, String>,
    dirtyMemberKeys: Set<String>,
    dirtyEntryKeys: Set<String>,
): Boolean {
    if (dirtyMemberKeys.isEmpty() && dirtyEntryKeys.isEmpty()) return false
    val resolvedKey = collectionEntryNaturalKey(resolvedPair.first, resolvedPair.second)
    val rawKey = collectionEntryNaturalKey(rawPair.first, rawPair.second)
    val memberBlocked = resolvedKey in dirtyMemberKeys || rawKey in dirtyMemberKeys
    val rawEntryBlocked = rawPair.first in dirtyEntryKeys || rawPair.second in dirtyEntryKeys
    val resolvedEntryBlocked =
        resolvedPair.first in dirtyEntryKeys || resolvedPair.second in dirtyEntryKeys
    return memberBlocked || rawEntryBlocked || resolvedEntryBlocked
}

private suspend fun countExtraLocalPairs(
    dao: RocheDao,
    rawServerPairs: Set<Pair<String, String>>,
    idRemap: Map<String, String>,
): Int {
    val resolvedServerPairs = resolveEffectivePairs(dao, rawServerPairs, idRemap)
    val localRows = loadSyncableDigestRows(dao)
    return localRows.count { row ->
        val isProtected = row.isMembershipDirty || row.isCollectionDirty
        val key = row.collectionId to row.entryId
        !isProtected && key !in resolvedServerPairs
    }
}

private suspend fun loadCombinedRedirects(
    dao: RocheDao,
    idRemap: Map<String, String>,
): MergeRedirectIndex {
    val dbRedirects = MergeRedirectIndex.load(dao)
    return if (idRemap.isEmpty()) {
        dbRedirects
    } else {
        dbRedirects.mergedWith(MergeRedirectIndex(idRemap))
    }
}

private suspend fun resolveEffectivePairs(
    dao: RocheDao,
    rawPairs: Set<Pair<String, String>>,
    idRemap: Map<String, String>,
): Set<Pair<String, String>> {
    if (rawPairs.isEmpty()) return rawPairs
    val redirects = loadCombinedRedirects(dao, idRemap)
    return if (redirects.isEmpty) {
        rawPairs
    } else {
        rawPairs.mapTo(HashSet(rawPairs.size)) { (colId, entryId) ->
            redirects.resolve(colId) to redirects.resolve(entryId)
        }
    }
}

private fun mergeIdRemaps(target: MutableMap<String, String>, incoming: Map<String, String>) {
    if (incoming.isEmpty()) return
    for (entry in target.entries) {
        incoming[entry.value]?.let { next -> entry.setValue(next) }
    }
    target.putAll(incoming)
}

private suspend fun hasDirtyTombstones(dao: RocheDao): Boolean =
    dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_COLLECTION_ENTRY).any {
        isSyncableTombstone(TOMBSTONE_ENTITY_COLLECTION_ENTRY, it)
    } ||
        dao.getDirtyTombstoneKeysByType(TOMBSTONE_ENTITY_ENTRY).any {
            isSyncableTombstone(TOMBSTONE_ENTITY_ENTRY, it)
        }

private suspend fun setAntiEntropyCooldown(ctx: ReconcileContext) {
    val untilMs = ctx.clockMs() + ANTI_ENTROPY_COOLDOWN_MS
    ctx.writeLock.withWriteTx(ctx.dao) {
        ctx.dao.upsertLocalSyncFlag(
            LocalSyncFlagEntity(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL, untilMs.toString())
        )
    }
}

private suspend fun clearReconciledFlagsIfSet(ctx: ReconcileContext) {
    val hasPair = ctx.dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR) != null
    val hasCooldown = ctx.dao.getLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL) != null
    if (hasPair || hasCooldown) {
        ctx.writeLock.withWriteTx(ctx.dao) {
            if (hasPair) ctx.dao.deleteLocalSyncFlag(FLAG_RECONCILED_MEMBER_PAIR)
            if (hasCooldown) ctx.dao.deleteLocalSyncFlag(FLAG_RECONCILED_MEMBER_COOLDOWN_UNTIL)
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
