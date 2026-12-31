package com.grayvines.roche.data.catalog

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.SCHEME_FEED_GUID
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_CONSUMPTION_LOG
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.canonicalizeUrlMatchKey
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.decodeCreatorsJson
import com.grayvines.roche.core.deterministicAutoLogId
import com.grayvines.roche.core.deterministicConsumptionLogId
import com.grayvines.roche.core.deterministicTitleEntryId
import com.grayvines.roche.core.encodeCreatorsJson
import com.grayvines.roche.core.extractArxivIdentifier
import com.grayvines.roche.core.extractYearPrefix
import com.grayvines.roche.core.isSyncablePublicUrl
import com.grayvines.roche.core.normalizeIdentifierScheme
import com.grayvines.roche.core.nowUtcIso
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.sanitizeHttpUrl
import com.grayvines.roche.core.stripAlbumEditionSuffix
import com.grayvines.roche.data.local.CollectionEntryEntity
import com.grayvines.roche.data.local.CollectionSpecEntity
import com.grayvines.roche.data.local.ConsumptionLogEntity
import com.grayvines.roche.data.local.EntryEntity
import com.grayvines.roche.data.local.EntryIdentifierEntity
import com.grayvines.roche.data.local.PersistedHlcClock
import com.grayvines.roche.data.local.RocheDao
import com.grayvines.roche.data.local.TombstoneEntity
import com.grayvines.roche.data.local.deleteMemberWithTombstoneInTx
import com.grayvines.roche.data.local.followMergedIdInDao
import com.grayvines.roche.data.local.immutableReason
import com.grayvines.roche.data.local.listSatisfiedRebroadcastIds
import com.grayvines.roche.model.CollectionRole
import com.grayvines.roche.model.ConsumptionStatus
import com.grayvines.roche.model.EntryIdentifierDto
import com.grayvines.roche.model.EntryKind
import java.util.Locale

suspend fun CatalogStore.attachEntryIdentifiers(
    entryId: String,
    identifiers: Map<String, String>,
): Boolean {
    if (entryId.isBlank() || identifiers.isEmpty()) return false
    val nowIso = nowUtcIso()
    val nodeId = resolveLocalPeerId()
    val attachedNew = withLockedDao { dao ->
        attachIdentifiersInDao(dao, entryId, identifiers, nowIso, nodeId)
    }
    if (attachedNew) {
        notifyLocalMutation()
    }
    return attachedNew
}

internal suspend fun attachIdentifiersInDao(
    dao: RocheDao,
    entryId: String,
    identifiers: Map<String, String>,
    nowIso: String = nowUtcIso(),
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Boolean = dao.executeInTransaction {
    attachIdentifiersInTx(dao, entryId, identifiers, nowIso, nodeId)
}

private suspend fun attachIdentifiersInTx(
    dao: RocheDao,
    entryId: String,
    identifiers: Map<String, String>,
    nowIso: String,
    nodeId: String,
): Boolean {
    val resolvedId = followMergedIdInDao(dao, entryId) ?: return false
    val entry = dao.getEntryById(resolvedId) ?: return false
    val kind = EntryKind.fromWireValue(entry.kind)
    val existingPairs =
        dao.getIdentifiersForEntry(resolvedId).map { it.scheme to it.value }.toHashSet()
    val newRows =
        identifiers
            .mapNotNull { (rawScheme, rawVal) ->
                val scheme = normalizeIdentifierScheme(rawScheme)
                val normVal = normalizeIdentifierValue(kind, scheme, rawVal)
                if (scheme.isEmpty() || normVal.isEmpty()) {
                    null
                } else {
                    EntryIdentifierEntity(scheme, normVal, resolvedId)
                }
            }
            .distinctBy { it.scheme to it.value }
            .filter { it.scheme to it.value !in existingPairs }
    if (newRows.isEmpty()) return false
    dao.insertEntryIdentifiersIgnore(newRows)
    val attached = dao.getIdentifiersForEntry(resolvedId).size > existingPairs.size
    if (attached) {
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertEntryPreservingMatchKey(
            entry.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true)
        )
    }
    return attached
}

