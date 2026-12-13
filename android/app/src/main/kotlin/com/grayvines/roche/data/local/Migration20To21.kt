package com.grayvines.roche.data.local

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

/**
 * Room v20 → v21 schema upgrade:
 * - Adds per-podcast synced feed settings columns to `feed_sources` (`skipIntroSecs`,
 *   `skipEndingSecs`, `skipSilence`, `newEpisodesAction`, `includeFilter`, `excludeFilter`,
 *   `minDurationSecs`).
 * - Adds `videoUrl` to `entry_content` for video podcast enclosure ingestion and sync.
 */
internal fun migrateSchemaV20ToV21(connection: SQLiteConnection) {
    connection.execSQL(
        "ALTER TABLE `feed_sources` ADD COLUMN `skipIntroSecs` INTEGER NOT NULL DEFAULT 0"
    )
    connection.execSQL(
        "ALTER TABLE `feed_sources` ADD COLUMN `skipEndingSecs` INTEGER NOT NULL DEFAULT 0"
    )
    connection.execSQL("ALTER TABLE `feed_sources` ADD COLUMN `skipSilence` INTEGER")
    connection.execSQL(
        "ALTER TABLE `feed_sources` ADD COLUMN `newEpisodesAction` TEXT NOT NULL DEFAULT 'inbox'"
    )
    connection.execSQL(
        "ALTER TABLE `feed_sources` ADD COLUMN `includeFilter` TEXT NOT NULL DEFAULT ''"
    )
    connection.execSQL(
        "ALTER TABLE `feed_sources` ADD COLUMN `excludeFilter` TEXT NOT NULL DEFAULT ''"
    )
    connection.execSQL("ALTER TABLE `feed_sources` ADD COLUMN `minDurationSecs` INTEGER")
    connection.execSQL("ALTER TABLE `entry_content` ADD COLUMN `videoUrl` TEXT")
}
