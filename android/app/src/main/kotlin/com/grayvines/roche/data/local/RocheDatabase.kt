package com.grayvines.roche.data.local

import android.content.Context
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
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
    version = 22,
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
                .addMigrations(MIGRATION_21_22)
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}

private const val SCHEMA_VERSION_21 = 21
private const val SCHEMA_VERSION_22 = 22

internal val MIGRATION_21_22: Migration =
    object : Migration(SCHEMA_VERSION_21, SCHEMA_VERSION_22) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                "ALTER TABLE `feed_sources` ADD COLUMN `showInInbox` INTEGER NOT NULL DEFAULT 1"
            )
        }
    }

private class CompositeRocheDao(db: RocheDatabase) :
    RocheDao,
    InboxDao by db.inboxDao(),
    FeedDao by db.feedDao(),
    CatalogEntryDao by db.catalogEntryDao(),
    CollectionDao by db.collectionDao(),
    DiaryDao by db.diaryDao(),
    SyncDao by db.syncDao(),
    BoardDao by db.boardDao(),
    ListStatusDao by db.listStatusDao()

private object RocheSchemaCallback : RoomDatabase.Callback() {
    private const val TRIGGERS_PER_TABLE = 3L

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

    private fun installTableRevisionTriggers(connection: SQLiteConnection) {
        if (hasTableRevisionSetup(connection)) return
        for (table in existingTrackedTables(connection)) {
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
            connection.execSQL(
                "CREATE TRIGGER IF NOT EXISTS `tr_rev_${table}_au` " +
                    "AFTER UPDATE ON `$table` BEGIN $bumpSql; END"
            )
            connection.execSQL(
                "CREATE TRIGGER IF NOT EXISTS `tr_rev_${table}_ad` " +
                    "AFTER DELETE ON `$table` BEGIN $bumpSql; END"
            )
        }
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

    private fun hasTableRevisionSetup(connection: SQLiteConnection): Boolean {
        val expectedTriggers = REVISION_TRACKED_TABLES.size * TRIGGERS_PER_TABLE
        val expectedRows = REVISION_TRACKED_TABLES.size.toLong()
        val triggerCount =
            connection
                .prepare(
                    "SELECT COUNT(*) FROM `sqlite_master` " +
                        "WHERE `type` = 'trigger' AND `name` LIKE 'tr_rev_%'"
                )
                .use { stmt -> if (stmt.step()) stmt.getLong(0) else 0L }
        if (triggerCount < expectedTriggers) return false
        val rowCount =
            connection.prepare("SELECT COUNT(*) FROM `table_revisions`").use { stmt ->
                if (stmt.step()) stmt.getLong(0) else 0L
            }
        return rowCount >= expectedRows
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