internal suspend fun logFeedItemConsumedInDao(
    dao: RocheDao,
    itemId: String,
    nowIso: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): String {
    val resolvedId = followMergedIdInDao(dao, itemId) ?: itemId
    val itemEntry = dao.getEntryById(resolvedId)
    if (itemEntry != null && !isSyncablePublicUrl(itemEntry.url.orEmpty())) {
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.upsertEntryPreservingMatchKey(
            itemEntry.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true)
        )
    }
    ensureConsumedOnceInDao(dao, resolvedId, nowIso, nodeId)

    val feedSourcesById = dao.getAllFeedSources().associateBy { it.collectionId }
    val parentFeedIds =
        dao.getCollectionEntriesForEntry(resolvedId)
            .map { it.collectionId }
            .filter { it in feedSourcesById }
    for (parentId in parentFeedIds) {
        val parentEntry = dao.getEntryById(parentId) ?: continue
        val parentKind = EntryKind.fromWireValue(parentEntry.kind)
        if (parentKind != EntryKind.COLLECTION) {
            val feedUrl = feedSourcesById[parentId]?.feedUrl.orEmpty()
            if (!isSyncablePublicUrl(feedUrl)) {
                val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
                dao.upsertEntryPreservingMatchKey(
                    parentEntry.copy(updatedAt = nowIso, hlc = hlc, isLocalDirty = true)
                )
            }
            ensureConsumedOnceInDao(dao, parentId, nowIso, nodeId)
        }
    }
    return resolvedId
}

private suspend fun ensureConsumedOnceInDao(
    dao: RocheDao,
    entryId: String,
    nowIso: String,
    nodeId: String,
) {
    val alreadyConsumed = dao.hasConsumedLogForEntry(entryId)
    if (!alreadyConsumed) {
        appendConsumptionInDao(
            dao = dao,
            entryId = entryId,
            status = ConsumptionStatus.CONSUMED,
            notes = null,
            tsIso = nowIso,
            nowIso = nowIso,
            markDirty = true,
            explicitLogId = deterministicAutoLogId(entryId),
            nodeId = nodeId,
        )
    }
}

