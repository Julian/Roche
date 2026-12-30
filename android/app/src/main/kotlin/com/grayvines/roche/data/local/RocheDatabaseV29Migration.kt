@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.grayvines.roche.core.DEFAULT_LOCAL_HLC_NODE
import com.grayvines.roche.core.ENTRY_KIND_COLLECTION
import com.grayvines.roche.core.FLAG_LOCAL_HLC
import com.grayvines.roche.core.HlcClock
import com.grayvines.roche.core.HlcTimestamp
import com.grayvines.roche.core.SEED_EPOCH_ISO
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_ENTRY
import com.grayvines.roche.core.TOMBSTONE_ENTITY_COLLECTION_GENERATOR
import com.grayvines.roche.core.TOMBSTONE_ENTITY_ENTRY
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_SLUG
import com.grayvines.roche.core.WANT_TO_READ_TITLE
import com.grayvines.roche.core.canonicalOrderingJson
import com.grayvines.roche.core.compareHlc
import com.grayvines.roche.core.deterministicComparisonId
import com.grayvines.roche.core.isLegacyWantCollectionId
import com.grayvines.roche.core.maxHlc
import com.grayvines.roche.core.parseIsoInstant
import com.grayvines.roche.core.toSafeEpochMilli
import com.grayvines.roche.data.catalog.decodeComparisonOrdering
import uniffi.roche_core_ffi.crdtTombstoneBeatsRecord

private const val COL_IDX_0 = 0
private const val COL_IDX_1 = 1
private const val COL_IDX_2 = 2
private const val COL_IDX_3 = 3
private const val COL_IDX_4 = 4
private const val COL_IDX_5 = 5
private const val COL_IDX_6 = 6

private const val BIND_IDX_1 = 1
private const val BIND_IDX_2 = 2
private const val BIND_IDX_3 = 3
private const val BIND_IDX_4 = 4
private const val BIND_IDX_5 = 5
private const val BIND_IDX_6 = 6
private const val BIND_IDX_7 = 7

private const val ROLE_WANT = "want"
private const val SCHEME_SLUG = "slug"

private data class MigratedMembershipRow(
    val collectionId: String,
    val entryId: String,
    val position: Double?,
    val addedAt: String,
    val hlc: String,
    val isLocalDirty: Boolean,
)

private data class MigratedComparisonRow(
    val id: String,
    val scopeCollectionId: String,
    val ts: String,
    val orderingJson: String,
    val createdAt: String,
    val hlc: String,
    val isLocalDirty: Boolean,
)

private data class CanonicalComparisonCandidate(
    val canonicalId: String,
    val canonicalOrderingJson: String,
    val row: MigratedComparisonRow,
)

private data class DominatingQueueTombstone(
    val naturalKey: String,
    val entryId: String,
    val tombHlc: String,
    val liveHlc: String,
)

private data class MembershipTombstonePlan(
    val keysToDelete: MutableList<String> = ArrayList(),
    val dominatingConflicts: MutableList<DominatingQueueTombstone> = ArrayList(),
)

internal fun migrateUnifyWantQueueV29(connection: SQLiteConnection) {
    val legacyWantIds = collectLegacyWantCollectionIdsV29(connection)
    ensureCanonicalQueueCollectionV29(connection)
    deleteCanonicalSelfMembershipV29(connection)
    if (legacyWantIds.isNotEmpty()) {
        migrateLegacyWantMembershipsV29(connection, legacyWantIds)
    }
    migrateWantComparisonsV29(connection, legacyWantIds)
    if (legacyWantIds.isNotEmpty()) {
        cleanupLegacyCollectionGeneratorsV29(connection, legacyWantIds)
        repointLegacyMergedEntriesV29(connection, legacyWantIds)
    }
    cleanupWantTombstonesV29(connection, legacyWantIds)
    if (legacyWantIds.isNotEmpty()) {
        deleteLegacyWantCollectionsV29(connection, legacyWantIds)
    }
}

