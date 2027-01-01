@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

private const val SCHEMA_VERSION_21 = 21
private const val SCHEMA_VERSION_22 = 22
private const val SCHEMA_VERSION_23 = 23
private const val SCHEMA_VERSION_24 = 24
private const val SCHEMA_VERSION_25 = 25
private const val SCHEMA_VERSION_26 = 26
private const val SCHEMA_VERSION_27 = 27
private const val SCHEMA_VERSION_28 = 28
private const val SCHEMA_VERSION_29 = 29
private const val SCHEMA_VERSION_30 = 30
private const val COL_IS_LOCAL_DIRTY = "isLocalDirty"
private const val COL_HLC = "hlc"

internal fun hasDiscussionsSqlExpr(columnRef: String): String =
    "CASE WHEN (INSTR($columnRef, 'discussions') > 0 OR INSTR($columnRef, '\\u') > 0) " +
        "AND json_valid($columnRef) " +
        "AND json_type($columnRef, '$.discussions') = 'array' " +
        "AND json_array_length($columnRef, '$.discussions') > 0 " +
        "THEN 1 ELSE 0 END"

internal val MIGRATION_21_22: Migration =
    object : Migration(SCHEMA_VERSION_21, SCHEMA_VERSION_22) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                "ALTER TABLE `feed_sources` ADD COLUMN `showInInbox` INTEGER NOT NULL DEFAULT 1"
            )
        }
    }

internal val MIGRATION_22_23: Migration =
    object : Migration(SCHEMA_VERSION_22, SCHEMA_VERSION_23) {
        private val droppedIndices: List<String> =
            listOf(
                "index_entries_publishedAt_createdAt",
                "index_entries_createdAt",
                "index_entries_isLocalDirty",
                "index_entry_content_contentType",
                "index_entry_state_isCachedOffline",
                "index_collection_entries_addedAt",
                "index_collection_entries_isLocalDirty",
                "index_consumption_log_createdAt",
                "index_consumption_log_isLocalDirty",
                "index_comparisons_createdAt",
                "index_comparisons_isLocalDirty",
                "index_board_items_url",
            )

        private val createdIndices: List<Pair<String, List<List<String>>>> =
            listOf(
                "entries" to listOf(listOf(COL_IS_LOCAL_DIRTY, "updatedAt")),
                "collection_entries" to listOf(listOf(COL_IS_LOCAL_DIRTY, COL_HLC)),
                "collection_generators" to
                    listOf(listOf("currentEntryId"), listOf(COL_IS_LOCAL_DIRTY)),
                "consumption_log" to listOf(listOf(COL_IS_LOCAL_DIRTY, COL_HLC)),
                "comparisons" to listOf(listOf(COL_IS_LOCAL_DIRTY, COL_HLC)),
                "sync_tombstones" to listOf(listOf(COL_IS_LOCAL_DIRTY, "entityType")),
            )

        override suspend fun migrate(connection: SQLiteConnection) {
            for (indexName in droppedIndices) {
                connection.execSQL("DROP INDEX IF EXISTS `$indexName`")
            }
            for ((table, indexColSets) in createdIndices) {
                for (cols in indexColSets) {
                    val indexName = "index_${table}_${cols.joinToString("_")}"
                    val colsSql = cols.joinToString(", ") { "`$it`" }
                    connection.execSQL(
                        "CREATE INDEX IF NOT EXISTS `$indexName` ON `$table` ($colsSql)"
                    )
                }
            }
            reinstallSchemaTriggers(connection)
        }
    }

internal val MIGRATION_23_24: Migration =
    object : Migration(SCHEMA_VERSION_23, SCHEMA_VERSION_24) {
        override suspend fun migrate(connection: SQLiteConnection) {
            rebuildEntryContentTableV24(connection)
            rebuildEntriesTableV24(connection)
            connection.execSQL("ALTER TABLE `entries_v24` RENAME TO `entries`")
            connection.execSQL("ALTER TABLE `entry_content_v24` RENAME TO `entry_content`")
            createEntriesV24Indices(connection)
            recreateFts5SyncTriggersV24(connection)
            connection.execSQL("INSERT INTO `entries_fts`(`entries_fts`) VALUES('rebuild')")
            connection.execSQL(
                "INSERT INTO `entry_content_fts`(`entry_content_fts`) VALUES('rebuild')"
            )
            reinstallSchemaTriggers(connection)
        }
    }

