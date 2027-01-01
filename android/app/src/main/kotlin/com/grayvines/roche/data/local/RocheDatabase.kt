@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import android.content.Context
import android.os.Process
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.withReadTransaction
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlin.coroutines.CoroutineContext

@Database(
    entities =
        [
            EntryEntity::class,
            EntryContentEntity::class,
            EntryStateEntity::class,
            EntryFtsEntity::class,
            EntryContentFtsEntity::class,
            EntryIdentifierEntity::class,
            FeedSourceEntity::class,
            CollectionSpecEntity::class,
            CollectionEntryEntity::class,
            CollectionGeneratorEntity::class,
            ConsumptionLogEntity::class,
            ComparisonEntity::class,
            TombstoneEntity::class,
            LocalSyncFlagEntity::class,
            TableRevisionEntity::class,
            EpComponentCacheEntity::class,
            EntryFamiliarityCacheEntity::class,
            EntryFamiliarityCacheMetaEntity::class,
            BoardEntity::class,
            BoardItemEntity::class,
            BoardItemStateEntity::class,
            FeedLinkEntity::class,
            EntryLinkEntity::class,
            RebroadcastLinkEntity::class,
            RebroadcastCueEntity::class,
        ],
    version = 30,
    exportSchema = true,
)
abstract class RocheDatabase : RoomDatabase() {
    internal val writeLock: DbWriteLock = DbWriteLock()

    private val compositeDao: RocheDao by lazy { CompositeRocheDao(this) }

    fun dao(): RocheDao = compositeDao

    abstract fun inboxDao(): InboxDao

    abstract fun inboxBatchDismissDao(): InboxBatchDismissDao

    abstract fun feedDao(): FeedDao

    abstract fun catalogEntryDao(): CatalogEntryDao

    abstract fun collectionDao(): CollectionDao

    abstract fun diaryDao(): DiaryDao

    abstract fun syncDao(): SyncDao

    abstract fun boardDao(): BoardDao

    abstract fun listStatusDao(): ListStatusDao

    abstract fun simulcastDao(): SimulcastDao

    abstract fun rebroadcastDao(): RebroadcastDao

    abstract fun familiarityDao(): FamiliarityDao

    internal suspend fun <T> inWriteTx(block: suspend () -> T): T =
        writeLock.withWriteTx(syncDao(), block = block)

    internal suspend fun <T> inBackgroundWriteTx(block: suspend () -> T): T =
        writeLock.withBackgroundWriteTx(syncDao(), block)

    internal suspend fun <T> inReadTx(block: suspend () -> T): T =
        if (writeLock.isHeldByCurrentCoroutine()) {
            syncDao().executeInTransaction(block)
        } else {
            withReadTransaction { block() }
        }