private fun collectLegacyWantCollectionIdsV29(connection: SQLiteConnection): Set<String> {
    val legacyIds = LinkedHashSet<String>()
    connection
        .prepare(
            "SELECT `collectionId` FROM `collection_specs` " +
                "WHERE (LOWER(`role`) = '$ROLE_WANT' OR LOWER(COALESCE(`slug`, '')) LIKE 'want:%') " +
                "AND `collectionId` != ?"
        )
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_COLLECTION_ID)
            while (stmt.step()) {
                legacyIds.add(stmt.getText(COL_IDX_0))
            }
        }
    connection
        .prepare("SELECT `id` FROM `entries` WHERE `kind` = '$ENTRY_KIND_COLLECTION' AND `id` != ?")
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_COLLECTION_ID)
            while (stmt.step()) {
                val id = stmt.getText(COL_IDX_0)
                if (isLegacyWantCollectionId(id)) {
                    legacyIds.add(id)
                }
            }
        }
    return legacyIds
}

private fun ensureCanonicalQueueCollectionV29(connection: SQLiteConnection) {
    ensureCanonicalQueueEntryV29(connection)
    ensureCanonicalQueueSpecAndIdentifierV29(connection)
}

private fun ensureCanonicalQueueEntryV29(connection: SQLiteConnection) {
    val seedHlc = HlcTimestamp.fromIsoOrEpoch(SEED_EPOCH_ISO, DEFAULT_LOCAL_HLC_NODE).encode()
    connection
        .prepare(
            "INSERT OR IGNORE INTO `entries` (" +
                "`id`, `kind`, `title`, `creatorsJson`, `url`, `publishedAt`, `releaseYear`, " +
                "`thumbnailUrl`, `mergedIntoId`, `createdAt`, `updatedAt`, `hlc`, `isLocalDirty`, " +
                "`urlMatchKey`, `hasDiscussions`, `summary`, `metadataJson`) " +
                "VALUES (?, '$ENTRY_KIND_COLLECTION', ?, '[]', NULL, NULL, NULL, NULL, NULL, " +
                "?, ?, ?, 0, NULL, 0, NULL, '{}')"
        )
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_COLLECTION_ID)
            stmt.bindText(BIND_IDX_2, WANT_TO_READ_TITLE)
            stmt.bindText(BIND_IDX_3, SEED_EPOCH_ISO)
            stmt.bindText(BIND_IDX_4, SEED_EPOCH_ISO)
            stmt.bindText(BIND_IDX_5, seedHlc)
            stmt.step()
        }
    connection
        .prepare(
            "UPDATE `entries` SET `title` = ?, `mergedIntoId` = NULL " +
                "WHERE `id` = ? AND (`title` != ? OR `mergedIntoId` IS NOT NULL)"
        )
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_TITLE)
            stmt.bindText(BIND_IDX_2, WANT_TO_READ_COLLECTION_ID)
            stmt.bindText(BIND_IDX_3, WANT_TO_READ_TITLE)
            stmt.step()
        }
}

private fun ensureCanonicalQueueSpecAndIdentifierV29(connection: SQLiteConnection) {
    connection
        .prepare(
            "UPDATE `collection_specs` SET `slug` = NULL " +
                "WHERE LOWER(COALESCE(`slug`, '')) = ? AND `collectionId` != ?"
        )
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_SLUG)
            stmt.bindText(BIND_IDX_2, WANT_TO_READ_COLLECTION_ID)
            stmt.step()
        }
    connection
        .prepare(
            "INSERT INTO `collection_specs` (`collectionId`, `slug`, `role`, `ruleJson`, `color`) " +
                "VALUES (?, ?, '$ROLE_WANT', NULL, NULL) " +
                "ON CONFLICT(`collectionId`) DO UPDATE SET " +
                "`slug` = ?, `role` = '$ROLE_WANT', `ruleJson` = NULL"
        )
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_COLLECTION_ID)
            stmt.bindText(BIND_IDX_2, WANT_TO_READ_SLUG)
            stmt.bindText(BIND_IDX_3, WANT_TO_READ_SLUG)
            stmt.step()
        }
    connection
        .prepare(
            "INSERT OR REPLACE INTO `entry_identifiers` (`scheme`, `value`, `entryId`) " +
                "VALUES ('$SCHEME_SLUG', ?, ?)"
        )
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_SLUG)
            stmt.bindText(BIND_IDX_2, WANT_TO_READ_COLLECTION_ID)
            stmt.step()
        }
}