internal val MIGRATION_24_25: Migration =
    object : Migration(SCHEMA_VERSION_24, SCHEMA_VERSION_25) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE `feed_sources` ADD COLUMN `volumeBoost` TEXT")
            reinstallSchemaTriggers(connection)
        }
    }

internal val MIGRATION_25_26: Migration =
    object : Migration(SCHEMA_VERSION_25, SCHEMA_VERSION_26) {
        override suspend fun migrate(connection: SQLiteConnection) {
            createSimulcastLinkTablesV26(connection)
            reinstallSchemaTriggers(connection)
        }
    }

internal val MIGRATION_26_27: Migration =
    object : Migration(SCHEMA_VERSION_26, SCHEMA_VERSION_27) {
        override suspend fun migrate(connection: SQLiteConnection) {
            createRebroadcastTablesV27(connection)
            reinstallSchemaTriggers(connection)
        }
    }

internal val MIGRATION_27_28: Migration =
    object : Migration(SCHEMA_VERSION_27, SCHEMA_VERSION_28) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                "ALTER TABLE `entry_state` ADD COLUMN `sortTs` TEXT NOT NULL DEFAULT ''"
            )
            connection.execSQL(
                "UPDATE `entry_state` SET `sortTs` = COALESCE(" +
                    "(SELECT COALESCE(`publishedAt`, `createdAt`) " +
                    "FROM `entries` WHERE `entries`.`id` = `entry_state`.`entryId`), '')"
            )
            connection.execSQL("DROP INDEX IF EXISTS `index_entry_state_inboxState`")
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_entry_state_inboxState_sortTs_entryId` " +
                    "ON `entry_state` (`inboxState` ASC, `sortTs` DESC, `entryId` DESC)"
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_entry_state_progress_entryId` " +
                    "ON `entry_state` (`progress`, `entryId`)"
            )
            reinstallSchemaTriggers(connection)
        }
    }

internal val MIGRATION_28_29: Migration =
    object : Migration(SCHEMA_VERSION_28, SCHEMA_VERSION_29) {
        override suspend fun migrate(connection: SQLiteConnection) {
            migrateUnifyWantQueueV29(connection)
            reinstallSchemaTriggers(connection)
        }
    }

internal val MIGRATION_29_30: Migration =
    object : Migration(SCHEMA_VERSION_29, SCHEMA_VERSION_30) {
        override suspend fun migrate(connection: SQLiteConnection) {
            createFamiliarityCacheTablesV30(connection)
            reinstallSchemaTriggers(connection)
        }
    }

internal fun createFamiliarityCacheTablesV30(connection: SQLiteConnection) {
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `entry_familiarity_cache` (" +
            "`entryId` TEXT NOT NULL, " +
            "`entryKind` TEXT NOT NULL, " +
            "`playCount` INTEGER NOT NULL, " +
            "`lastConsumedMs` INTEGER, " +
            "PRIMARY KEY(`entryId`))"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS " +
            "`index_entry_familiarity_cache_entryKind_playCount_lastConsumedMs_entryId` " +
            "ON `entry_familiarity_cache` " +
            "(`entryKind` ASC, `playCount` DESC, `lastConsumedMs` DESC, `entryId` ASC)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS " +
            "`index_entry_familiarity_cache_entryKind_lastConsumedMs_entryId` " +
            "ON `entry_familiarity_cache` " +
            "(`entryKind` ASC, `lastConsumedMs` DESC, `entryId` ASC)"
    )
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `entry_familiarity_cache_meta` (" +
            "`cacheScope` TEXT NOT NULL, " +
            "`cacheVersion` INTEGER NOT NULL, " +
            "`sourceRevision` TEXT NOT NULL, " +
            "`updatedAt` INTEGER NOT NULL, " +
            "PRIMARY KEY(`cacheScope`))"
    )
}

internal fun createRebroadcastTablesV27(connection: SQLiteConnection) {
    createRebroadcastLinksTableV27(connection)
    createRebroadcastCuesTableV27(connection)
}