    companion object {
        private const val DATABASE_NAME = "roche.db"

        internal fun schemaCallback(): Callback = RocheSchemaCallback

        internal fun createInMemory(
            queryCoroutineContext: CoroutineContext? = null,
            allowMainThreadQueries: Boolean = false,
        ): RocheDatabase =
            Room.inMemoryDatabaseBuilder<RocheDatabase>()
                .setDriver(ConfiguredBundledSQLiteDriver())
                .addCallback(schemaCallback())
                .apply {
                    if (queryCoroutineContext != null) {
                        setQueryCoroutineContext(queryCoroutineContext)
                    }
                    if (allowMainThreadQueries) {
                        allowMainThreadQueries()
                    }
                }
                .build()

        fun create(context: Context): RocheDatabase =
            Room.databaseBuilder<RocheDatabase>(context.applicationContext, DATABASE_NAME)
                .setDriver(ConfiguredBundledSQLiteDriver())
                .addCallback(schemaCallback())
                .addMigrations(
                    MIGRATION_21_22,
                    MIGRATION_22_23,
                    MIGRATION_23_24,
                    MIGRATION_24_25,
                    MIGRATION_25_26,
                    MIGRATION_26_27,
                    MIGRATION_27_28,
                    MIGRATION_28_29,
                    MIGRATION_29_30,
                )
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}

private const val TABLE_ENTRIES = "entries"
private const val TABLE_ENTRY_STATE = "entry_state"
private const val COL_IS_LOCAL_DIRTY = "isLocalDirty"
private const val COL_IS_LOCAL_DIRTY_SNAKE = "is_local_dirty"
private const val COL_IS_SNAPSHOT_DIRTY = "isSnapshotDirty"
private const val COL_HAS_DISCUSSIONS = "hasDiscussions"
private const val COL_SORT_TS = "sortTs"
private const val TABLE_INFO_NAME_COL = 1
private const val TR_ENTRIES_HAS_DISCUSSIONS_AI = "tr_entries_has_discussions_ai"
private const val TR_ENTRIES_HAS_DISCUSSIONS_AU = "tr_entries_has_discussions_au"
private const val TR_ENTRY_STATE_SORT_TS_AI = "tr_entry_state_sort_ts_ai"
private const val TR_ENTRY_STATE_SORT_TS_AU = "tr_entry_state_sort_ts_au"
private const val TR_ENTRIES_SORT_TS_AU = "tr_entries_sort_ts_au"

internal fun reinstallSchemaTriggers(connection: SQLiteConnection) {
    RocheSchemaCallback.reinstallTableRevisionTriggers(connection)
    RocheSchemaCallback.reinstallHasDiscussionsTriggers(connection)
    RocheSchemaCallback.reinstallSortTsTriggers(connection)
}

private class CompositeRocheDao(private val db: RocheDatabase) :
    RocheDao,
    InboxDao by db.inboxDao(),
    InboxBatchDismissDao by db.inboxBatchDismissDao(),
    FeedDao by db.feedDao(),
    CatalogEntryDao by db.catalogEntryDao(),
    CollectionDao by db.collectionDao(),
    DiaryDao by db.diaryDao(),
    SyncDao by db.syncDao(),
    BoardDao by db.boardDao(),
    ListStatusDao by db.listStatusDao(),
    SimulcastDao by db.simulcastDao(),
    RebroadcastDao by db.rebroadcastDao(),
    FamiliarityDao by db.familiarityDao() {
    override suspend fun <T> executeInReadTransaction(block: suspend () -> T): T =
        db.inReadTx(block)
}

private object RocheSchemaCallback : RoomDatabase.Callback() {
    private val EXCLUDED_REV_UPDATE_COLUMNS: Set<String> =
        setOf(
            COL_IS_LOCAL_DIRTY,
            COL_IS_LOCAL_DIRTY_SNAKE,
            COL_IS_SNAPSHOT_DIRTY,
            COL_HAS_DISCUSSIONS,
            COL_SORT_TS,
        )

    private val REVISION_TRACKED_TABLES: List<String> =
        listOf(
            TABLE_ENTRIES,
            "entry_identifiers",
            "collection_specs",
            "collection_entries",
            "collection_generators",
            "consumption_log",
            "comparisons",
            "entry_state",
            "entry_content",
            "feed_sources",
            "boards",
            "board_items",
            "board_item_states",
            "feed_links",
            "entry_links",
            "rebroadcast_links",
            "rebroadcast_cues",
        )

    override suspend fun onCreate(connection: SQLiteConnection) {
        configureConnectionPragmas(connection)
        installTableRevisionTriggers(connection)
        installHasDiscussionsTriggersIfMissing(connection)
        installSortTsTriggersIfMissing(connection)
    }

    override suspend fun onOpen(connection: SQLiteConnection) {
        configureConnectionPragmas(connection)
        installTableRevisionTriggers(connection)
        installHasDiscussionsTriggersIfMissing(connection)
        installSortTsTriggersIfMissing(connection)
    }

    fun reinstallTableRevisionTriggers(connection: SQLiteConnection) {
        for (table in existingTrackedTables(connection)) {
            recreateTableTriggers(connection, table, buildUpdateClause(connection, table))
        }
    }

    fun reinstallHasDiscussionsTriggers(connection: SQLiteConnection) {
        if (!tableHasColumn(connection, TABLE_ENTRIES, COL_HAS_DISCUSSIONS)) return
        connection.execSQL("DROP TRIGGER IF EXISTS `$TR_ENTRIES_HAS_DISCUSSIONS_AI`")
        connection.execSQL("DROP TRIGGER IF EXISTS `$TR_ENTRIES_HAS_DISCUSSIONS_AU`")
        createHasDiscussionsTriggers(connection)
    }