private fun deleteCanonicalSelfMembershipV29(connection: SQLiteConnection) {
    connection
        .prepare("DELETE FROM `collection_entries` WHERE `collectionId` = ? AND `entryId` = ?")
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_COLLECTION_ID)
            stmt.bindText(BIND_IDX_2, WANT_TO_READ_COLLECTION_ID)
            stmt.step()
        }
}

private fun migrateLegacyWantMembershipsV29(
    connection: SQLiteConnection,
    legacyWantIds: Set<String>,
) {
    val byEntryId = LinkedHashMap<String, MutableList<MigratedMembershipRow>>()
    val entryIdsWithLegacy = HashSet<String>()
    val allCollectionIds =
        buildList(legacyWantIds.size + 1) {
            add(WANT_TO_READ_COLLECTION_ID)
            addAll(legacyWantIds)
        }
    connection
        .prepare(
            "SELECT `collectionId`, `entryId`, `position`, `addedAt`, `hlc`, `isLocalDirty` " +
                "FROM `collection_entries` WHERE `collectionId` = ?"
        )
        .use { stmt ->
            for (colId in allCollectionIds) {
                collectCollectionMembershipsV29(
                    stmt = stmt,
                    colId = colId,
                    legacyWantIds = legacyWantIds,
                    byEntryId = byEntryId,
                    entryIdsWithLegacy = entryIdsWithLegacy,
                )
            }
        }
    upsertMergedQueueMembershipsV29(connection, byEntryId, entryIdsWithLegacy)
    deleteLegacyWantMembershipsV29(connection, legacyWantIds)
}

private fun collectCollectionMembershipsV29(
    stmt: SQLiteStatement,
    colId: String,
    legacyWantIds: Set<String>,
    byEntryId: MutableMap<String, MutableList<MigratedMembershipRow>>,
    entryIdsWithLegacy: MutableSet<String>,
) {
    stmt.reset()
    stmt.bindText(BIND_IDX_1, colId)
    while (stmt.step()) {
        val row = readMembershipRow(stmt)
        if (row.entryId == WANT_TO_READ_COLLECTION_ID || row.entryId in legacyWantIds) {
            continue
        }
        byEntryId.getOrPut(row.entryId) { ArrayList() }.add(row)
        if (colId != WANT_TO_READ_COLLECTION_ID) {
            entryIdsWithLegacy.add(row.entryId)
        }
    }
}

private fun deleteLegacyWantMembershipsV29(
    connection: SQLiteConnection,
    legacyWantIds: Set<String>,
) {
    connection
        .prepare("DELETE FROM `collection_entries` WHERE `collectionId` = ? OR `entryId` = ?")
        .use { stmt ->
            for (legacyId in legacyWantIds) {
                stmt.reset()
                stmt.bindText(BIND_IDX_1, legacyId)
                stmt.bindText(BIND_IDX_2, legacyId)
                stmt.step()
            }
        }
}

private fun readMembershipRow(stmt: SQLiteStatement): MigratedMembershipRow =
    MigratedMembershipRow(
        collectionId = stmt.getText(COL_IDX_0),
        entryId = stmt.getText(COL_IDX_1),
        position = if (stmt.isNull(COL_IDX_2)) null else stmt.getDouble(COL_IDX_2),
        addedAt = stmt.getText(COL_IDX_3),
        hlc = stmt.getText(COL_IDX_4),
        isLocalDirty = stmt.getLong(COL_IDX_5) != 0L,
    )

