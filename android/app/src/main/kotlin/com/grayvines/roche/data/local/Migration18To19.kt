package com.grayvines.roche.data.local

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Room v18 -> v19 schema upgrade:
 * 1. Adds local-only `ep_component_cache` table (excluded from sync and `table_revisions`) so cold
 *    app launches skip re-solving unchanged EP connected components.
 * 2. Adds composite index `(collectionId, addedAt, entryId)` on `collection_entries` so recent-add
 *    collection previews (e.g. `want_to_read`) avoid temp B-tree sorting.
 */
internal fun migrateSchemaV18ToV19(connection: SQLiteConnection) {
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `ep_component_cache` (" +
            "`digest` BLOB NOT NULL, " +
            "`itemCount` INTEGER NOT NULL, " +
            "`scoresBlob` BLOB NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`digest`))"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_ep_component_cache_updatedAt_digest` " +
            "ON `ep_component_cache` (`updatedAt`, `digest`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_collection_entries_collectionId_addedAt_entryId` " +
            "ON `collection_entries` (`collectionId`, `addedAt`, `entryId`)"
    )
}
