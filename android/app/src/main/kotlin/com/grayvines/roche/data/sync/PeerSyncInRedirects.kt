package com.grayvines.roche.data.sync

import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.isLegacyWantCollectionId
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.MergeRedirectIndex
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.data.remote.SyncEntryRecordDto
import com.grayvines.roche.model.EntryKind
import uniffi.roche_core.EditMergeAuthority
import uniffi.roche_core_ffi.hlcClampIncomingTimestampIso

private data class ResolvedRedirectTarget(
    val effectiveTargetId: String,
    val liveTargetId: String?,
)

internal suspend fun foldIncomingAndDeferredMerges(
    txCtx: SyncTransactionContext,
    explicitMerges: List<Pair<String, String>>,
    mergeRedirects: MergeRedirectIndex,
    combinedRedirects: MergeRedirectIndex,
    arrivedIds: Set<String>,
) {
    val pendingFolds =
        collectPendingMergeFolds(
            explicitMerges = explicitMerges,
            mergeRedirects = mergeRedirects,
            combinedRedirects = combinedRedirects,
            arrivedIds = arrivedIds,
        )
    if (pendingFolds.isEmpty()) return
    val dao = txCtx.dao
    val foldCache = DuplicateFoldBatchCache(dao)
    val membershipTombstones = txCtx.tombstonesFor(TOMBSTONE_ENTITY_COLLECTION_ENTRY)
    var foldedAny = false
    for ((dupId, canonId) in pendingFolds) {
        if (canFoldDuplicateEntries(dao, dupId, canonId)) {
            foldMergedDuplicateInDao(
                dao = dao,
                dupId = dupId,
                canonId = canonId,
                nowIso = txCtx.nowIso,
                cache = foldCache,
                collectionEntryTombstones = membershipTombstones,
            )
            txCtx.refreshSpecIfLoaded(dupId)
            foldedAny = true
        }
    }
    if (foldedAny) {
        txCtx.invalidateComparisonOrderingRefIndex()
    }
}

private fun collectPendingMergeFolds(
    explicitMerges: List<Pair<String, String>>,
    mergeRedirects: MergeRedirectIndex,
    combinedRedirects: MergeRedirectIndex,
    arrivedIds: Set<String>,
): Map<String, String> {
    val pending = LinkedHashMap<String, String>()
    for ((dupId, rawCanonId) in explicitMerges) {
        val canonId = combinedRedirects.resolve(rawCanonId)
        if (canonId.isNotEmpty() && canonId != dupId) {
            pending[dupId] = canonId
        }
    }
    if (arrivedIds.isNotEmpty()) {
        for ((dupId, rawCanonId) in mergeRedirects.redirects) {
            val canonId = combinedRedirects.resolve(rawCanonId)
            val touchesArrived = canonId in arrivedIds || rawCanonId in arrivedIds
            if (touchesArrived && canonId != dupId && dupId !in pending) {
                pending[dupId] = canonId
            }
        }
    }
    return pending
}

private fun isProtectedOrLegacyRedirectTarget(id: String): Boolean =
    isProtectedSystemCollectionId(id) || isLegacyWantCollectionId(id)

private suspend fun resolveRedirectTarget(
    dao: RocheDao,
    rawDupId: String,
    rawTarget: String,
    ctx: IncomingEntriesMergeCtx,
): ResolvedRedirectTarget? {
    val mappedTarget = ctx.idRemap[rawTarget] ?: rawTarget
    if (isProtectedOrLegacyRedirectTarget(mappedTarget)) return null
    val rawTargetEntry = dao.getEntryById(mappedTarget)
    val liveTargetId = ctx.txCtx.followMergedId(mappedTarget)
    val brokenChain = rawTargetEntry != null && liveTargetId == null
    val effectiveTargetId = liveTargetId ?: mappedTarget
    val invalidTarget =
        brokenChain ||
            rawDupId == effectiveTargetId ||
            isProtectedOrLegacyRedirectTarget(effectiveTargetId)
    return if (invalidTarget) null else ResolvedRedirectTarget(effectiveTargetId, liveTargetId)
}

internal suspend fun mergePendingRedirectEntry(
    dao: RocheDao,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
): Pair<String, String>? {
    val rawTarget = rec.mergedIntoId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val rawDupId = rec.id.trim()
    if (
        rawDupId.isEmpty() ||
            isProtectedSystemCollectionId(rawDupId) ||
            isLegacyWantCollectionId(rawDupId)
    ) {
        return null
    }
    val entryHlc = ctx.txCtx.resolveHlc(rec.hlc, rec.updatedAt ?: rec.createdAt)
    return if (isSuppressedByTombstone(rec, entryHlc, ctx.txCtx)) {
        ctx.suppressedEntryIds.add(rawDupId)
        null
    } else {
        resolveRedirectTarget(dao, rawDupId, rawTarget, ctx)?.let { resolved ->
            val existingDup = dao.getEntryById(rawDupId)
            if (existingDup != null) {
                applyMergeToExistingEntry(
                    dao,
                    existingDup,
                    resolved.liveTargetId,
                    entryHlc,
                    rec,
                    ctx,
                )
            } else {
                insertNewRedirectStub(dao, rawDupId, resolved, entryHlc, rec, ctx)
            }
        }
    }
}