private fun upsertMergedQueueMembershipsV29(
    connection: SQLiteConnection,
    byEntryId: Map<String, List<MigratedMembershipRow>>,
    entryIdsWithLegacy: Set<String>,
) {
    if (entryIdsWithLegacy.isEmpty()) return
    val sql =
        "INSERT INTO `collection_entries` " +
            "(`collectionId`, `entryId`, `position`, `addedAt`, `hlc`, `isLocalDirty`) " +
            "VALUES (?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT(`collectionId`, `entryId`) DO UPDATE SET " +
            "`position` = excluded.`position`, " +
            "`addedAt` = excluded.`addedAt`, " +
            "`hlc` = excluded.`hlc`, " +
            "`isLocalDirty` = excluded.`isLocalDirty`"
    connection.prepare(sql).use { stmt ->
        for (entryId in entryIdsWithLegacy) {
            val merged = mergeMembershipCandidates(byEntryId[entryId].orEmpty()) ?: continue
            stmt.reset()
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_COLLECTION_ID)
            stmt.bindText(BIND_IDX_2, entryId)
            if (merged.position != null) {
                stmt.bindDouble(BIND_IDX_3, merged.position)
            } else {
                stmt.bindNull(BIND_IDX_3)
            }
            stmt.bindText(BIND_IDX_4, merged.addedAt)
            stmt.bindText(BIND_IDX_5, merged.hlc)
            stmt.bindLong(BIND_IDX_6, if (merged.isLocalDirty) 1L else 0L)
            stmt.step()
        }
    }
}

private fun mergeMembershipCandidates(rows: List<MigratedMembershipRow>): MigratedMembershipRow? {
    if (rows.isEmpty()) return null
    val prioritized = rows.sortedWith(MEMBERSHIP_WINNER_COMPARATOR)
    val winner = prioritized.first()
    val winningPosition = winner.position ?: prioritized.firstNotNullOfOrNull { it.position }
    var winningHlc = winner.hlc
    var anyDirty = false
    for (row in rows) {
        winningHlc = maxHlc(winningHlc, row.hlc)
        if (row.isLocalDirty) anyDirty = true
    }
    return MigratedMembershipRow(
        collectionId = WANT_TO_READ_COLLECTION_ID,
        entryId = winner.entryId,
        position = winningPosition,
        addedAt = winner.addedAt,
        hlc = winningHlc,
        isLocalDirty = anyDirty,
    )
}

private val MEMBERSHIP_WINNER_COMPARATOR: Comparator<MigratedMembershipRow> = Comparator { a, b ->
    val hlcCmp = compareHlc(b.hlc, a.hlc)
    if (hlcCmp != 0) {
        hlcCmp
    } else {
        val tsCmp = compareAddedAtDesc(a.addedAt, b.addedAt)
        if (tsCmp != 0) tsCmp else a.collectionId.compareTo(b.collectionId)
    }
}

private fun compareAddedAtDesc(a: String, b: String): Int {
    val instA = parseIsoInstant(a)
    val instB = parseIsoInstant(b)
    return if (instA != null && instB != null) {
        instB.compareTo(instA)
    } else {
        b.compareTo(a)
    }
}

private fun migrateWantComparisonsV29(
    connection: SQLiteConnection,
    legacyWantIds: Set<String>,
) {
    val scopeIds =
        buildList(legacyWantIds.size + 1) {
            add(WANT_TO_READ_COLLECTION_ID)
            addAll(legacyWantIds)
        }
    val allRows = loadScopedComparisonsV29(connection, scopeIds)
    if (allRows.isEmpty()) return
    val grouped = LinkedHashMap<String, MutableList<CanonicalComparisonCandidate>>()
    val malformedLegacyIds = ArrayList<String>()
    for (row in allRows) {
        val ordering = decodeComparisonOrdering(row.orderingJson)
        if (ordering == null) {
            if (row.scopeCollectionId != WANT_TO_READ_COLLECTION_ID) {
                malformedLegacyIds.add(row.id)
            }
            continue
        }
        val tsMillis = parseIsoInstant(row.ts)?.toSafeEpochMilli() ?: 0L
        val canonicalId = deterministicComparisonId(WANT_TO_READ_COLLECTION_ID, tsMillis, ordering)
        val candidate =
            CanonicalComparisonCandidate(
                canonicalId = canonicalId,
                canonicalOrderingJson = canonicalOrderingJson(ordering),
                row = row,
            )
        grouped.getOrPut(canonicalId) { ArrayList() }.add(candidate)
    }
    repointMalformedComparisonsV29(connection, malformedLegacyIds)
    rewriteComparisonGroupsInConn(connection, grouped)
}