internal suspend fun deleteConsumedLogsInDao(
    dao: RocheDao,
    entryId: String,
    nowIso: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): Int {
    val resolvedId = followMergedIdInDao(dao, entryId) ?: entryId
    val consumedLogs =
        dao.getConsumptionLogsForEntry(resolvedId).filter {
            ConsumptionStatus.fromWireValue(it.status) == ConsumptionStatus.CONSUMED
        }
    if (consumedLogs.isEmpty()) return 0
    val autoDeletedIds = consumedLogs.mapTo(HashSet()) { it.id }
    for (log in consumedLogs) {
        val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
        dao.deleteConsumptionLogById(log.id)
        dao.upsertTombstone(
            TombstoneEntity(
                entityType = TOMBSTONE_ENTITY_CONSUMPTION_LOG,
                naturalKey = log.id,
                deletedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
    }
    recordAutoUnfinishTombstoneIfSafeInTx(dao, resolvedId, autoDeletedIds, nowIso, nodeId)
    return consumedLogs.size
}

internal suspend fun recordAutoUnfinishTombstoneIfSafeInTx(
    dao: RocheDao,
    entryId: String,
    alreadyTombstonedIds: Set<String>,
    nowIso: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    val autoLogId = deterministicAutoLogId(entryId)
    if (autoLogId in alreadyTombstonedIds) return
    if (dao.getConsumptionLogById(autoLogId) != null) return
    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.upsertTombstone(
        TombstoneEntity(
            entityType = TOMBSTONE_ENTITY_CONSUMPTION_LOG,
            naturalKey = autoLogId,
            deletedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
}

internal suspend fun deleteRecentAutoLogInDao(
    dao: RocheDao,
    entryId: String,
    nowIso: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
    maxAgeMinutes: Long = 15L,
): Pair<Boolean, Boolean> {
    val resolvedId = followMergedIdInDao(dao, entryId) ?: entryId
    val consumedLogs =
        dao.getConsumptionLogsForEntry(resolvedId).filter {
            ConsumptionStatus.fromWireValue(it.status) == ConsumptionStatus.CONSUMED
        }
    val nowInstant = parseIsoInstant(nowIso) ?: java.time.Instant.now()
    val cutoff = nowInstant.minusSeconds(maxAgeMinutes * 60L)
    val target =
        consumedLogs
            .filter { log ->
                log.notes.isNullOrBlank() &&
                    (parseIsoInstant(log.createdAt) ?: parseIsoInstant(log.ts))?.let {
                        !it.isBefore(cutoff)
                    } == true
            }
            .maxByOrNull { it.createdAt }
    if (target == null) {
        return false to consumedLogs.isNotEmpty()
    }

    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    dao.deleteConsumptionLogById(target.id)
    dao.upsertTombstone(
        TombstoneEntity(
            entityType = TOMBSTONE_ENTITY_CONSUMPTION_LOG,
            naturalKey = target.id,
            deletedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
    val hasRemaining = consumedLogs.size > 1
    if (!hasRemaining) {
        recordAutoUnfinishTombstoneIfSafeInTx(dao, resolvedId, setOf(target.id), nowIso, nodeId)
    }
    return true to hasRemaining
}

internal suspend fun upsertEntryInDao(
    dao: RocheDao,
    input: UpsertCatalogEntryInput,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): String {
    val cleanTitle = input.title.trim()
    require(cleanTitle.isNotEmpty()) { "Entry title cannot be empty" }
    val normalizedTitle =
        if (input.kind == EntryKind.ALBUM) stripAlbumEditionSuffix(cleanTitle) else cleanTitle
    val (cleanIdentifiers, omitSharedUrl) = normalizeEntryIdentifiers(input)
    val resolvedId = resolveEntryIdInDao(dao, input, normalizedTitle, cleanIdentifiers)
    val existing = dao.getEntryById(resolvedId)
    val hlc =
        if (markDirty) {
            PersistedHlcClock.tickInTx(dao, nodeId)
        } else {
            existing?.hlc?.takeIf { it.isNotBlank() }
                ?: HlcTimestamp.fromIsoOrEpoch(nowIso, nodeId).encode()
        }
    val entity =
        mergeEntryEntity(
            resolvedId = resolvedId,
            normalizedTitle = normalizedTitle,
            input = input,
            existing = existing,
            omitSharedUrl = omitSharedUrl,
            nowIso = nowIso,
            hlc = hlc,
            markDirty = markDirty,
        )
    dao.upsertEntryPreservingMatchKey(entity)
    if (cleanIdentifiers.isNotEmpty()) {
        dao.insertEntryIdentifiersIgnore(
            cleanIdentifiers.map { EntryIdentifierEntity(it.scheme, it.value, resolvedId) }
        )
    }
    if (input.kind == EntryKind.ALBUM || input.kind == EntryKind.SONG) {
        synthesizeArtistsInDao(dao, resolvedId, input.creators, nowIso, markDirty, nodeId)
    }
    return resolvedId
}

private suspend fun resolveEntryIdInDao(
    dao: RocheDao,
    input: UpsertCatalogEntryInput,
    normalizedTitle: String,
    cleanIdentifiers: List<EntryIdentifierDto>,
): String {
    val explicitMerged =
        input.id?.trim()?.takeIf { it.isNotEmpty() }?.let { followMergedIdInDao(dao, it) }
    val identifierMatch =
        explicitMerged ?: findEntryIdByIdentifiers(dao, input.kind, cleanIdentifiers)
    val matchedId =
        identifierMatch
            ?: if (input.kind == EntryKind.ALBUM) {
                findAlbumByTitleArtist(dao, normalizedTitle, input.creators)
            } else {
                null
            }
    if (matchedId != null) return matchedId
    val fallbackId =
        chooseDeterministicEntryId(
            explicitId = input.id,
            kind = input.kind,
            title = normalizedTitle,
            creators = input.creators,
            identifiers = cleanIdentifiers,
        )
    return followMergedIdInDao(dao, fallbackId) ?: fallbackId
}

private suspend fun findEntryIdByIdentifiers(
    dao: RocheDao,
    expectedKind: EntryKind,
    identifiers: List<EntryIdentifierDto>,
): String? {
    for (ident in identifiers) {
        val found = dao.getEntryIdByIdentifier(ident.scheme, ident.value) ?: continue
        val resolved = followMergedIdInDao(dao, found) ?: found
        val isCompatible =
            if (ident.scheme == "url" || ident.scheme == "feed_url") {
                dao.getEntryById(resolved)?.let {
                    EntryKind.fromWireValue(it.kind) == expectedKind
                } != false
            } else {
                true
            }
        if (isCompatible) {
            return resolved
        }
    }
    return null
}

internal suspend fun synthesizeArtistsInDao(
    dao: RocheDao,
    childEntryId: String,
    creators: List<String>,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
) {
    for (rawArtist in creators) {
        val clean = rawArtist.trim()
        if (clean.isEmpty()) continue
        val existing = dao.findActiveArtistByTitle(clean)
        val artistId =
            existing?.id ?: ensureSynthesizedArtist(dao, clean, nowIso, markDirty, nodeId)
        val hlc =
            if (markDirty) {
                PersistedHlcClock.tickInTx(dao, nodeId)
            } else {
                HlcTimestamp.fromIsoOrEpoch(nowIso, nodeId).encode()
            }
        dao.upsertCollectionEntry(
            CollectionEntryEntity(
                collectionId = artistId,
                entryId = childEntryId,
                position = null,
                addedAt = nowIso,
                hlc = hlc,
                isLocalDirty = markDirty,
            )
        )
    }
}

private suspend fun ensureSynthesizedArtist(
    dao: RocheDao,
    cleanArtistName: String,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
): String {
    val detId = deterministicTitleEntryId("artist", cleanArtistName.lowercase(Locale.ROOT))
    val mergedTarget = followMergedIdInDao(dao, detId)
    if (mergedTarget != null) {
        return mergedTarget
    }
    val hlc =
        if (markDirty) {
            PersistedHlcClock.tickInTx(dao, nodeId)
        } else {
            HlcTimestamp.fromIsoOrEpoch(nowIso, nodeId).encode()
        }
    dao.upsertEntry(
        EntryEntity(
            id = detId,
            kind = EntryKind.ARTIST.wireValue,
            title = cleanArtistName,
            createdAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty,
        )
    )
    return detId
}

private suspend fun findAlbumByTitleArtist(
    dao: RocheDao,
    normalizedTitle: String,
    creators: List<String>,
): String? {
    val primaryCreator = creators.map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
    return dao.getActiveEntriesByKind(EntryKind.ALBUM.wireValue)
        .firstOrNull { cand ->
            stripAlbumEditionSuffix(cand.title).equals(normalizedTitle, ignoreCase = true) &&
                decodeCreatorsJson(cand.creatorsJson).any {
                    it.equals(primaryCreator, ignoreCase = true)
                }
        }
        ?.id
}

internal suspend fun appendConsumptionInDao(
    dao: RocheDao,
    entryId: String,
    status: ConsumptionStatus,
    notes: String?,
    tsIso: String,
    nowIso: String,
    markDirty: Boolean,
    explicitLogId: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): String {
    val tsMillis = parseIsoInstant(tsIso)?.toEpochMilli() ?: System.currentTimeMillis()
    val logId =
        explicitLogId?.trim()?.takeIf { it.isNotEmpty() }
            ?: deterministicConsumptionLogId(entryId, tsMillis, status.wireValue)
    val hlc =
        if (markDirty) {
            dao.deleteTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, logId)
            PersistedHlcClock.tickInTx(dao, nodeId)
        } else {
            HlcTimestamp.fromIsoOrEpoch(tsIso, nodeId).encode()
        }
    dao.insertConsumptionLogIgnore(
        ConsumptionLogEntity(
            id = logId,
            entryId = entryId,
            ts = tsIso,
            status = status.wireValue,
            notes = notes?.trim()?.takeIf { it.isNotEmpty() },
            createdAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty,
        )
    )
    if (status == ConsumptionStatus.CONSUMED) {
        removeFromWantQueuesInDao(dao, entryId, nowIso, nodeId)
        for (satId in dao.listSatisfiedRebroadcastIds(entryId)) {
            removeFromWantQueuesInDao(dao, satId, nowIso, nodeId)
        }
        dao.getEntryStateById(entryId)?.let { st ->
            if (st.readAt == null) {
                dao.upsertEntryState(
                    st.copy(
                        readAt = tsIso,
                        interactionUpdatedAt = nowIso,
                        updatedAt = nowIso,
                        hlc = hlc,
                        isLocalDirty = markDirty || st.isLocalDirty,
                    )
                )
            }
        }
        engageParentArtistsInDao(dao, entryId, tsIso, nowIso, markDirty, nodeId)
    }
    return logId
}

internal suspend fun engageParentArtistsInDao(
    dao: RocheDao,
    entryId: String,
    tsIso: String,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
) {
    val entry = dao.getEntryById(entryId) ?: return
    val kind = EntryKind.fromWireValue(entry.kind)
    if (kind != EntryKind.ALBUM && kind != EntryKind.SONG) return
    val creators = decodeCreatorsJson(entry.creatorsJson)
    if (creators.isNotEmpty()) {
        synthesizeArtistsInDao(dao, entryId, creators, nowIso, markDirty, nodeId)
    }
    val parentIds = dao.getCollectionEntriesForEntry(entryId).map { it.collectionId }
    for (pid in parentIds) {
        val parent = dao.getEntryById(pid) ?: continue
        val isActiveArtist =
            parent.mergedIntoId.isNullOrBlank() &&
                EntryKind.fromWireValue(parent.kind) == EntryKind.ARTIST
        if (isActiveArtist) {
            engageSingleArtistInDao(dao, pid, tsIso, nowIso, markDirty, nodeId)
        }
    }
}

private suspend fun engageSingleArtistInDao(
    dao: RocheDao,
    artistId: String,
    tsIso: String,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String,
) {
    if (dao.hasConsumedLogForEntry(artistId)) return
    val logId = deterministicAutoLogId(artistId)
    val hlc =
        if (markDirty) {
            dao.deleteTombstone(TOMBSTONE_ENTITY_CONSUMPTION_LOG, logId)
            PersistedHlcClock.tickInTx(dao, nodeId)
        } else {
            HlcTimestamp.fromIsoOrEpoch(tsIso, nodeId).encode()
        }
    dao.insertConsumptionLogIgnore(
        ConsumptionLogEntity(
            id = logId,
            entryId = artistId,
            ts = tsIso,
            status = ConsumptionStatus.CONSUMED.wireValue,
            notes = null,
            createdAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty,
        )
    )
}

internal suspend fun removeFromWantQueuesInDao(
    dao: RocheDao,
    entryId: String,
    nowIso: String,
    nodeId: String,
) {
    val specsById = dao.getAllCollectionSpecs().associateBy { it.collectionId }
    val memberships = dao.getCollectionEntriesForEntry(entryId)
    for (mem in memberships) {
        val spec = specsById[mem.collectionId]
        val isWant =
            mem.collectionId == UP_NEXT_COLLECTION_ID ||
                mem.collectionId == WANT_TO_READ_COLLECTION_ID ||
                spec?.let { CollectionRole.fromWireValue(it.role) == CollectionRole.WANT } == true
        if (isWant) {
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.deleteMemberWithTombstoneInTx(
                collectionId = mem.collectionId,
                entryId = entryId,
                nowIso = nowIso,
                hlc = hlc,
            )
        }
    }
}

internal suspend fun ensureWantCollectionInDao(
    dao: RocheDao,
    nowIso: String,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
): CollectionSpecEntity {
    val existing = dao.getCollectionSpecById(WANT_TO_READ_COLLECTION_ID)
    if (existing != null) {
        if (dao.getEntryById(WANT_TO_READ_COLLECTION_ID) == null) {
            val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
            dao.upsertEntry(
                EntryEntity(
                    id = WANT_TO_READ_COLLECTION_ID,
                    kind = EntryKind.COLLECTION.wireValue,
                    title = WANT_TO_READ_TITLE,
                    createdAt = nowIso,
                    updatedAt = nowIso,
                    hlc = hlc,
                    isLocalDirty = true,
                )
            )
        }
        return existing
    }

    val hlc = PersistedHlcClock.tickInTx(dao, nodeId)
    val spec =
        CollectionSpecEntity(
            collectionId = WANT_TO_READ_COLLECTION_ID,
            slug = WANT_TO_READ_SLUG,
            role = CollectionRole.WANT.wireValue,
        )
    dao.upsertEntry(
        EntryEntity(
            id = WANT_TO_READ_COLLECTION_ID,
            kind = EntryKind.COLLECTION.wireValue,
            title = WANT_TO_READ_TITLE,
            createdAt = nowIso,
            updatedAt = nowIso,
            hlc = hlc,
            isLocalDirty = true,
        )
    )
    dao.upsertCollectionSpec(spec)
    dao.insertEntryIdentifierIgnore(
        EntryIdentifierEntity("slug", WANT_TO_READ_SLUG, WANT_TO_READ_COLLECTION_ID)
    )
    return spec
}

internal suspend fun addCollectionMemberInDao(
    dao: RocheDao,
    spec: CollectionSpecEntity,
    entryId: String,
    position: Double?,
    nowIso: String,
    markDirty: Boolean,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    val specTitle = dao.getEntryById(spec.collectionId)?.title ?: spec.slug ?: spec.collectionId
    val reason = spec.immutableReason()
    require(reason == null) {
        "Cannot manually modify entries of $reason collection '$specTitle'"
    }
    require(spec.collectionId != entryId) { "A collection cannot contain itself" }
    require(dao.hasCollectionCycleRaw(spec.collectionId, entryId) == 0) {
        "Adding '$entryId' to '$specTitle' would create a collection cycle"
    }
    dao.deleteTombstone(
        TOMBSTONE_ENTITY_COLLECTION_ENTRY,
        collectionEntryNaturalKey(spec.collectionId, entryId),
    )
    val hlc =
        if (markDirty) {
            PersistedHlcClock.tickInTx(dao, nodeId)
        } else {
            HlcTimestamp.fromIsoOrEpoch(nowIso, nodeId).encode()
        }
    dao.upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = spec.collectionId,
            entryId = entryId,
            position = position,
            addedAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty,
        )
    )
}

internal fun wouldIntroduceCycleInGraph(
    childrenByParent: Map<String, Collection<String>>,
    parentCollectionId: String,
    childEntryId: String,
): Boolean {
    if (parentCollectionId == childEntryId) return true
    val queue = ArrayDeque<String>()
    val visited = HashSet<String>()
    queue.add(childEntryId)
    visited.add(childEntryId)
    var hasCycle = false
    while (queue.isNotEmpty() && !hasCycle) {
        val current = queue.removeFirst()
        for (next in childrenByParent[current].orEmpty()) {
            if (next == parentCollectionId) {
                hasCycle = true
                break
            }
            if (visited.add(next)) {
                queue.add(next)
            }
        }
    }
    return hasCycle
}

private fun normalizeEntryIdentifiers(
    input: UpsertCatalogEntryInput
): Pair<List<EntryIdentifierDto>, Boolean> {
    val explicit = input.identifiers.mapNotNull { cleanSingleIdentifier(input.kind, it) }
    val omitSharedUrl =
        input.kind == EntryKind.PODCAST_EPISODE &&
            explicit.any { it.scheme == SCHEME_FEED_GUID } &&
            explicit.none { it.scheme == "url" }
    val trimmedUrl = input.url?.trim()?.takeIf { it.isNotEmpty() }
    val urlIdent =
        if (omitSharedUrl) {
            null
        } else {
            trimmedUrl
                ?.let(::canonicalizeSyncUrl)
                ?.takeIf { it.isNotEmpty() }
                ?.let { EntryIdentifierDto("url", it) }
        }
    val arxivIdent =
        trimmedUrl
            ?.takeIf {
                it.startsWith("http://", ignoreCase = true) ||
                    it.startsWith("https://", ignoreCase = true)
            }
            ?.let(::extractArxivIdentifier)
            ?.let { EntryIdentifierDto("arxiv", it) }
    return (explicit + listOfNotNull(arxivIdent, urlIdent)).distinct() to omitSharedUrl
}

private fun cleanSingleIdentifier(
    kind: EntryKind,
    ident: EntryIdentifierDto,
): EntryIdentifierDto? {
    val scheme = normalizeIdentifierScheme(ident.scheme)
    val value = normalizeIdentifierValue(kind, scheme, ident.value)
    return if (scheme.isNotEmpty() && value.isNotEmpty()) {
        EntryIdentifierDto(scheme, value)
    } else {
        null
    }
}

private fun mergeEntryEntity(
    resolvedId: String,
    normalizedTitle: String,
    input: UpsertCatalogEntryInput,
    existing: EntryEntity?,
    omitSharedUrl: Boolean,
    nowIso: String,
    hlc: String,
    markDirty: Boolean,
): EntryEntity {
    val mergedCreators =
        if (input.creators.isNotEmpty()) {
            encodeCreatorsJson(input.creators)
        } else {
            existing?.creatorsJson ?: "[]"
        }
    val metadataJson =
        if (input.metadataJson != "{}" && input.metadataJson.isNotBlank()) {
            input.metadataJson
        } else {
            existing?.metadataJson ?: "{}"
        }
    val nextUrl = nonBlankOrKeep(input.url, existing?.url)
    val nextPublishedAt = nonBlankOrKeep(input.publishedAt, existing?.publishedAt)
    val nextReleaseYear =
        input.releaseYear ?: existing?.releaseYear ?: extractYearPrefix(nextPublishedAt)
    return EntryEntity(
        id = resolvedId,
        kind = existing?.kind ?: input.kind.wireValue,
        title = nonBlankOrKeep(normalizedTitle, existing?.title) ?: normalizedTitle,
        creatorsJson = mergedCreators,
        url = nextUrl,
        publishedAt = nextPublishedAt,
        releaseYear = nextReleaseYear,
        summary = nonBlankOrKeep(input.summary, existing?.summary),
        thumbnailUrl = sanitizeHttpUrl(input.thumbnailUrl) ?: existing?.thumbnailUrl,
        metadataJson = metadataJson,
        mergedIntoId = null,
        createdAt = existing?.createdAt ?: nowIso,
        updatedAt = nowIso,
        hlc = hlc,
        isLocalDirty = markDirty || existing?.isLocalDirty == true,
        urlMatchKey = resolveMergedUrlMatchKey(omitSharedUrl, existing, nextUrl),
    )
}

private fun resolveMergedUrlMatchKey(
    omitSharedUrl: Boolean,
    existing: EntryEntity?,
    nextUrl: String?,
): String? =
    when {
        omitSharedUrl -> null
        existing != null && nextUrl == existing.url -> existing.urlMatchKey
        else -> nextUrl?.let(::canonicalizeUrlMatchKey)
    }

private fun nonBlankOrKeep(candidate: String?, fallback: String?): String? =
    candidate?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
