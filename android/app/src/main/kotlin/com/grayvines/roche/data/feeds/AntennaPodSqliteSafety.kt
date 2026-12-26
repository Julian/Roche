package com.grayvines.roche.data.feeds

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import java.util.Locale

internal const val MAX_ANTENNAPOD_URL_CHARS = 4_096
internal const val MAX_ANTENNAPOD_SHORT_TEXT_CHARS = 4_096
internal const val MAX_ANTENNAPOD_TINY_TEXT_CHARS = 256
internal const val MAX_ANTENNAPOD_FEED_DESC_CHARS = 65_536
internal const val MAX_ANTENNAPOD_ITEM_DESC_CHARS = 262_144
internal const val MAX_ANTENNAPOD_SCHEMA_SQL_CHARS = 65_536
internal const val MAX_ANTENNAPOD_TOTAL_TEXT_BYTES = 128L * 1024L * 1024L
internal const val ANTENNAPOD_READ_TIMEOUT_MS = 60_000L

private const val MAX_SCHEMA_OBJECTS = 1_024
private const val MAX_SCHEMA_TYPE_CHARS = 64
private const val MAX_SCHEMA_NAME_CHARS = 256
private const val DEADLINE_CHECK_ROW_MASK = 0x3FF
private const val NANOS_PER_MILLISECOND = 1_000_000L
private const val UTF16_CHAR_BYTES = 2L
private const val XINFO_NAME_INDEX = 1
private const val XINFO_TYPE_INDEX = 2
private const val XINFO_PK_INDEX = 5
private const val XINFO_HIDDEN_INDEX = 6
private const val INDEX_LIST_ORIGIN_INDEX = 3
private const val SCHEMA_COL_TYPE = 0
private const val SCHEMA_COL_NAME = 1
private const val SCHEMA_COL_SQL_TYPE = 2
private const val SCHEMA_COL_SQL_LEN = 3
private const val SCHEMA_COL_SQL = 4
private const val KW_CREATE = "create"
private const val KW_TABLE = "table"
private const val OBJ_TYPE_TABLE = "table"
private const val SQL_TYPE_TEXT = "text"
private const val SQL_TYPE_NULL = "null"
private const val TYPE_INTEGER = "integer"
private const val ORIGIN_PK = "pk"
private const val COL_ID_LOWER = "id"
private const val SQLITE_WHITESPACE_CHARS = " \t\n\u000B\u000C\r"
private const val REQUIRED_FEEDS_LOWER = "feeds"
private const val REQUIRED_ITEMS_LOWER = "feeditems"
private val TARGET_ANTENNAPOD_TABLES =
    setOf(
        REQUIRED_FEEDS_LOWER,
        REQUIRED_ITEMS_LOWER,
        "feedmedia",
        "simplechapters",
        "favorites",
        "queue",
    )

internal data class AntennaPodTableSchema(
    val cols: Set<String>,
    val hasRowidPrimaryKeyId: Boolean,
) {
    fun orderByIdClause(tableName: String): String =
        if (hasRowidPrimaryKeyId) "ORDER BY $tableName.id ASC" else ""
}

internal class AntennaPodReadBudget(
    maxTextBytes: Long = MAX_ANTENNAPOD_TOTAL_TEXT_BYTES,
    timeoutMs: Long = ANTENNAPOD_READ_TIMEOUT_MS,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private val startNanos: Long = nowNanos()
    private val timeoutNanos: Long =
        timeoutMs.coerceIn(0L, Long.MAX_VALUE / NANOS_PER_MILLISECOND) * NANOS_PER_MILLISECOND
    private var remainingTextBytes: Long = maxTextBytes
    private var rowsScanned: Int = 0

    fun checkRow() {
        rowsScanned++
        if (
            rowsScanned and DEADLINE_CHECK_ROW_MASK == 0 && nowNanos() - startNanos > timeoutNanos
        ) {
            throw InvalidAntennaPodBackupException(
                "AntennaPod backup read exceeded maximum allowed time"
            )
        }
    }

    fun accountBytes(byteCost: Long) {
        if (byteCost > remainingTextBytes) {
            throw InvalidAntennaPodBackupException(
                "AntennaPod backup exceeded maximum allowed text payload size"
            )
        }
        remainingTextBytes -= byteCost
    }

    fun accountText(value: String?): String? {
        if (value == null) return null
        accountBytes(value.length.toLong() * UTF16_CHAR_BYTES)
        return value
    }

    fun accountCharCount(charCount: Int) {
        if (charCount > 0) {
            accountBytes(charCount.toLong() * UTF16_CHAR_BYTES)
        }
    }
}