private fun repointMalformedComparisonsV29(
    connection: SQLiteConnection,
    malformedLegacyIds: List<String>,
) {
    if (malformedLegacyIds.isEmpty()) return
    connection.prepare("UPDATE `comparisons` SET `scopeCollectionId` = ? WHERE `id` = ?").use { stmt
        ->
        for (compId in malformedLegacyIds) {
            stmt.reset()
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_COLLECTION_ID)
            stmt.bindText(BIND_IDX_2, compId)
            stmt.step()
        }
    }
}

private fun loadScopedComparisonsV29(
    connection: SQLiteConnection,
    scopeIds: List<String>,
): List<MigratedComparisonRow> {
    val rows = ArrayList<MigratedComparisonRow>()
    connection
        .prepare(
            "SELECT `id`, `scopeCollectionId`, `ts`, `orderingJson`, `createdAt`, `hlc`, `isLocalDirty` " +
                "FROM `comparisons` WHERE `scopeCollectionId` = ?"
        )
        .use { stmt ->
            for (scopeId in scopeIds) {
                stmt.reset()
                stmt.bindText(BIND_IDX_1, scopeId)
                while (stmt.step()) {
                    rows.add(
                        MigratedComparisonRow(
                            id = stmt.getText(COL_IDX_0),
                            scopeCollectionId = stmt.getText(COL_IDX_1),
                            ts = stmt.getText(COL_IDX_2),
                            orderingJson = stmt.getText(COL_IDX_3),
                            createdAt = stmt.getText(COL_IDX_4),
                            hlc = stmt.getText(COL_IDX_5),
                            isLocalDirty = stmt.getLong(COL_IDX_6) != 0L,
                        )
                    )
                }
            }
        }
    return rows
}

private fun rewriteComparisonGroupsInConn(
    connection: SQLiteConnection,
    grouped: Map<String, List<CanonicalComparisonCandidate>>,
) {
    val groupsToRewrite = grouped.values.filter(::comparisonGroupNeedsRewrite)
    if (groupsToRewrite.isEmpty()) return
    connection.prepare("DELETE FROM `comparisons` WHERE `id` = ?").use { delStmt ->
        for (group in groupsToRewrite) {
            for (candidate in group) {
                delStmt.reset()
                delStmt.bindText(BIND_IDX_1, candidate.row.id)
                delStmt.step()
            }
        }
    }
    upsertRewrittenComparisonsV29(connection, groupsToRewrite)
}

private fun comparisonGroupNeedsRewrite(group: List<CanonicalComparisonCandidate>): Boolean {
    if (group.size > 1) return true
    val single = group.first()
    val row = single.row
    return row.scopeCollectionId != WANT_TO_READ_COLLECTION_ID ||
        row.id != single.canonicalId ||
        row.orderingJson != single.canonicalOrderingJson
}

private fun upsertRewrittenComparisonsV29(
    connection: SQLiteConnection,
    groups: List<List<CanonicalComparisonCandidate>>,
) {
    val upsertSql =
        "INSERT INTO `comparisons` " +
            "(`id`, `ts`, `scopeCollectionId`, `orderingJson`, `createdAt`, `hlc`, `isLocalDirty`) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT(`id`) DO UPDATE SET " +
            "`scopeCollectionId` = excluded.`scopeCollectionId`, " +
            "`orderingJson` = excluded.`orderingJson`, " +
            "`hlc` = CASE WHEN excluded.`hlc` > `comparisons`.`hlc` THEN excluded.`hlc` ELSE `comparisons`.`hlc` END, " +
            "`isLocalDirty` = MAX(`comparisons`.`isLocalDirty`, excluded.`isLocalDirty`)"
    connection.prepare(upsertSql).use { insStmt ->
        for (group in groups) {
            val winner = mergeComparisonGroup(group)
            insStmt.reset()
            insStmt.bindText(BIND_IDX_1, winner.id)
            insStmt.bindText(BIND_IDX_2, winner.ts)
            insStmt.bindText(BIND_IDX_3, WANT_TO_READ_COLLECTION_ID)
            insStmt.bindText(BIND_IDX_4, winner.orderingJson)
            insStmt.bindText(BIND_IDX_5, winner.createdAt)
            insStmt.bindText(BIND_IDX_6, winner.hlc)
            insStmt.bindLong(BIND_IDX_7, if (winner.isLocalDirty) 1L else 0L)
            insStmt.step()
        }
    }
}

