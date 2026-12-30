package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.PROTECTED_SYSTEM_COLLECTION_IDS
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.deriveCollectionIdentity
import com.grayvines.roche.data.local.CollectionGeneratorEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.deleteEntryCascade
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.immutableReason
import com.grayvines.roche.data.local.isDynamic
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryKind

private data class MoveCollectionSpecs(
    val fromSpec: CollectionSpecEntity,
    val fromTitle: String,
    val toSpec: CollectionSpecEntity,
    val toTitle: String,
)

private suspend fun requireCollectionSpecInDao(
    dao: RocheDao,
    idOrSlug: String,
): CollectionSpecEntity =
    resolveCollectionSpecInDao(dao, idOrSlug) ?: error("Collection not found: $idOrSlug")

private suspend fun requireCatalogEntryIdInDao(dao: RocheDao, entryId: String): String =
    followMergedIdInDao(dao, entryId) ?: error("Catalog entry not found: $entryId")

private suspend fun resolveEligibleGeneratorSpecInDao(
    dao: RocheDao,
    idOrSlug: String,
): CollectionSpecEntity? {
    val spec = resolveCollectionSpecInDao(dao, idOrSlug) ?: return null
    return spec.takeIf(::isGeneratorEligible)
}

internal suspend fun setCollectionGeneratorEnabledInStore(
    exec: CatalogWriteExecutor,
    snapshotCache: CatalogSnapshotCache,
    collectionIdOrSlug: String,
    enabled: Boolean,
): CollectionDrawSnapshot? = exec.runWrite {
    val dao = exec.dao
    val spec =
        resolveEligibleGeneratorSpecInDao(dao, collectionIdOrSlug)
            ?: error("Collection '$collectionIdOrSlug' cannot use a generator")
    val drawnActiveId = exec.executeWriteTxLocked { ctx ->
        val current = dao.getCollectionGenerator(spec.collectionId)
        var activeId =
            current
                ?.currentEntryId
                ?.takeIf { it.isNotBlank() }
                ?.let { followMergedIdInDao(dao, it) }
        if (activeId != null && dao.countTerminalLogsForEntry(activeId) > 0) {
            activeId = null
        }
        val drawnAt =
            if (enabled && activeId == null) {
                activeId = exec.drawRandomRemainingId(spec.collectionId)
                activeId?.let { ctx.nowIso }
            } else {
                current?.drawnAt
            }
        val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
        dao.deleteTombstone(TOMBSTONE_ENTITY_COLLECTION_GENERATOR, spec.collectionId)
        dao.upsertCollectionGenerator(
            CollectionGeneratorEntity(
                collectionId = spec.collectionId,
                enabled = enabled,
                currentEntryId = activeId,
                drawnAt = drawnAt,
                updatedAt = ctx.nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
        activeId
    }
    drawnActiveId
        ?.takeIf { enabled }
        ?.let { snapshotCache.resolveDrawSnapshot(spec.collectionId, it) }
}

internal suspend fun completeActiveDrawInStore(
    exec: CatalogWriteExecutor,
    snapshotCache: CatalogSnapshotCache,
    collectionIdOrSlug: String,
    status: ConsumptionStatus,
    notes: String?,
): CollectionDrawStepResult = exec.runWrite {
    val dao = exec.dao
    val spec =
        resolveEligibleGeneratorSpecInDao(dao, collectionIdOrSlug)
            ?: error("Collection '$collectionIdOrSlug' not found")
    val specTitle = lookupSpecTitleInDao(dao, spec)
    val gen =
        dao.getCollectionGenerator(spec.collectionId)
            ?: error("Generator not initialized for '$specTitle'")
    val verb = if (status == ConsumptionStatus.CONSUMED) "finish" else "abandon"
    val currentId =
        gen.currentEntryId?.takeIf { it.isNotBlank() }?.let { followMergedIdInDao(dao, it) }
            ?: error("No active item to $verb in '$specTitle'")
    exec.executeWriteTxLocked { ctx ->
        exec.appendConsumptionAndAdvanceDrawsInTx(currentId, status, notes, ctx)
    }
    val nextId =
        dao.getCollectionGenerator(spec.collectionId)?.currentEntryId?.takeIf { it.isNotBlank() }
    CollectionDrawStepResult(
        entryId = currentId,
        collectionId = spec.collectionId,
        collectionTitle = specTitle,
        nextDraw = nextId?.let { snapshotCache.resolveDrawSnapshot(spec.collectionId, it) },
    )
}

internal suspend fun createCustomListInStore(
    exec: CatalogWriteExecutor,
    title: String,
    role: CollectionRole,
): String {
    require(role != CollectionRole.WANT) {
        "Only the built-in Queue collection can have the 'want' role"
    }
    var created = false
    return exec.runWrite(shouldNotify = { created }) {
        val cleanTitle = title.trim()
        require(cleanTitle.isNotEmpty()) { "Collection title cannot be empty" }
        val derived =
            requireNotNull(deriveCollectionIdentity(cleanTitle, role.wireValue)) {
                "Collection slug cannot be empty"
            }
        val existing = exec.dao.getCollectionSpecBySlug(derived.slug)
        if (existing != null) {
            ensureReusableCustomCollectionLocked(exec, existing, cleanTitle, role)
        } else {
            insertNewCustomCollectionLocked(
                exec,
                derived.collectionId,
                cleanTitle,
                derived.slug,
                role,
            )
            created = true
            derived.collectionId
        }
    }
}

private suspend fun ensureReusableCustomCollectionLocked(
    exec: CatalogWriteExecutor,
    existing: CollectionSpecEntity,
    cleanTitle: String,
    role: CollectionRole,
): String {
    require(
        !existing.isDynamic &&
            existing.role.equals(role.wireValue, ignoreCase = true) &&
            existing.collectionId != STARRED_COLLECTION_ID &&
            existing.collectionId != UP_NEXT_COLLECTION_ID
    ) {
        "\"$cleanTitle\" is a reserved list name"
    }
    if (exec.dao.getEntryById(existing.collectionId) == null) {
        exec.executeWriteTxLocked { ctx ->
            upsertCollectionEntryInTx(exec.dao, existing.collectionId, cleanTitle, ctx)
        }
    }
    return existing.collectionId
}

private suspend fun insertNewCustomCollectionLocked(
    exec: CatalogWriteExecutor,
    newId: String,
    cleanTitle: String,
    slug: String,
    role: CollectionRole,
) {
    val dao = exec.dao
    val newSpec = CollectionSpecEntity(collectionId = newId, slug = slug, role = role.wireValue)
    exec.executeWriteTxLocked { ctx ->
        dao.deleteTombstone(TOMBSTONE_ENTITY_ENTRY, newId)
        upsertCollectionEntryInTx(dao, newId, cleanTitle, ctx)
        dao.upsertCollectionSpec(newSpec)
        dao.insertEntryIdentifierIgnore(EntryIdentifierEntity("slug", slug, newId))
    }
}

private suspend fun upsertCollectionEntryInTx(
    dao: RocheDao,
    collectionId: String,
    cleanTitle: String,
    ctx: CatalogWriteTxContext,
) {
    val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
    dao.upsertEntry(
        EntryEntity(
            id = collectionId,
            kind = EntryKind.COLLECTION.wireValue,
            title = cleanTitle,
            createdAt = ctx.nowIso,
            updatedAt = ctx.nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
}

internal suspend fun renameCustomListInStore(
    exec: CatalogWriteExecutor,
    collectionId: String,
    newTitle: String,
): String {
    val cleanTitle = newTitle.trim()
    require(cleanTitle.isNotEmpty()) { "List title cannot be empty" }
    return exec.runWrite {
        val dao = exec.dao
        val (spec, entry) = requireMutableCustomListInDao(dao, collectionId)
        exec.executeWriteTxLocked { ctx ->
            val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
            dao.upsertEntry(
                entry.copy(
                    id = spec.collectionId,
                    title = cleanTitle,
                    updatedAt = ctx.nowIso,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
        }
        cleanTitle
    }
}

internal suspend fun deleteCustomListInStore(
    exec: CatalogWriteExecutor,
    collectionId: String,
): String = exec.runWrite {
    val dao = exec.dao
    val (spec, entry) = requireMutableCustomListInDao(dao, collectionId)
    exec.executeWriteTxLocked { ctx ->
        val hlc = PersistedHlcClock.tickInTx(dao, ctx.nodeId)
        if (dao.getCollectionGenerator(spec.collectionId) != null) {
            dao.deleteCollectionGenerator(spec.collectionId)
            exec.upsertTombstoneInTx(
                TOMBSTONE_ENTITY_COLLECTION_GENERATOR,
                spec.collectionId,
                ctx.nowIso,
                hlc,
            )
        }
        dao.deleteEntryCascade(spec.collectionId)
        exec.upsertTombstoneInTx(TOMBSTONE_ENTITY_ENTRY, spec.collectionId, ctx.nowIso, hlc)
    }
    entry.title
}

private suspend fun requireMutableCustomListInDao(
    dao: RocheDao,
    collectionId: String,
): Pair<CollectionSpecEntity, EntryEntity> {
    val spec = requireCollectionSpecInDao(dao, collectionId)
    require(
        spec.collectionId !in PROTECTED_SYSTEM_COLLECTION_IDS &&
            !spec.isDynamic &&
            spec.role.equals(CollectionRole.LIST.wireValue, ignoreCase = true)
    ) {
        "Built-in or dynamic lists cannot be modified"
    }
    val entry =
        requireNotNull(dao.getEntryById(spec.collectionId)) {
            "List not found: ${spec.collectionId}"
        }
    return spec to entry
}

internal suspend fun addCollectionEntryInStore(
    exec: CatalogWriteExecutor,
    collectionIdOrSlug: String,
    entryId: String,
    position: Double?,
) {
    exec.runWrite {
        val spec = requireCollectionSpecInDao(exec.dao, collectionIdOrSlug)
        val resolvedEntry = requireCatalogEntryIdInDao(exec.dao, entryId)
        addMembersToCollectionsLocked(exec, listOf(spec), resolvedEntry, position)
    }
}

internal suspend fun addEntryToCollectionsInStore(
    exec: CatalogWriteExecutor,
    collectionIds: List<String>,
    entryId: String,
    ignoreMissingCollections: Boolean,
): List<String> {
    val distinctIds = collectionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (distinctIds.isEmpty()) return emptyList()
    return exec.runWrite(shouldNotify = { it.isNotEmpty() }) {
        val dao = exec.dao
        val resolvedEntry = requireCatalogEntryIdInDao(dao, entryId)
        val specs =
            distinctIds
                .mapNotNull { colId ->
                    resolveCollectionSpecInDao(dao, colId)
                        ?: if (ignoreMissingCollections) {
                            null
                        } else {
                            error("Collection not found: $colId")
                        }
                }
                .distinctBy { it.collectionId }
        if (specs.isEmpty()) {
            emptyList()
        } else {
            addMembersToCollectionsLocked(exec, specs, resolvedEntry)
            specs.map { it.collectionId }
        }
    }
}

private suspend fun addMembersToCollectionsLocked(
    exec: CatalogWriteExecutor,
    specs: List<CollectionSpecEntity>,
    resolvedEntry: String,
    position: Double? = null,
) {
    exec.executeWriteTxLocked { ctx ->
        for (spec in specs) {
            exec.addCollectionMemberInTx(spec, resolvedEntry, ctx, position)
        }
    }
}

internal suspend fun removeCollectionEntryInStore(
    exec: CatalogWriteExecutor,
    collectionIdOrSlug: String,
    entryId: String,
): Boolean =
    exec.runWrite(shouldNotify = { it }) {
        val dao = exec.dao
        val spec = requireCollectionSpecInDao(dao, collectionIdOrSlug)
        val reason = spec.immutableReason()
        require(reason == null) {
            "Cannot manually modify entries of $reason collection '${lookupSpecTitleInDao(dao, spec)}'"
        }
        val resolvedEntry = followMergedIdInDao(dao, entryId) ?: entryId.trim()
        removeMembersFromCollectionsLocked(exec, listOf(spec), resolvedEntry).isNotEmpty()
    }

private suspend fun resolveMutableSpecsInDao(
    dao: RocheDao,
    collectionIds: List<String>,
): List<CollectionSpecEntity> = buildList {
    for (colId in collectionIds) {
        val spec = resolveCollectionSpecInDao(dao, colId) ?: continue
        require(spec.immutableReason() == null) {
            "Cannot manually modify entries of ${spec.immutableReason()} collection"
        }
        add(spec)
    }
}

internal suspend fun removeEntryFromCollectionsInStore(
    exec: CatalogWriteExecutor,
    collectionIds: List<String>,
    entryId: String,
): List<String> {
    val distinctIds = collectionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (distinctIds.isEmpty()) return emptyList()
    return exec.runWrite(shouldNotify = { it.isNotEmpty() }) {
        val dao = exec.dao
        val resolvedEntry = followMergedIdInDao(dao, entryId) ?: entryId.trim()
        val specs = resolveMutableSpecsInDao(dao, distinctIds)
        removeMembersFromCollectionsLocked(exec, specs, resolvedEntry)
    }
}

private suspend fun removeMembersFromCollectionsLocked(
    exec: CatalogWriteExecutor,
    specs: List<CollectionSpecEntity>,
    resolvedEntry: String,
): List<String> {
    val memberSpecs =
        specs
            .distinctBy { it.collectionId }
            .filter { exec.dao.hasCollectionMembership(it.collectionId, resolvedEntry) > 0 }
    if (memberSpecs.isEmpty()) return emptyList()
    exec.executeWriteTxLocked { ctx ->
        for (spec in memberSpecs) {
            exec.deleteMemberWithTombstoneInTx(spec.collectionId, resolvedEntry, ctx)
        }
    }
    return memberSpecs.map { it.collectionId }
}

internal suspend fun moveCollectionEntryInStore(
    exec: CatalogWriteExecutor,
    fromCollectionIdOrSlug: String,
    toCollectionIdOrSlug: String,
    entryId: String,
): MoveCollectionEntryResult =
    exec.runWrite(shouldNotify = { it.removedFromSource || !it.alreadyInTarget }) {
        val specs = resolveMutableMoveSpecs(exec.dao, fromCollectionIdOrSlug, toCollectionIdOrSlug)
        val resolvedEntry = requireCatalogEntryIdInDao(exec.dao, entryId)
        executeMoveLocked(exec, specs, resolvedEntry)
    }

private suspend fun resolveMutableMoveSpecs(
    dao: RocheDao,
    fromCollectionIdOrSlug: String,
    toCollectionIdOrSlug: String,
): MoveCollectionSpecs {
    val fromSpec = requireCollectionSpecInDao(dao, fromCollectionIdOrSlug)
    val toSpec = requireCollectionSpecInDao(dao, toCollectionIdOrSlug)
    val fromTitle = lookupSpecTitleInDao(dao, fromSpec)
    val toTitle = lookupSpecTitleInDao(dao, toSpec)
    require(fromSpec.collectionId != toSpec.collectionId) {
        "Source and destination lists must differ"
    }
    validateMovableListSpec(dao, fromSpec, fromTitle)
    validateMovableListSpec(dao, toSpec, toTitle)
    return MoveCollectionSpecs(fromSpec, fromTitle, toSpec, toTitle)
}

private suspend fun validateMovableListSpec(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    title: String,
) {
    val reason = spec.immutableReason()
    require(reason == null) {
        "Cannot manually modify entries of $reason collection '$title'"
    }
    require(
        spec.role.equals(CollectionRole.LIST.wireValue, ignoreCase = true) &&
            spec.collectionId != STARRED_COLLECTION_ID &&
            spec.collectionId != UP_NEXT_COLLECTION_ID
    ) {
        "Cannot move entries with reserved collection '$title'"
    }
    require(dao.getCollectionGenerator(spec.collectionId) == null) {
        "Cannot move entries with draw collection '$title'"
    }
}

private suspend fun executeMoveLocked(
    exec: CatalogWriteExecutor,
    specs: MoveCollectionSpecs,
    resolvedEntry: String,
): MoveCollectionEntryResult = exec.executeWriteTxLocked { ctx ->
    val dao = exec.dao
    val hadSource = dao.hasCollectionMembership(specs.fromSpec.collectionId, resolvedEntry) > 0
    val hadTarget = dao.hasCollectionMembership(specs.toSpec.collectionId, resolvedEntry) > 0
    if (!hadTarget) {
        exec.addCollectionMemberInTx(specs.toSpec, resolvedEntry, ctx)
    }
    if (hadSource) {
        exec.deleteMemberWithTombstoneInTx(specs.fromSpec.collectionId, resolvedEntry, ctx)
    }
    MoveCollectionEntryResult(
        fromCollectionId = specs.fromSpec.collectionId,
        fromCollectionTitle = specs.fromTitle,
        toCollectionId = specs.toSpec.collectionId,
        toCollectionTitle = specs.toTitle,
        entryId = resolvedEntry,
        removedFromSource = hadSource,
        alreadyInTarget = hadTarget,
    )
}

internal suspend fun undoMoveCollectionEntryInStore(
    exec: CatalogWriteExecutor,
    fromCollectionId: String,
    toCollectionId: String,
    entryId: String,
    removeFromTarget: Boolean,
): Boolean =
    exec.runWrite(shouldNotify = { it }) {
        val dao = exec.dao
        val resolvedEntry = followMergedIdInDao(dao, entryId)
        val fromSpec =
            resolveCollectionSpecInDao(dao, fromCollectionId)?.takeIf {
                it.immutableReason() == null
            }
        val toSpec =
            if (removeFromTarget) {
                resolveCollectionSpecInDao(dao, toCollectionId)?.takeIf {
                    it.immutableReason() == null && it.collectionId != fromSpec?.collectionId
                }
            } else {
                null
            }
        if (fromSpec != null && resolvedEntry != null) {
            executeUndoMoveLocked(exec, fromSpec, toSpec, resolvedEntry)
            true
        } else {
            false
        }
    }

private suspend fun executeUndoMoveLocked(
    exec: CatalogWriteExecutor,
    fromSpec: CollectionSpecEntity,
    toSpec: CollectionSpecEntity?,
    resolvedEntry: String,
) {
    val dao = exec.dao
    exec.executeWriteTxLocked { ctx ->
        if (dao.hasCollectionMembership(fromSpec.collectionId, resolvedEntry) == 0) {
            exec.addCollectionMemberInTx(fromSpec, resolvedEntry, ctx)
        }
        if (toSpec != null && dao.hasCollectionMembership(toSpec.collectionId, resolvedEntry) > 0) {
            exec.deleteMemberWithTombstoneInTx(toSpec.collectionId, resolvedEntry, ctx)
        }
    }
}