    fun reinstallSortTsTriggers(connection: SQLiteConnection) {
        if (!tableHasColumn(connection, TABLE_ENTRY_STATE, COL_SORT_TS)) return
        connection.execSQL("DROP TRIGGER IF EXISTS `$TR_ENTRY_STATE_SORT_TS_AI`")
        connection.execSQL("DROP TRIGGER IF EXISTS `$TR_ENTRY_STATE_SORT_TS_AU`")
        connection.execSQL("DROP TRIGGER IF EXISTS `$TR_ENTRIES_SORT_TS_AU`")
        createSortTsTriggers(connection)
    }

    private fun installHasDiscussionsTriggersIfMissing(connection: SQLiteConnection) {
        if (!tableHasColumn(connection, TABLE_ENTRIES, COL_HAS_DISCUSSIONS)) return
        val existing = HashSet<String>()
        connection
            .prepare(
                "SELECT `name` FROM `sqlite_master` WHERE `type` = 'trigger' " +
                    "AND `name` IN ('$TR_ENTRIES_HAS_DISCUSSIONS_AI', '$TR_ENTRIES_HAS_DISCUSSIONS_AU')"
            )
            .use { stmt ->
                while (stmt.step()) {
                    existing.add(stmt.getText(0))
                }
            }
        if (
            TR_ENTRIES_HAS_DISCUSSIONS_AI !in existing || TR_ENTRIES_HAS_DISCUSSIONS_AU !in existing
        ) {
            createHasDiscussionsTriggers(connection)
        }
    }

    private fun createHasDiscussionsTriggers(connection: SQLiteConnection) {
        val expr = hasDiscussionsSqlExpr("NEW.`metadataJson`")
        val setSql = "UPDATE `entries` SET `hasDiscussions` = ($expr) WHERE `id` = NEW.`id`"
        connection.execSQL(
            "CREATE TRIGGER IF NOT EXISTS `$TR_ENTRIES_HAS_DISCUSSIONS_AI` " +
                "AFTER INSERT ON `entries` " +
                "WHEN NEW.`hasDiscussions` != ($expr) " +
                "BEGIN $setSql; END"
        )
        connection.execSQL(
            "CREATE TRIGGER IF NOT EXISTS `$TR_ENTRIES_HAS_DISCUSSIONS_AU` " +
                "AFTER UPDATE OF `metadataJson` ON `entries` " +
                "WHEN NEW.`hasDiscussions` != ($expr) " +
                "BEGIN $setSql; END"
        )
    }

    private fun installSortTsTriggersIfMissing(connection: SQLiteConnection) {
        if (!tableHasColumn(connection, TABLE_ENTRY_STATE, COL_SORT_TS)) return
        val expected = expectedSortTsTriggers()
        val existing = HashMap<String, String>()
        connection
            .prepare(
                "SELECT `name`, COALESCE(`sql`, '') FROM `sqlite_master` WHERE `type` = 'trigger' " +
                    "AND `name` IN ('$TR_ENTRY_STATE_SORT_TS_AI', '$TR_ENTRY_STATE_SORT_TS_AU', " +
                    "'$TR_ENTRIES_SORT_TS_AU')"
            )
            .use { stmt ->
                while (stmt.step()) {
                    existing[stmt.getText(0)] = stmt.getText(1)
                }
            }
        val allCurrent = expected.all { (name, sql) -> existing[name] == sql }
        if (!allCurrent) {
            reinstallSortTsTriggers(connection)
        }
    }

    private fun createSortTsTriggers(connection: SQLiteConnection) {
        for (sql in expectedSortTsTriggers().values) {
            connection.execSQL(sql)
        }
    }