private suspend fun applyMergeToExistingEntry(
    dao: RocheDao,
    existingDup: EntryEntity,
    liveTargetId: String?,
    entryHlc: String,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
): Pair<String, String>? {
    if (!existingDup.mergedIntoId.isNullOrBlank()) {
        return liveTargetId?.takeIf { existingDup.mergedIntoId == it }?.let { existingDup.id to it }
    }
    val eligibleTargetId =
        if (liveTargetId != null && compareHlc(entryHlc, existingDup.hlc) >= 0) {
            liveTargetId
        } else {
            return null
        }
    val targetEntry = dao.getEntryById(eligibleTargetId) ?: return null
    val dupIsCollection = EntryKind.fromWireValue(existingDup.kind) == EntryKind.COLLECTION
    val sameDomain =
        dupIsCollection == (EntryKind.fromWireValue(targetEntry.kind) == EntryKind.COLLECTION)
    val canMerge = sameDomain && isMergeableSpecPair(dao, existingDup.id, targetEntry.id)
    return if (!canMerge) {
        null
    } else {
        val clampedUpdatedAt =
            hlcClampIncomingTimestampIso(rec.updatedAt, ctx.txCtx.nowMs) ?: ctx.txCtx.nowIso
        val updated =
            existingDup.copy(
                mergedIntoId = targetEntry.id,
                updatedAt = clampedUpdatedAt,
                hlc = maxHlc(entryHlc, existingDup.hlc),
                isLocalDirty = false,
            )
        upsertEntryDirect(
            dao = dao,
            entity = updated,
            existing = existingDup,
            txCtx = ctx.txCtx,
            preserveNullUrlMatchKey = existingDup.urlMatchKey == null,
        )
        ctx.txCtx.pullAppliedChanges?.recordMerge(existingDup.id, targetEntry.id)
        ctx.txCtx.onEntryUpserted(updated.id)
        mergeIncomingIdentifiersInDao(
            dao = dao,
            mergedEntry = updated,
            rec = rec,
            existingEntry = existingDup,
            editAuthority = EditMergeAuthority.UNEDITED,
            idRemap = ctx.idRemap,
        )
        existingDup.id to targetEntry.id
    }
}

private suspend fun isCompatibleNewRedirectTarget(
    dao: RocheDao,
    resolvedKind: EntryKind,
    liveTargetId: String,
): Boolean {
    val targetEntry = dao.getEntryById(liveTargetId) ?: return false
    val incomingIsCollection = resolvedKind == EntryKind.COLLECTION
    val sameDomain =
        incomingIsCollection == (EntryKind.fromWireValue(targetEntry.kind) == EntryKind.COLLECTION)
    val targetSpec = if (sameDomain) dao.getCollectionSpecById(liveTargetId) else null
    val specCompatible =
        if (resolvedKind == EntryKind.COLLECTION) {
            targetSpec == null ||
                !targetSpec.isDynamic && targetSpec.role !in PROTECTED_TOMBSTONE_ROLES
        } else {
            targetSpec == null
        }
    return sameDomain && specCompatible
}

private suspend fun insertNewRedirectStub(
    dao: RocheDao,
    rawDupId: String,
    resolved: ResolvedRedirectTarget,
    entryHlc: String,
    rec: SyncEntryRecordDto,
    ctx: IncomingEntriesMergeCtx,
): Pair<String, String>? {
    val resolvedKind = EntryKind.fromWireValue(rec.kind)
    val liveTargetId = resolved.liveTargetId
    if (liveTargetId != null && !isCompatibleNewRedirectTarget(dao, resolvedKind, liveTargetId)) {
        return null
    }
    val clampedCreatedAt =
        hlcClampIncomingTimestampIso(rec.createdAt, ctx.txCtx.nowMs) ?: ctx.txCtx.nowIso
    val clampedUpdatedAt =
        hlcClampIncomingTimestampIso(rec.updatedAt, ctx.txCtx.nowMs) ?: clampedCreatedAt
    val stub =
        EntryEntity(
            id = rawDupId,
            kind = resolvedKind.wireValue,
            title = rec.title.trim().ifEmpty { rawDupId },
            mergedIntoId = resolved.effectiveTargetId,
            createdAt = clampedCreatedAt,
            updatedAt = clampedUpdatedAt,
            hlc = entryHlc,
            isLocalDirty = false,
        )
    upsertEntryDirect(dao, stub, existing = null, txCtx = ctx.txCtx)
    ctx.txCtx.onEntryUpserted(stub.id)
    mergeIncomingIdentifiersInDao(
        dao = dao,
        mergedEntry = stub,
        rec = rec,
        existingEntry = null,
        editAuthority = EditMergeAuthority.UNEDITED,
        idRemap = ctx.idRemap,
    )
    return liveTargetId?.let { rawDupId to it }
}