internal fun configureAndValidateAntennaPodSqlite(
    conn: SQLiteConnection,
    totalBytes: Long,
    budget: AntennaPodReadBudget,
): Set<String> {
    conn.execSQL("PRAGMA trusted_schema = OFF")
    conn.execSQL("PRAGMA query_only = ON")
    conn.execSQL("PRAGMA cell_size_check = ON")
    conn.execSQL("PRAGMA ignore_check_constraints = ON")

    validateSqlitePageGeometry(conn, totalBytes)
    return validateSqliteMasterSchema(conn, budget)
}

private fun validateSqlitePageGeometry(conn: SQLiteConnection, totalBytes: Long) {
    val pageSize = readSingleLongPragma(conn, "PRAGMA page_size")
    val pageCount = readSingleLongPragma(conn, "PRAGMA page_count")
    if (pageSize <= 0L || pageCount <= 0L || pageCount > totalBytes / pageSize) {
        throw InvalidAntennaPodBackupException(
            "Invalid SQLite backup: page geometry exceeds file size"
        )
    }
}

private fun readSingleLongPragma(conn: SQLiteConnection, pragmaSql: String): Long =
    conn.prepare(pragmaSql).use { stmt ->
        if (!stmt.step() || stmt.isNull(0)) {
            throw InvalidAntennaPodBackupException("Invalid SQLite backup: missing PRAGMA result")
        }
        stmt.getLong(0)
    }

private fun validateSqliteMasterSchema(
    conn: SQLiteConnection,
    budget: AntennaPodReadBudget,
): Set<String> {
    val presentTables = HashSet<String>()
    val sql =
        "SELECT " +
            "CASE WHEN typeof(type) = 'text' THEN substr(type, 1, $MAX_SCHEMA_TYPE_CHARS) " +
            "ELSE '' END, " +
            "CASE WHEN typeof(name) = 'text' THEN substr(name, 1, $MAX_SCHEMA_NAME_CHARS) " +
            "ELSE '' END, " +
            "typeof(sql), " +
            "CASE WHEN typeof(sql) = 'text' THEN length(sql) ELSE 0 END, " +
            "CASE WHEN typeof(sql) = 'text' AND length(sql) <= $MAX_ANTENNAPOD_SCHEMA_SQL_CHARS " +
            "THEN sql ELSE NULL END " +
            "FROM sqlite_master LIMIT ${MAX_SCHEMA_OBJECTS + 1}"
    var count = 0
    conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            budget.checkRow()
            count++
            checkSchemaObjectLimit(count)
            validateSchemaSqlMetadata(stmt)
            inspectSchemaObject(
                objType = budget.accountText(readNullableText(stmt, SCHEMA_COL_TYPE)).orEmpty(),
                objName = budget.accountText(readNullableText(stmt, SCHEMA_COL_NAME)).orEmpty(),
                objSql = budget.accountText(readNullableText(stmt, SCHEMA_COL_SQL)),
                presentTables = presentTables,
            )
        }
    }
    if (REQUIRED_FEEDS_LOWER !in presentTables || REQUIRED_ITEMS_LOWER !in presentTables) {
        throw InvalidAntennaPodBackupException(
            "Not a valid AntennaPod backup: missing required Feeds or FeedItems table"
        )
    }
    return presentTables
}

private fun checkSchemaObjectLimit(count: Int) {
    if (count > MAX_SCHEMA_OBJECTS) {
        throw InvalidAntennaPodBackupException(
            "Invalid AntennaPod backup: schema exceeds maximum allowed object count"
        )
    }
}

private fun validateSchemaSqlMetadata(stmt: SQLiteStatement) {
    val sqlType = readNullableText(stmt, SCHEMA_COL_SQL_TYPE).orEmpty()
    if (sqlType != SQL_TYPE_TEXT && sqlType != SQL_TYPE_NULL) {
        throw InvalidAntennaPodBackupException(
            "Invalid AntennaPod backup: malformed sqlite_master SQL entry"
        )
    }
    val sqlLen = if (stmt.isNull(SCHEMA_COL_SQL_LEN)) -1L else stmt.getLong(SCHEMA_COL_SQL_LEN)
    if (sqlLen < 0L || sqlLen > MAX_ANTENNAPOD_SCHEMA_SQL_CHARS.toLong()) {
        throw InvalidAntennaPodBackupException(
            "Invalid AntennaPod backup: schema DDL exceeds maximum allowed length"
        )
    }
}