    private fun expectedSortTsTriggers(): Map<String, String> {
        val lookupExpr =
            "COALESCE((SELECT COALESCE(`publishedAt`, `createdAt`) " +
                "FROM `entries` WHERE `id` = NEW.`entryId`), '')"
        val setSql =
            "UPDATE `entry_state` SET `sortTs` = $lookupExpr WHERE `entryId` = NEW.`entryId`"
        val aiSql =
            "CREATE TRIGGER `$TR_ENTRY_STATE_SORT_TS_AI` " +
                "AFTER INSERT ON `entry_state` " +
                "WHEN NEW.`sortTs` != $lookupExpr " +
                "BEGIN $setSql; END"
        val auSql =
            "CREATE TRIGGER `$TR_ENTRY_STATE_SORT_TS_AU` " +
                "AFTER UPDATE OF `sortTs` ON `entry_state` " +
                "WHEN NEW.`sortTs` != $lookupExpr " +
                "BEGIN $setSql; END"
        val entriesAuSql =
            "CREATE TRIGGER `$TR_ENTRIES_SORT_TS_AU` " +
                "AFTER UPDATE OF `publishedAt`, `createdAt` ON `entries` " +
                "WHEN COALESCE(OLD.`publishedAt`, OLD.`createdAt`) " +
                "IS NOT COALESCE(NEW.`publishedAt`, NEW.`createdAt`) " +
                "BEGIN UPDATE `entry_state` " +
                "SET `sortTs` = COALESCE(NEW.`publishedAt`, NEW.`createdAt`, '') " +
                "WHERE `entryId` = NEW.`id` " +
                "AND `sortTs` != COALESCE(NEW.`publishedAt`, NEW.`createdAt`, ''); END"
        return linkedMapOf(
            TR_ENTRY_STATE_SORT_TS_AI to aiSql,
            TR_ENTRY_STATE_SORT_TS_AU to auSql,
            TR_ENTRIES_SORT_TS_AU to entriesAuSql,
        )
    }

    private fun tableHasColumn(
        connection: SQLiteConnection,
        table: String,
        column: String,
    ): Boolean {
        connection.prepare("PRAGMA table_info(`$table`)").use { stmt ->
            while (stmt.step()) {
                if (stmt.getText(TABLE_INFO_NAME_COL) == column) return true
            }
        }
        return false
    }

    private fun installTableRevisionTriggers(connection: SQLiteConnection) {
        val tables = existingTrackedTables(connection)
        val existingRows = loadExistingRevisionTables(connection)
        val existingTriggers = loadExistingRevisionTriggers(connection)
        for (table in tables) {
            val expectedClause = buildUpdateClause(connection, table)
            val isRowPresent = table in existingRows
            val areTriggersValid = isTableTriggersCurrent(table, existingTriggers, expectedClause)
            if (!isRowPresent || !areTriggersValid) {
                recreateTableTriggers(connection, table, expectedClause)
            }
        }
    }

    private fun recreateTableTriggers(
        connection: SQLiteConnection,
        table: String,
        updateClause: String,
    ) {
        connection.execSQL(
            "INSERT OR IGNORE INTO `table_revisions` (`tableName`, `revision`) " +
                "VALUES ('$table', 0)"
        )
        val bumpSql =
            "INSERT INTO `table_revisions` (`tableName`, `revision`) VALUES ('$table', 1) " +
                "ON CONFLICT(`tableName`) DO UPDATE SET `revision` = `revision` + 1"
        connection.execSQL(
            "CREATE TRIGGER IF NOT EXISTS `tr_rev_${table}_ai` " +
                "AFTER INSERT ON `$table` BEGIN $bumpSql; END"
        )
        val updateTrigger = updateTriggerName(table)
        connection.execSQL("DROP TRIGGER IF EXISTS `$updateTrigger`")
        connection.execSQL("CREATE TRIGGER `$updateTrigger` $updateClause BEGIN $bumpSql; END")
        connection.execSQL(
            "CREATE TRIGGER IF NOT EXISTS `tr_rev_${table}_ad` " +
                "AFTER DELETE ON `$table` BEGIN $bumpSql; END"
        )
    }

    private fun updateTriggerName(table: String): String = "tr_rev_${table}_au"

    private fun buildUpdateClause(connection: SQLiteConnection, table: String): String {
        val trackedColumns = loadTrackedUpdateColumns(connection, table)
        return if (trackedColumns.isEmpty()) {
            "AFTER UPDATE ON `$table`"
        } else {
            val colsSql = trackedColumns.joinToString(", ") { "`$it`" }
            "AFTER UPDATE OF $colsSql ON `$table`"
        }
    }

