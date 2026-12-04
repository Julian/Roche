@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.grayvines.roche.core.canonicalizeUrlMatchKey

/**
 * Room v16 → v17 schema upgrade: Adds indexed `urlMatchKey` columns to `entries` and `board_items`
 * and backfills existing rows using [canonicalizeUrlMatchKey] so board ↔ feed matching (feed
 * badges, coupled dismissal, finished/progress sync, and live reader HN discussion links) runs in
 * O(log N) across URL variants.
 */
private const val BIND_EXTERNAL_ID = 3

internal fun migrateSchemaV16ToV17(connection: SQLiteConnection) {
    connection.execSQL("ALTER TABLE `entries` ADD COLUMN `urlMatchKey` TEXT")
    connection.execSQL("ALTER TABLE `board_items` ADD COLUMN `urlMatchKey` TEXT")

    // Temporarily drop Room's unscoped entries_fts UPDATE triggers so backfilling the non-FTS
    // urlMatchKey column does not trigger an O(N) FTS5 delete+reinsert pass across the catalog.
    val hasEntriesFts = hasSqliteObject(connection, "entries_fts")
    if (hasEntriesFts) {
        connection.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_entries_fts_BEFORE_UPDATE")
        connection.execSQL("DROP TRIGGER IF EXISTS room_fts_content_sync_entries_fts_AFTER_UPDATE")
    }
    try {
        backfillEntryUrlMatchKeys(connection)
    } finally {
        if (hasEntriesFts) {
            connection.execSQL(
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entries_fts_BEFORE_UPDATE " +
                    "BEFORE UPDATE ON `entries` BEGIN " +
                    "DELETE FROM `entries_fts` WHERE `rowid`=OLD.`rowid`; END"
            )
            connection.execSQL(
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_entries_fts_AFTER_UPDATE " +
                    "AFTER UPDATE ON `entries` BEGIN " +
                    "INSERT INTO `entries_fts`(`rowid`, `title`, `creatorsJson`, `url`, `summary`) " +
                    "VALUES (NEW.`rowid`, NEW.`title`, NEW.`creatorsJson`, NEW.`url`, NEW.`summary`); END"
            )
        }
    }
    backfillBoardItemUrlMatchKeys(connection)

    // Create secondary indexes after backfilling so SQLite builds them in one sorted bulk pass.
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_entries_urlMatchKey` ON `entries` (`urlMatchKey`)"
    )
    connection.execSQL(
        "CREATE INDEX IF NOT EXISTS `index_board_items_urlMatchKey` " +
            "ON `board_items` (`urlMatchKey`)"
    )
}

private fun hasSqliteObject(connection: SQLiteConnection, name: String): Boolean =
    connection.prepare("SELECT 1 FROM sqlite_master WHERE name = ? LIMIT 1").use { stmt ->
        stmt.bindText(1, name)
        stmt.step()
    }

private fun backfillEntryUrlMatchKeys(connection: SQLiteConnection) {
    val updates = ArrayList<Pair<String, String>>()
    connection
        .prepare("SELECT `id`, `url` FROM `entries` WHERE `url` IS NOT NULL AND TRIM(`url`) != ''")
        .use { stmt ->
            while (stmt.step()) {
                val id = stmt.getText(0)
                val url = stmt.getText(1)
                canonicalizeUrlMatchKey(url)?.let { key -> updates.add(id to key) }
            }
        }
    if (updates.isEmpty()) return
    connection.prepare("UPDATE `entries` SET `urlMatchKey` = ? WHERE `id` = ?").use { stmt ->
        for ((id, key) in updates) {
            stmt.reset()
            stmt.bindText(1, key)
            stmt.bindText(2, id)
            stmt.step()
        }
    }
}

private fun backfillBoardItemUrlMatchKeys(connection: SQLiteConnection) {
    val updates = ArrayList<Triple<String, String, String>>()
    connection
        .prepare("SELECT `boardId`, `externalId`, `url` FROM `board_items` WHERE TRIM(`url`) != ''")
        .use { stmt ->
            while (stmt.step()) {
                val boardId = stmt.getText(0)
                val externalId = stmt.getText(1)
                val url = stmt.getText(2)
                canonicalizeUrlMatchKey(url)?.let { key ->
                    updates.add(Triple(boardId, externalId, key))
                }
            }
        }
    if (updates.isEmpty()) return
    connection
        .prepare(
            "UPDATE `board_items` SET `urlMatchKey` = ? WHERE `boardId` = ? AND `externalId` = ?"
        )
        .use { stmt ->
            for ((boardId, externalId, key) in updates) {
                stmt.reset()
                stmt.bindText(1, key)
                stmt.bindText(2, boardId)
                stmt.bindText(BIND_EXTERNAL_ID, externalId)
                stmt.step()
            }
        }
}