private fun readNullableText(stmt: SQLiteStatement, index: Int): String? =
    if (stmt.isNull(index)) null else stmt.getText(index)

private fun inspectSchemaObject(
    objType: String,
    objName: String,
    objSql: String?,
    presentTables: MutableSet<String>,
) {
    val lowerType = objType.lowercase(Locale.ROOT)
    val lowerName = objName.lowercase(Locale.ROOT)
    if (lowerName in TARGET_ANTENNAPOD_TABLES) {
        validateTargetSchemaObject(lowerType, objType, objName, objSql)
        presentTables.add(lowerName)
    } else if (isDisallowedExtraTable(lowerType, objSql)) {
        throw InvalidAntennaPodBackupException(
            "Invalid AntennaPod backup: unsupported virtual table '$objName'"
        )
    }
}

private fun validateTargetSchemaObject(
    lowerType: String,
    objType: String,
    objName: String,
    objSql: String?,
) {
    if (lowerType != OBJ_TYPE_TABLE) {
        throw InvalidAntennaPodBackupException(
            "Invalid AntennaPod backup: '$objName' must be a plain table, not '$objType'"
        )
    }
    if (objSql == null || !isPlainSqliteTableDdl(objSql)) {
        throw InvalidAntennaPodBackupException(
            "Invalid AntennaPod backup: '$objName' must be a plain SQLite table"
        )
    }
}

private fun isDisallowedExtraTable(lowerType: String, objSql: String?): Boolean =
    lowerType == OBJ_TYPE_TABLE && (objSql == null || !isPlainSqliteTableDdl(objSql))

internal fun inspectAndVerifyTargetTable(
    conn: SQLiteConnection,
    presentTables: Set<String>,
    tableName: String,
): AntennaPodTableSchema {
    if (tableName.lowercase(Locale.ROOT) !in presentTables) {
        return AntennaPodTableSchema(cols = emptySet(), hasRowidPrimaryKeyId = false)
    }
    val xinfo = readTableXinfo(conn, tableName)
    val hasRowidPk = xinfo.hasSingleIntegerIdPk && !hasPrimaryKeyAutoIndex(conn, tableName)
    // Run per-table quick_check ONLY after table_xinfo proves there are no generated columns.
    validateTableQuickCheck(conn, tableName)
    return AntennaPodTableSchema(cols = xinfo.cols, hasRowidPrimaryKeyId = hasRowidPk)
}

private data class TableXinfoResult(
    val cols: Set<String>,
    val hasSingleIntegerIdPk: Boolean,
)

private fun readTableXinfo(conn: SQLiteConnection, tableName: String): TableXinfoResult {
    val cols = HashSet<String>()
    var pkCount = 0
    var pkIsIntegerId = false
    conn.prepare("PRAGMA table_xinfo(\"$tableName\")").use { stmt ->
        while (stmt.step()) {
            requireOrdinaryColumn(stmt, tableName)
            val name = readNullableText(stmt, XINFO_NAME_INDEX)?.lowercase(Locale.ROOT)
            if (name != null) {
                cols.add(name)
                val pk = readPrimaryKeyOrdinal(stmt)
                if (pk > 0L) {
                    pkCount++
                    pkIsIntegerId = isIntegerIdPrimaryKeyColumn(stmt, name, pk)
                }
            }
        }
    }
    return TableXinfoResult(cols = cols, hasSingleIntegerIdPk = pkCount == 1 && pkIsIntegerId)
}

private fun readPrimaryKeyOrdinal(stmt: SQLiteStatement): Long =
    if (stmt.isNull(XINFO_PK_INDEX)) 0L else stmt.getLong(XINFO_PK_INDEX)

private fun isIntegerIdPrimaryKeyColumn(
    stmt: SQLiteStatement,
    lowerName: String,
    pk: Long,
): Boolean {
    val colType = readNullableText(stmt, XINFO_TYPE_INDEX).orEmpty().trim()
    return pk == 1L && lowerName == COL_ID_LOWER && colType.equals(TYPE_INTEGER, ignoreCase = true)
}

