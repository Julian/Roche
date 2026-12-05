package com.grayvines.roche.data.local

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Room v17 → v18 schema upgrade: Adds `includeShorts` to `feed_sources` so YouTube subscriptions
 * can opt in to ingesting YouTube Shorts (defaulting to false / excluded).
 */
internal fun migrateSchemaV17ToV18(connection: SQLiteConnection) {
    connection.execSQL(
        "ALTER TABLE `feed_sources` ADD COLUMN `includeShorts` INTEGER NOT NULL DEFAULT 0"
    )
}
