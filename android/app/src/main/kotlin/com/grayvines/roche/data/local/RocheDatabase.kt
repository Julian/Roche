package com.grayvines.roche.data.local

import android.content.Context
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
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
            BoardEntity::class,
            BoardItemEntity::class,
            BoardItemStateEntity::class,
        ],
    version = 23,
    exportSchema = true,
)
abstract class RocheDatabase : RoomDatabase() {
    internal val writeLock: DbWriteLock = DbWriteLock()

    private val compositeDao: RocheDao by lazy { CompositeRocheDao(this) }

    fun dao(): RocheDao = compositeDao

    abstract fun inboxDao(): InboxDao

    abstract fun feedDao(): FeedDao

    abstract fun catalogEntryDao(): CatalogEntryDao

    abstract fun collectionDao(): CollectionDao

    abstract fun diaryDao(): DiaryDao

    abstract fun syncDao(): SyncDao

    abstract fun boardDao(): BoardDao

    abstract fun listStatusDao(): ListStatusDao

    internal suspend fun <T> inWriteTx(block: suspend () -> T): T =
        writeLock.withWriteTx(syncDao(), block)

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
                .addMigrations(MIGRATION_21_22, MIGRATION_22_23)
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}

private const val SCHEMA_VERSION_21 = 21
private const val SCHEMA_VERSION_22 = 22
private const val SCHEMA_VERSION_23 = 23
private const val COL_IS_LOCAL_DIRTY = "isLocalDirty"
private const val COL_IS_SNAPSHOT_DIRTY = "isSnapshotDirty"
private const val COL_HLC = "hlc"
private const val TABLE_INFO_NAME_COL = 1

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
            RocheSchemaCallback.reinstallTableRevisionTriggers(connection)
        }
    }

private class CompositeRocheDao(private val db: RocheDatabase) :
    RocheDao,
    InboxDao by db.inboxDao(),
    FeedDao by db.feedDao(),
    CatalogEntryDao by db.catalogEntryDao(),
    CollectionDao by db.collectionDao(),
    DiaryDao by db.diaryDao(),
    SyncDao by db.syncDao(),
    BoardDao by db.boardDao(),
    ListStatusDao by db.listStatusDao() {
    override suspend fun <T> executeInReadTransaction(block: suspend () -> T): T =
        db.inReadTx(block)
}

private object RocheSchemaCallback : RoomDatabase.Callback() {
    private val DIRTY_ONLY_COLUMNS: Set<String> = setOf(COL_IS_LOCAL_DIRTY, COL_IS_SNAPSHOT_DIRTY)

    private val REVISION_TRACKED_TABLES: List<String> =
        listOf(
            "entries",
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
        )

    override suspend fun onCreate(connection: SQLiteConnection) {
        configureConnectionPragmas(connection)
        installTableRevisionTriggers(connection)
    }

    override suspend fun onOpen(connection: SQLiteConnection) {
        configureConnectionPragmas(connection)
        installTableRevisionTriggers(connection)
    }

    fun reinstallTableRevisionTriggers(connection: SQLiteConnection) {
        for (table in existingTrackedTables(connection)) {
            recreateTableTriggers(connection, table, buildUpdateClause(connection, table))
        }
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
                if (name !in DIRTY_ONLY_COLUMNS) {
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

internal class ConfiguredBundledSQLiteDriver(
    private val delegate: BundledSQLiteDriver = BundledSQLiteDriver()
) : SQLiteDriver by delegate {
    override fun open(fileName: String): SQLiteConnection =
        delegate.open(fileName).also(::configureConnectionPragmas)
}

internal fun configureConnectionPragmas(connection: SQLiteConnection) {
    connection.execSQL("PRAGMA recursive_triggers = ON")
    connection.execSQL("PRAGMA cache_size = -8192")
    connection.execSQL("PRAGMA temp_store = MEMORY")
}