private fun requireOrdinaryColumn(stmt: SQLiteStatement, tableName: String) {
    val hidden = if (stmt.isNull(XINFO_HIDDEN_INDEX)) 1L else stmt.getLong(XINFO_HIDDEN_INDEX)
    if (hidden != 0L) {
        throw InvalidAntennaPodBackupException(
            "Invalid AntennaPod backup: table '$tableName' contains unsupported " +
                "generated or hidden columns"
        )
    }
}

private fun hasPrimaryKeyAutoIndex(conn: SQLiteConnection, tableName: String): Boolean {
    var hasPkIndex = false
    conn.prepare("PRAGMA index_list(\"$tableName\")").use { stmt ->
        while (stmt.step()) {
            val origin = readNullableText(stmt, INDEX_LIST_ORIGIN_INDEX).orEmpty()
            if (origin.equals(ORIGIN_PK, ignoreCase = true)) {
                hasPkIndex = true
                break
            }
        }
    }
    return hasPkIndex
}

private fun validateTableQuickCheck(conn: SQLiteConnection, tableName: String) {
    val isOk =
        conn.prepare("PRAGMA quick_check(\"$tableName\")").use { stmt ->
            val hasFirst = stmt.step()
            val firstOk = hasFirst && !stmt.isNull(0) && stmt.getText(0) == "ok"
            firstOk && !stmt.step()
        }
    if (!isOk) {
        throw InvalidAntennaPodBackupException(
            "Invalid AntennaPod backup: SQLite integrity check failed for table '$tableName'"
        )
    }
}

internal fun isPlainSqliteTableDdl(sql: String): Boolean {
    val start = skipSqliteWsAndComments(sql, 0)
    if (start < 0 || !sql.regionMatches(start, KW_CREATE, 0, KW_CREATE.length, ignoreCase = true)) {
        return false
    }
    val afterCreate = start + KW_CREATE.length
    val tableStart = skipSqliteWsAndComments(sql, afterCreate)
    if (
        tableStart <= afterCreate ||
            !sql.regionMatches(tableStart, KW_TABLE, 0, KW_TABLE.length, ignoreCase = true)
    ) {
        return false
    }
    val afterTable = tableStart + KW_TABLE.length
    if (afterTable >= sql.length) return false
    val nextCh = sql[afterTable]
    return !isAsciiIdentChar(nextCh)
}

private fun skipSqliteWsAndComments(sql: String, startIndex: Int): Int {
    var pos = startIndex
    while (pos >= 0 && pos < sql.length) {
        val next = advanceSqliteTrivia(sql, pos)
        if (next == pos) break
        pos = next
    }
    return pos
}

private fun advanceSqliteTrivia(sql: String, pos: Int): Int =
    when {
        sql[pos] in SQLITE_WHITESPACE_CHARS -> pos + 1
        sql.startsWith("--", pos) -> skipLineComment(sql, pos + 2)
        sql.startsWith("/*", pos) -> skipBlockComment(sql, pos + 2)
        else -> pos
    }

private fun skipBlockComment(sql: String, startIndex: Int): Int {
    val end = sql.indexOf("*/", startIndex)
    return if (end < 0) -1 else end + 2
}

private fun skipLineComment(sql: String, startIndex: Int): Int {
    val newline = sql.indexOf('\n', startIndex)
    return if (newline < 0) sql.length else newline + 1
}

private fun isAsciiIdentChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_'

internal fun optTextColSql(cols: Set<String>, col: String, maxChars: Int): String =
    if (col in cols) {
        "CASE WHEN typeof($col) = 'text' THEN substr($col, 1, $maxChars) " +
            "WHEN typeof($col) IN ('integer', 'real') THEN CAST($col AS TEXT) " +
            "ELSE NULL END AS $col"
    } else {
        nullColSql(col)
    }

internal fun optIntColSql(cols: Set<String>, col: String): String =
    if (col in cols) {
        "CASE WHEN typeof($col) = 'integer' THEN $col ELSE NULL END AS $col"
    } else {
        nullColSql(col)
    }

internal fun defaultIntColSql(cols: Set<String>, col: String, defaultVal: Long): String =
    if (col in cols) {
        "CASE WHEN typeof($col) = 'integer' THEN $col ELSE $defaultVal END AS $col"
    } else {
        "$defaultVal AS $col"
    }

internal fun optRealColSql(cols: Set<String>, col: String): String =
    if (col in cols) {
        "CASE WHEN typeof($col) IN ('real', 'integer') THEN CAST($col AS REAL) " +
            "ELSE NULL END AS $col"
    } else {
        nullColSql(col)
    }

private fun nullColSql(col: String): String = "NULL AS $col"