private fun createRebroadcastLinksTableV27(connection: SQLiteConnection) {
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `rebroadcast_links` (" +
            "`original_entry_id` TEXT NOT NULL, " +
            "`rebroadcast_entry_id` TEXT NOT NULL, " +
            "`status` TEXT NOT NULL DEFAULT 'linked', " +
            "`origin` TEXT NOT NULL DEFAULT 'auto_match', " +
            "`confidence` REAL, " +
            "`match_tier` TEXT, " +
            "`reasons_json` TEXT NOT NULL DEFAULT '[]', " +
            "`has_updates` INTEGER NOT NULL DEFAULT 0, " +
            "`update_reasons_json` TEXT NOT NULL DEFAULT '[]', " +
            "`created_at` TEXT NOT NULL, " +
            "`updated_at` TEXT NOT NULL, " +
            "`hlc` TEXT NOT NULL DEFAULT '', " +
            "`is_local_dirty` INTEGER NOT NULL DEFAULT 0, " +
            "PRIMARY KEY(`original_entry_id`, `rebroadcast_entry_id`), " +
            "FOREIGN KEY(`original_entry_id`) REFERENCES `entries`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE , " +
            "FOREIGN KEY(`rebroadcast_entry_id`) REFERENCES `entries`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE )"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_rebroadcast_links_original_entry_id` " +
            "ON `rebroadcast_links` (`original_entry_id`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_rebroadcast_links_rebroadcast_entry_id` " +
            "ON `rebroadcast_links` (`rebroadcast_entry_id`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_rebroadcast_links_is_local_dirty` " +
            "ON `rebroadcast_links` (`is_local_dirty`)"
    )
}

