package com.grayvines.roche.data.local

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.ENTRY_KIND_COLLECTION
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.SEED_EPOCH_ISO
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.STARRED_SLUG
import com.grayvines.roche.core.STARRED_TITLE
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.nowUtcIso

internal suspend fun RocheDao.deleteMemberWithTombstoneInTx(
    collectionId: String,
    entryId: String,
    nowIso: String,
    hlc: String,
    recordTombstone: Boolean = true,
) {
    deleteCollectionEntry(collectionId, entryId)
    if (recordTombstone) {
        upsertTombstone(
            TombstoneEntity(
                entityType = TOMBSTONE_ENTITY_COLLECTION_ENTRY,
                naturalKey = collectionEntryNaturalKey(collectionId, entryId),
                deletedAt = nowIso,
                hlc = hlc,
                isLocalDirty = true,
            )
        )
    }
}

internal fun buildSeededCollectionEntry(
    id: String,
    title: String,
    seedHlc: String,
    timestampIso: String = SEED_EPOCH_ISO,
    isLocalDirty: Boolean = false,
): EntryEntity =
    EntryEntity(
        id = id,
        kind = ENTRY_KIND_COLLECTION,
        title = title,
        createdAt = timestampIso,
        updatedAt = timestampIso,
        hlc = seedHlc,
        isLocalDirty = isLocalDirty,
    )

internal fun buildStarredCollectionSpec(existingColor: String? = null): CollectionSpecEntity =
    CollectionSpecEntity(
        collectionId = STARRED_COLLECTION_ID,
        slug = STARRED_SLUG,
        role = "list",
        ruleJson = null,
        color = existingColor,
    )

internal fun buildWantToReadCollectionSpec(): CollectionSpecEntity =
    CollectionSpecEntity(
        collectionId = WANT_TO_READ_COLLECTION_ID,
        slug = WANT_TO_READ_SLUG,
        role = "want",
        ruleJson = null,
        color = null,
    )

internal suspend fun RocheDao.ensureStarredSpecExists() {
    val existingSpec = getCollectionSpecById(STARRED_COLLECTION_ID)
    if (existingSpec != null && existingSpec.role == "list" && !existingSpec.isDynamic) return
    val seedHlc = HlcTimestamp.fromIsoOrEpoch(SEED_EPOCH_ISO, DEFAULT_LOCAL_HLC_NODE).encode()
    if (getEntryById(STARRED_COLLECTION_ID) == null) {
        upsertEntry(buildSeededCollectionEntry(STARRED_COLLECTION_ID, STARRED_TITLE, seedHlc))
    }
    upsertCollectionSpec(buildStarredCollectionSpec(existingSpec?.color))
    insertEntryIdentifierIgnore(EntryIdentifierEntity("slug", STARRED_SLUG, STARRED_COLLECTION_ID))
}

internal suspend fun RocheDao.ensureWantToReadSpecExists(
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    if (
        getCollectionSpecById(WANT_TO_READ_COLLECTION_ID) != null &&
            getEntryById(WANT_TO_READ_COLLECTION_ID) != null
    ) {
        return
    }
    val nowIso = nowUtcIso()
    val hlc =
        if (markDirty) {
            PersistedHlcClock.tickInTx(this, nodeId)
        } else {
            HlcTimestamp.fromIsoOrEpoch(SEED_EPOCH_ISO, DEFAULT_LOCAL_HLC_NODE).encode()
        }
    if (getEntryById(WANT_TO_READ_COLLECTION_ID) == null) {
        upsertEntry(
            buildSeededCollectionEntry(
                id = WANT_TO_READ_COLLECTION_ID,
                title = WANT_TO_READ_TITLE,
                seedHlc = hlc,
                timestampIso = nowIso,
                isLocalDirty = markDirty,
            )
        )
    }
    upsertCollectionSpec(buildWantToReadCollectionSpec())
    insertEntryIdentifierIgnore(
        EntryIdentifierEntity("slug", WANT_TO_READ_SLUG, WANT_TO_READ_COLLECTION_ID)
    )
}