private fun mergeComparisonGroup(group: List<CanonicalComparisonCandidate>): MigratedComparisonRow {
    val sorted = group.sortedWith(COMPARISON_WINNER_COMPARATOR)
    val base = sorted.first()
    var mergedHlc = base.row.hlc
    var anyDirty = false
    for (candidate in group) {
        mergedHlc = maxHlc(mergedHlc, candidate.row.hlc)
        if (candidate.row.isLocalDirty) anyDirty = true
    }
    return MigratedComparisonRow(
        id = base.canonicalId,
        scopeCollectionId = WANT_TO_READ_COLLECTION_ID,
        ts = base.row.ts,
        orderingJson = base.canonicalOrderingJson,
        createdAt = base.row.createdAt,
        hlc = mergedHlc,
        isLocalDirty = anyDirty,
    )
}

private val COMPARISON_WINNER_COMPARATOR: Comparator<CanonicalComparisonCandidate> =
    Comparator { a, b ->
        val hlcCmp = compareHlc(b.row.hlc, a.row.hlc)
        if (hlcCmp != 0) {
            hlcCmp
        } else {
            val scopeCmp =
                (b.row.scopeCollectionId == WANT_TO_READ_COLLECTION_ID).compareTo(
                    a.row.scopeCollectionId == WANT_TO_READ_COLLECTION_ID
                )
            if (scopeCmp != 0) scopeCmp else a.row.id.compareTo(b.row.id)
        }
    }

private fun cleanupLegacyCollectionGeneratorsV29(
    connection: SQLiteConnection,
    legacyWantIds: Set<String>,
) {
    connection.prepare("DELETE FROM `collection_generators` WHERE `collectionId` = ?").use { stmt ->
        for (legacyId in legacyWantIds) {
            stmt.reset()
            stmt.bindText(BIND_IDX_1, legacyId)
            stmt.step()
        }
    }
    connection
        .prepare(
            "UPDATE `collection_generators` SET `currentEntryId` = NULL, `drawnAt` = NULL " +
                "WHERE `currentEntryId` = ?"
        )
        .use { stmt ->
            for (legacyId in legacyWantIds) {
                stmt.reset()
                stmt.bindText(BIND_IDX_1, legacyId)
                stmt.step()
            }
        }
}

private fun repointLegacyMergedEntriesV29(
    connection: SQLiteConnection,
    legacyWantIds: Set<String>,
) {
    connection
        .prepare(
            "UPDATE `entries` SET `mergedIntoId` = ? " + "WHERE `mergedIntoId` = ? AND `id` != ?"
        )
        .use { stmt ->
            for (legacyId in legacyWantIds) {
                stmt.reset()
                stmt.bindText(BIND_IDX_1, WANT_TO_READ_COLLECTION_ID)
                stmt.bindText(BIND_IDX_2, legacyId)
                stmt.bindText(BIND_IDX_3, WANT_TO_READ_COLLECTION_ID)
                stmt.step()
            }
        }
}

private fun cleanupWantTombstonesV29(
    connection: SQLiteConnection,
    legacyWantIds: Set<String>,
) {
    val liveQueueHlcs = loadLiveQueueMembershipHlcsV29(connection)
    val plan = buildMembershipTombstonePlanV29(connection, legacyWantIds, liveQueueHlcs)
    resolveDominatingQueueTombstonesV29(connection, plan.dominatingConflicts)
    val allDeleteKeys =
        buildList(plan.keysToDelete.size + plan.dominatingConflicts.size) {
            addAll(plan.keysToDelete)
            for (conflict in plan.dominatingConflicts) {
                add(conflict.naturalKey)
            }
        }
    deleteTombstonesByNaturalKeysV29(connection, TOMBSTONE_ENTITY_COLLECTION_ENTRY, allDeleteKeys)
    deleteLegacyKeyedTombstonesV29(connection, TOMBSTONE_ENTITY_ENTRY, legacyWantIds)
    deleteLegacyKeyedTombstonesV29(connection, TOMBSTONE_ENTITY_COLLECTION_GENERATOR, legacyWantIds)
}