private fun createRebroadcastCuesTableV27(connection: SQLiteConnection) {
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `rebroadcast_cues` (" +
            "`entry_id` TEXT NOT NULL, " +
            "`status` TEXT NOT NULL DEFAULT 'detected', " +
            "`cues_json` TEXT NOT NULL DEFAULT '[]', " +
            "`has_updates` INTEGER NOT NULL DEFAULT 0, " +
            "`update_reasons_json` TEXT NOT NULL DEFAULT '[]', " +
            "`original_air_hint` TEXT, " +
            "`created_at` TEXT NOT NULL, " +
            "`updated_at` TEXT NOT NULL, " +
            "`hlc` TEXT NOT NULL DEFAULT '', " +
            "`is_local_dirty` INTEGER NOT NULL DEFAULT 0, " +
            "PRIMARY KEY(`entry_id`), " +
            "FOREIGN KEY(`entry_id`) REFERENCES `entries`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE )"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_rebroadcast_cues_is_local_dirty` " +
            "ON `rebroadcast_cues` (`is_local_dirty`)"
    )
}

internal fun createSimulcastLinkTablesV26(connection: SQLiteConnection) {
    createFeedLinksTableV26(connection)
    createEntryLinksTableV26(connection)
}

private fun createFeedLinksTableV26(connection: SQLiteConnection) {
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `feed_links` (" +
            "`feed_a_id` TEXT NOT NULL, " +
            "`feed_b_id` TEXT NOT NULL, " +
            "`status` TEXT NOT NULL DEFAULT 'linked', " +
            "`origin` TEXT NOT NULL DEFAULT 'manual', " +
            "`static_video_feed_id` TEXT, " +
            "`created_at` TEXT NOT NULL, " +
            "`updated_at` TEXT NOT NULL, " +
            "`hlc` TEXT NOT NULL DEFAULT '', " +
            "`is_local_dirty` INTEGER NOT NULL DEFAULT 0, " +
            "PRIMARY KEY(`feed_a_id`, `feed_b_id`), " +
            "FOREIGN KEY(`feed_a_id`) REFERENCES `feed_sources`(`collectionId`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE , " +
            "FOREIGN KEY(`feed_b_id`) REFERENCES `feed_sources`(`collectionId`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE , " +
            "FOREIGN KEY(`static_video_feed_id`) REFERENCES `feed_sources`(`collectionId`) " +
            "ON UPDATE NO ACTION ON DELETE SET NULL )"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_feed_links_feed_a_id` " + "ON `feed_links` (`feed_a_id`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_feed_links_feed_b_id` " + "ON `feed_links` (`feed_b_id`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_feed_links_static_video_feed_id` " +
            "ON `feed_links` (`static_video_feed_id`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_feed_links_is_local_dirty` " +
            "ON `feed_links` (`is_local_dirty`)"
    )
}

private fun createEntryLinksTableV26(connection: SQLiteConnection) {
    connection.execSQL(
        "CREATE TABLE IF NOT EXISTS `entry_links` (" +
            "`entry_a_id` TEXT NOT NULL, " +
            "`entry_b_id` TEXT NOT NULL, " +
            "`status` TEXT NOT NULL DEFAULT 'linked', " +
            "`origin` TEXT NOT NULL DEFAULT 'manual', " +
            "`confidence` REAL, " +
            "`created_at` TEXT NOT NULL, " +
            "`updated_at` TEXT NOT NULL, " +
            "`hlc` TEXT NOT NULL DEFAULT '', " +
            "`is_local_dirty` INTEGER NOT NULL DEFAULT 0, " +
            "PRIMARY KEY(`entry_a_id`, `entry_b_id`), " +
            "FOREIGN KEY(`entry_a_id`) REFERENCES `entries`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE , " +
            "FOREIGN KEY(`entry_b_id`) REFERENCES `entries`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE )"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_entry_links_entry_a_id` " +
            "ON `entry_links` (`entry_a_id`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_entry_links_entry_b_id` " +
            "ON `entry_links` (`entry_b_id`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_entry_links_is_local_dirty` " +
            "ON `entry_links` (`is_local_dirty`)"
    )
}

internal fun rebuildEntryContentTableV24(connection: SQLiteConnection) {
    connection.execSQL(
        "CREATE TABLE `entry_content_v24` (" +
            "`entryId` TEXT NOT NULL, " +
            "`contentType` TEXT NOT NULL, " +
            "`audioUrl` TEXT, " +
            "`videoUrl` TEXT, " +
            "`duration` TEXT, " +
            "`thumbnailMediaId` TEXT, " +
            "`fallbackFeedTitle` TEXT, " +
            "`contentText` TEXT, " +
            "`contentHtml` TEXT, " +
            "PRIMARY KEY(`entryId`), " +
            "FOREIGN KEY(`entryId`) REFERENCES `entries`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE )"
    )
    connection.execSQL(
        "INSERT INTO `entry_content_v24` (" +
            "`rowid`, `entryId`, `contentType`, `audioUrl`, `videoUrl`, `duration`, " +
            "`thumbnailMediaId`, `fallbackFeedTitle`, `contentText`, `contentHtml`" +
            ") SELECT " +
            "`rowid`, `entryId`, `contentType`, `audioUrl`, `videoUrl`, `duration`, " +
            "`thumbnailMediaId`, `fallbackFeedTitle`, `contentText`, `contentHtml` " +
            "FROM `entry_content`"
    )
    connection.execSQL("DROP TABLE `entry_content`")
}

internal fun rebuildEntriesTableV24(connection: SQLiteConnection) {
    val hasDiscussionsExpr = hasDiscussionsSqlExpr("`metadataJson`")
    connection.execSQL(
        "CREATE TABLE `entries_v24` (" +
            "`id` TEXT NOT NULL, " +
            "`kind` TEXT NOT NULL, " +
            "`title` TEXT NOT NULL, " +
            "`creatorsJson` TEXT NOT NULL, " +
            "`url` TEXT, " +
            "`publishedAt` TEXT, " +
            "`releaseYear` INTEGER, " +
            "`thumbnailUrl` TEXT, " +
            "`mergedIntoId` TEXT, " +
            "`createdAt` TEXT NOT NULL, " +
            "`updatedAt` TEXT NOT NULL, " +
            "`hlc` TEXT NOT NULL, " +
            "`isLocalDirty` INTEGER NOT NULL, " +
            "`urlMatchKey` TEXT, " +
            "`hasDiscussions` INTEGER NOT NULL, " +
            "`summary` TEXT, " +
            "`metadataJson` TEXT NOT NULL, " +
            "PRIMARY KEY(`id`))"
    )
    connection.execSQL(
        "INSERT INTO `entries_v24` (" +
            "`rowid`, `id`, `kind`, `title`, `creatorsJson`, `url`, `publishedAt`, " +
            "`releaseYear`, `thumbnailUrl`, `mergedIntoId`, `createdAt`, `updatedAt`, " +
            "`hlc`, `isLocalDirty`, `urlMatchKey`, `hasDiscussions`, `summary`, `metadataJson`" +
            ") SELECT " +
            "`rowid`, `id`, `kind`, `title`, `creatorsJson`, `url`, `publishedAt`, " +
            "`releaseYear`, `thumbnailUrl`, `mergedIntoId`, `createdAt`, `updatedAt`, " +
            "`hlc`, `isLocalDirty`, `urlMatchKey`, $hasDiscussionsExpr, `summary`, `metadataJson` " +
            "FROM `entries`"
    )
    connection.execSQL("DROP TABLE `entries`")
}

internal fun createEntriesV24Indices(connection: SQLiteConnection) {
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_entries_kind_mergedIntoId` " +
            "ON `entries` (`kind`, `mergedIntoId`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_entries_mergedIntoId` ON `entries` (`mergedIntoId`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_entries_urlMatchKey` ON `entries` (`urlMatchKey`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_entries_updatedAt` ON `entries` (`updatedAt`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_entries_isLocalDirty_updatedAt` " +
            "ON `entries` (`isLocalDirty`, `updatedAt`)"
    )
}

internal fun recreateFts5SyncTriggersV24(connection: SQLiteConnection) {
    val entriesFtsCols = "`rowid`, `title`, `creatorsJson`, `url`, `summary`"
    val entriesFtsVals = "NEW.`rowid`, NEW.`title`, NEW.`creatorsJson`, NEW.`url`, NEW.`summary`"
    connection.execSQL(
        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entries_fts_BEFORE_UPDATE " +
            "BEFORE UPDATE ON `entries` BEGIN " +
            "DELETE FROM `entries_fts` WHERE `rowid`=OLD.`rowid`; END"
    )
    connection.execSQL(
        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entries_fts_BEFORE_DELETE " +
            "BEFORE DELETE ON `entries` BEGIN " +
            "DELETE FROM `entries_fts` WHERE `rowid`=OLD.`rowid`; END"
    )
    connection.execSQL(
        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entries_fts_AFTER_UPDATE " +
            "AFTER UPDATE ON `entries` BEGIN " +
            "INSERT INTO `entries_fts`($entriesFtsCols) VALUES ($entriesFtsVals); END"
    )
    connection.execSQL(
        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entries_fts_AFTER_INSERT " +
            "AFTER INSERT ON `entries` BEGIN " +
            "INSERT INTO `entries_fts`($entriesFtsCols) VALUES ($entriesFtsVals); END"
    )

    val contentFtsCols = "`rowid`, `contentText`, `contentHtml`, `fallbackFeedTitle`"
    val contentFtsVals =
        "NEW.`rowid`, NEW.`contentText`, NEW.`contentHtml`, NEW.`fallbackFeedTitle`"
    connection.execSQL(
        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entry_content_fts_BEFORE_UPDATE " +
            "BEFORE UPDATE ON `entry_content` BEGIN " +
            "DELETE FROM `entry_content_fts` WHERE `rowid`=OLD.`rowid`; END"
    )
    connection.execSQL(
        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entry_content_fts_BEFORE_DELETE " +
            "BEFORE DELETE ON `entry_content` BEGIN " +
            "DELETE FROM `entry_content_fts` WHERE `rowid`=OLD.`rowid`; END"
    )
    connection.execSQL(
        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entry_content_fts_AFTER_UPDATE " +
            "AFTER UPDATE ON `entry_content` BEGIN " +
            "INSERT INTO `entry_content_fts`($contentFtsCols) VALUES ($contentFtsVals); END"
    )
    connection.execSQL(
        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entry_content_fts_AFTER_INSERT " +
            "AFTER INSERT ON `entry_content` BEGIN " +
            "INSERT INTO `entry_content_fts`($contentFtsCols) VALUES ($contentFtsVals); END"
    )
}
