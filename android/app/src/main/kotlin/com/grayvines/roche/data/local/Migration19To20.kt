package com.grayvines.roche.data.local

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Room v19 → v20 schema upgrade: Adds `fetchFullContent` to `feed_sources` so RSS/Atom
 * subscriptions can opt in to fetching full article HTML from the original web page.
 */
internal fun migrateSchemaV19ToV20(connection: SQLiteConnection) {
    connection.execSQL(
        "ALTER TABLE `feed_sources` ADD COLUMN `fetchFullContent` INTEGER NOT NULL DEFAULT 0"
    )
}