    private fun loadTrackedUpdateColumns(
        connection: SQLiteConnection,
        table: String,
    ): List<String> {
        val columns = ArrayList<String>()
        connection.prepare("PRAGMA table_info(`$table`)").use { stmt ->
            while (stmt.step()) {
                val name = stmt.getText(TABLE_INFO_NAME_COL)
                if (name !in EXCLUDED_REV_UPDATE_COLUMNS) {
                    columns.add(name)
                }
            }
        }
        return columns
    }

    private fun loadExistingRevisionTables(connection: SQLiteConnection): Set<String> {
        val names = HashSet<String>()
        connection.prepare("SELECT `tableName` FROM `table_revisions`").use { stmt ->
            while (stmt.step()) {
                names.add(stmt.getText(0))
            }
        }
        return names
    }

    private fun loadExistingRevisionTriggers(connection: SQLiteConnection): Map<String, String> {
        val triggers = HashMap<String, String>()
        connection
            .prepare(
                "SELECT `name`, COALESCE(`sql`, '') FROM `sqlite_master` " +
                    "WHERE `type` = 'trigger' AND `name` LIKE 'tr_rev_%'"
            )
            .use { stmt ->
                while (stmt.step()) {
                    triggers[stmt.getText(0)] = stmt.getText(1)
                }
            }
        return triggers
    }

    private fun isTableTriggersCurrent(
        table: String,
        existingTriggers: Map<String, String>,
        expectedClause: String,
    ): Boolean {
        val hasInsert = "tr_rev_${table}_ai" in existingTriggers
        val hasDelete = "tr_rev_${table}_ad" in existingTriggers
        val updateSql = existingTriggers[updateTriggerName(table)]
        return hasInsert && hasDelete && updateSql != null && expectedClause in updateSql
    }

    private fun existingTrackedTables(connection: SQLiteConnection): List<String> {
        val present = HashSet<String>()
        connection.prepare("SELECT `name` FROM `sqlite_master` WHERE `type` = 'table'").use { stmt
            ->
            while (stmt.step()) {
                present.add(stmt.getText(0))
            }
        }
        return REVISION_TRACKED_TABLES.filter { it in present }
    }
}

// 512 MiB virtual-memory mmap cap on 64-bit devices (SQLite maps min(file_size, mmap_size) of
// clean, shared file-backed page cache, keeping 32-bit at 0L). Covers 500+ MiB production DBs
// including late-offset B-tree indexes without per-page pread() syscalls or anonymous RSS growth.
private const val MMAP_SIZE_BYTES_64BIT = 536_870_912L

internal class ConfiguredBundledSQLiteDriver(
    private val delegate: BundledSQLiteDriver = BundledSQLiteDriver()
) : SQLiteDriver by delegate {
    override fun open(fileName: String): SQLiteConnection =
        delegate.open(fileName).also { conn ->
            val mmapBytes =
                if (fileName.isBlank() || fileName == ":memory:") {
                    null
                } else if (is64BitRuntime()) {
                    MMAP_SIZE_BYTES_64BIT
                } else {
                    0L
                }
            configureConnectionPragmas(conn, mmapSizeBytes = mmapBytes)
        }
}

internal fun is64BitRuntime(): Boolean =
    if (System.getProperty("java.vm.name").orEmpty().contains("Dalvik", ignoreCase = true)) {
        Process.is64Bit()
    } else {
        "64" in System.getProperty("os.arch").orEmpty()
    }

// Keep per-connection page cache at 8 MiB (-8192 KiB): Room's WAL pool can hold up to 5
// concurrent connections (~40 MiB worst-case RSS), staying well within Android lmkd budgets.
// File-backed 64-bit connections additionally enable a 512 MiB mmap window (shared clean file
// cache, min(file_size, mmap_size)) so cold/warm B-tree reads avoid pread() syscall overhead.
internal fun configureConnectionPragmas(
    connection: SQLiteConnection,
    mmapSizeBytes: Long? = null,
) {
    connection.execSQL("PRAGMA recursive_triggers = ON")
    connection.execSQL("PRAGMA cache_size = -8192")
    connection.execSQL("PRAGMA temp_store = MEMORY")
    if (mmapSizeBytes != null) {
        connection.execSQL("PRAGMA mmap_size = $mmapSizeBytes")
    }
}