private fun buildMembershipTombstonePlanV29(
    connection: SQLiteConnection,
    legacyWantIds: Set<String>,
    liveQueueHlcs: Map<String, String>,
): MembershipTombstonePlan {
    val plan = MembershipTombstonePlan()
    connection
        .prepare(
            "SELECT `naturalKey`, `hlc` FROM `sync_tombstones` " +
                "WHERE `entityType` = '$TOMBSTONE_ENTITY_COLLECTION_ENTRY'"
        )
        .use { stmt ->
            while (stmt.step()) {
                classifyMembershipTombstoneV29(
                    naturalKey = stmt.getText(COL_IDX_0),
                    tombHlc = stmt.getText(COL_IDX_1),
                    legacyWantIds = legacyWantIds,
                    liveQueueHlcs = liveQueueHlcs,
                    plan = plan,
                )
            }
        }
    return plan
}

private fun classifyMembershipTombstoneV29(
    naturalKey: String,
    tombHlc: String,
    legacyWantIds: Set<String>,
    liveQueueHlcs: Map<String, String>,
    plan: MembershipTombstonePlan,
) {
    val sep = naturalKey.indexOf('\u0000')
    if (sep <= 0) return
    val rawCol = naturalKey.substring(0, sep)
    val rawEntry = naturalKey.substring(sep + 1)
    if (rawCol in legacyWantIds || isLegacyWantCollectionId(rawCol)) {
        plan.keysToDelete.add(naturalKey)
        return
    }
    if (rawCol != WANT_TO_READ_COLLECTION_ID || rawEntry.isEmpty()) return
    val liveHlc = liveQueueHlcs[rawEntry] ?: return
    if (crdtTombstoneBeatsRecord(tombHlc, liveHlc)) {
        plan.dominatingConflicts.add(
            DominatingQueueTombstone(naturalKey, rawEntry, tombHlc, liveHlc)
        )
    } else {
        plan.keysToDelete.add(naturalKey)
    }
}

private fun resolveDominatingQueueTombstonesV29(
    connection: SQLiteConnection,
    conflicts: List<DominatingQueueTombstone>,
) {
    if (conflicts.isEmpty()) return
    val initialFlagHlc = readLocalSyncFlagV29(connection, FLAG_LOCAL_HLC)
    val clock = HlcClock(DEFAULT_LOCAL_HLC_NODE, initial = initialFlagHlc)
    val nowMs = System.currentTimeMillis()
    var maxBumpedHlc = initialFlagHlc
    connection
        .prepare(
            "UPDATE `collection_entries` SET `hlc` = ?, `isLocalDirty` = 1 " +
                "WHERE `collectionId` = ? AND `entryId` = ?"
        )
        .use { stmt ->
            for (conflict in conflicts) {
                val bumped = advanceHlcPastConflictV29(clock, conflict, nowMs)
                maxBumpedHlc = maxHlc(maxBumpedHlc, bumped)
                stmt.reset()
                stmt.bindText(BIND_IDX_1, bumped)
                stmt.bindText(BIND_IDX_2, WANT_TO_READ_COLLECTION_ID)
                stmt.bindText(BIND_IDX_3, conflict.entryId)
                stmt.step()
            }
        }
    if (!maxBumpedHlc.isNullOrBlank()) {
        upsertLocalSyncFlagV29(connection, FLAG_LOCAL_HLC, maxBumpedHlc)
    }
}

