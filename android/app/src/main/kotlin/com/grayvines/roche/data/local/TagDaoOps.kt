package com.grayvines.roche.data.local

import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.ENTRY_KIND_COLLECTION
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.SEED_EPOCH_ISO
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.collectionEntryNaturalKey
import com.grayvines.roche.core.deterministicTagId
import com.grayvines.roche.core.normalizeTagName
import com.grayvines.roche.core.nowUtcIso

internal suspend fun RocheDao.upsertTag(
    tag: TagRow,
    markDirty: Boolean = false,
    hlcOverride: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    val normName = normalizeTagName(tag.name)
    if (normName.isEmpty()) return
    val displayTitle = tag.name.trim().ifEmpty { normName }
    executeInTransaction {
        val nowIso = nowUtcIso()
        val existingEntry = getEntryById(tag.id)
        val hlc =
            hlcOverride
                ?: if (markDirty) {
                    PersistedHlcClock.tickInTx(this, nodeId)
                } else {
                    existingEntry?.hlc?.takeIf { it.isNotBlank() }
                        ?: HlcTimestamp.fromIsoOrEpoch(SEED_EPOCH_ISO, nodeId).encode()
                }
        upsertEntry(
            EntryEntity(
                id = tag.id,
                kind = ENTRY_KIND_COLLECTION,
                title = displayTitle,
                createdAt = existingEntry?.createdAt ?: nowIso,
                updatedAt = if (markDirty) nowIso else existingEntry?.updatedAt ?: nowIso,
                hlc = hlc,
                isLocalDirty = markDirty || existingEntry?.isLocalDirty == true,
            )
        )
        upsertCollectionSpec(
            CollectionSpecEntity(
                collectionId = tag.id,
                slug = "tag:$normName",
                role = "tag",
                ruleJson = null,
                color = tag.color,
            )
        )
        insertEntryIdentifierIgnore(EntryIdentifierEntity("tag", normName, tag.id))
    }
}

internal suspend fun RocheDao.upsertTags(
    tags: List<TagRow>,
    markDirty: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    if (tags.isEmpty()) return
    executeInTransaction {
        for (tag in tags) {
            upsertTag(tag, markDirty = markDirty, nodeId = nodeId)
        }
    }
}

internal suspend fun RocheDao.insertItemTag(
    itemTag: ItemTagRow,
    markDirty: Boolean = false,
    hlcOverride: String? = null,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    val nowIso = nowUtcIso()
    val hlc =
        hlcOverride
            ?: if (markDirty) {
                PersistedHlcClock.tickInTx(this, nodeId)
            } else {
                HlcTimestamp.fromIsoOrEpoch(nowIso, nodeId).encode()
            }
    if (markDirty) {
        deleteTombstone(
            TOMBSTONE_ENTITY_COLLECTION_ENTRY,
            collectionEntryNaturalKey(itemTag.tagId, itemTag.itemId),
        )
    }
    upsertCollectionEntry(
        CollectionEntryEntity(
            collectionId = itemTag.tagId,
            entryId = itemTag.itemId,
            position = null,
            addedAt = nowIso,
            hlc = hlc,
            isLocalDirty = markDirty,
        )
    )
}

internal suspend fun RocheDao.insertItemTags(
    itemTags: List<ItemTagRow>,
    markDirty: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    if (itemTags.isEmpty()) return
    executeInTransaction {
        for (it in itemTags) {
            insertItemTag(it, markDirty = markDirty, nodeId = nodeId)
        }
    }
}

internal suspend fun RocheDao.removeItemTag(
    itemId: String,
    tagId: String,
    markDirty: Boolean = true,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    executeInTransaction {
        val nowIso = nowUtcIso()
        val hlc = PersistedHlcClock.tickInTx(this, nodeId)
        deleteMemberWithTombstoneInTx(
            collectionId = tagId,
            entryId = itemId,
            nowIso = nowIso,
            hlc = hlc,
            recordTombstone = markDirty,
        )
    }
}

internal suspend fun attachTagsLocally(
    dao: RocheDao,
    itemId: String,
    tagNames: List<String>,
    markDirty: Boolean = false,
    nodeId: String = DEFAULT_LOCAL_HLC_NODE,
) {
    for (tagName in tagNames) {
        val normalized = normalizeTagName(tagName)
        if (normalized.isNotBlank()) {
            val tag =
                dao.getTagByName(normalized)
                    ?: TagRow(id = deterministicTagId(normalized), name = normalized).also {
                        dao.upsertTag(it, markDirty = markDirty, nodeId = nodeId)
                    }
            dao.insertItemTag(
                ItemTagRow(itemId = itemId, tagId = tag.id),
                markDirty = markDirty,
                nodeId = nodeId,
            )
        }
    }
}