private fun advanceHlcPastConflictV29(
    clock: HlcClock,
    conflict: DominatingQueueTombstone,
    nowMs: Long,
): String {
    HlcTimestamp.parse(conflict.liveHlc)?.let { clock.witness(it, nowMs) }
    val parsedTomb = HlcTimestamp.parse(conflict.tombHlc)
    return if (parsedTomb != null) {
        clock.witness(parsedTomb, nowMs).encode()
    } else {
        clock.tick(nowMs).encode()
    }
}

private fun readLocalSyncFlagV29(connection: SQLiteConnection, key: String): String? {
    connection.prepare("SELECT `flagValue` FROM `local_sync_flags` WHERE `flagKey` = ?").use { stmt
        ->
        stmt.bindText(BIND_IDX_1, key)
        return if (stmt.step() && !stmt.isNull(COL_IDX_0)) stmt.getText(COL_IDX_0) else null
    }
}

private fun upsertLocalSyncFlagV29(connection: SQLiteConnection, key: String, value: String) {
    connection
        .prepare(
            "INSERT INTO `local_sync_flags` (`flagKey`, `flagValue`) VALUES (?, ?) " +
                "ON CONFLICT(`flagKey`) DO UPDATE SET `flagValue` = excluded.`flagValue`"
        )
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, key)
            stmt.bindText(BIND_IDX_2, value)
            stmt.step()
        }
}

private fun loadLiveQueueMembershipHlcsV29(connection: SQLiteConnection): Map<String, String> {
    val result = HashMap<String, String>()
    connection
        .prepare("SELECT `entryId`, `hlc` FROM `collection_entries` WHERE `collectionId` = ?")
        .use { stmt ->
            stmt.bindText(BIND_IDX_1, WANT_TO_READ_COLLECTION_ID)
            while (stmt.step()) {
                result[stmt.getText(COL_IDX_0)] = stmt.getText(COL_IDX_1)
            }
        }
    return result
}

private fun deleteLegacyKeyedTombstonesV29(
    connection: SQLiteConnection,
    entityType: String,
    legacyWantIds: Set<String>,
) {
    val keysToDelete = ArrayList<String>()
    connection.prepare("SELECT `naturalKey` FROM `sync_tombstones` WHERE `entityType` = ?").use {
        stmt ->
        stmt.bindText(BIND_IDX_1, entityType)
        while (stmt.step()) {
            val key = stmt.getText(COL_IDX_0)
            if (
                key == WANT_TO_READ_COLLECTION_ID ||
                    key in legacyWantIds ||
                    isLegacyWantCollectionId(key)
            ) {
                keysToDelete.add(key)
            }
        }
    }
    deleteTombstonesByNaturalKeysV29(connection, entityType, keysToDelete)
}

private fun deleteTombstonesByNaturalKeysV29(
    connection: SQLiteConnection,
    entityType: String,
    keys: List<String>,
) {
    if (keys.isEmpty()) return
    connection
        .prepare("DELETE FROM `sync_tombstones` WHERE `entityType` = ? AND `naturalKey` = ?")
        .use { stmt ->
            for (key in keys) {
                stmt.reset()
                stmt.bindText(BIND_IDX_1, entityType)
                stmt.bindText(BIND_IDX_2, key)
                stmt.step()
            }
        }
}

private fun deleteLegacyWantCollectionsV29(
    connection: SQLiteConnection,
    legacyWantIds: Set<String>,
) {
    connection.prepare("DELETE FROM `collection_specs` WHERE `collectionId` = ?").use { stmt ->
        for (legacyId in legacyWantIds) {
            stmt.reset()
            stmt.bindText(BIND_IDX_1, legacyId)
            stmt.step()
        }
    }
    connection.prepare("DELETE FROM `entry_identifiers` WHERE `entryId` = ?").use { stmt ->
        for (legacyId in legacyWantIds) {
            stmt.reset()
            stmt.bindText(BIND_IDX_1, legacyId)
            stmt.step()
        }
    }
    connection.prepare("DELETE FROM `entries` WHERE `id` = ?").use { stmt ->
        for (legacyId in legacyWantIds) {
            stmt.reset()
            stmt.bindText(BIND_IDX_1, legacyId)
            stmt.step()
        }
    }
}
