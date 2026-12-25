package com.grayvines.roche.data.local

import androidx.room3.RoomRawQuery
import com.grayvines.roche.data.catalog.encodeSqlStringJsonArray

internal const val MAX_FTS_QUERY_TOKENS = 16
private const val NUL_CHAR_STR = "\u0000"
private const val EMPTY_STR = ""
private const val EMPTY_TERMS_MSG = "terms must not be empty"
private const val UNION_SEP = " UNION "
private const val ENTRY_FTS_BRANCH_SQL =
    "SELECT e.id FROM entries e " +
        "INNER JOIN entries_fts ON e.rowid = entries_fts.rowid " +
        "WHERE entries_fts MATCH ?"
private const val CONTENT_FTS_BRANCH_SQL =
    "SELECT ec.entryId FROM entry_content ec " +
        "INNER JOIN entry_content_fts ON ec.rowid = entry_content_fts.rowid " +
        "WHERE entry_content_fts MATCH ?"
private const val COLLECTION_IDS_BRANCH_SQL =
    "SELECT DISTINCT ce.entryId FROM collection_entries ce " +
        "WHERE ce.collectionId IN (SELECT value FROM json_each(?))"
private const val FALLBACK_IDS_BRANCH_SQL = "SELECT value FROM json_each(?)"
private const val EMPTY_MATCH_BRANCH_SQL = "SELECT '' WHERE 1 = 0"
private const val DIARY_FTS_BRANCH_SQL =
    "SELECT cl.rowid FROM entries_fts " +
        "INNER JOIN entries e ON e.rowid = entries_fts.rowid " +
        "INNER JOIN consumption_log cl ON cl.entryId = e.id " +
        "WHERE entries_fts MATCH ? AND $DIARY_VISIBLE_ENTRY_WHERE"
private const val DIARY_NOTES_BRANCH_SQL =
    "SELECT cl.rowid FROM consumption_log cl " +
        "INNER JOIN entries e ON e.id = cl.entryId " +
        "WHERE cl.notes IS NOT NULL AND cl.notes LIKE ? ESCAPE '\\' " +
        "AND $DIARY_VISIBLE_ENTRY_WHERE"
private const val DIARY_FEED_IDS_BRANCH_SQL =
    "SELECT DISTINCT cl.rowid FROM collection_entries ce " +
        "INNER JOIN entries e ON e.id = ce.entryId " +
        "INNER JOIN consumption_log cl ON cl.entryId = e.id " +
        "WHERE ce.collectionId IN (SELECT value FROM json_each(?)) " +
        "AND $DIARY_VISIBLE_ENTRY_WHERE"
private const val INBOX_MATCHED_ORDER_SQL =
    "ORDER BY COALESCE(e.publishedAt, e.createdAt) DESC, e.id DESC"
private const val DIARY_MATCHED_ORDER_SQL = "ORDER BY cl.ts DESC, cl.id DESC"

internal data class WorkspaceTermMatchSpec(
    val ftsClause: String?,
    val diaryFtsClause: String?,
    val likePattern: String,
    val collectionIds: Set<String> = emptySet(),
    val feedIds: Set<String> = emptySet(),
    val fallbackEntryIds: Set<String> = emptySet(),
)

internal fun extractFtsTokenQueries(rawQuery: String): List<String> =
    extractFtsSubtokens(rawQuery).map(::formatPrefixFtsToken)

private fun extractFtsSubtokens(rawQuery: String): List<String> {
    val sanitized = rawQuery.replace(NUL_CHAR_STR, EMPTY_STR).trim()
    if (sanitized.isBlank()) return emptyList()
    val tokens = ArrayList<String>()
    val current = StringBuilder()
    var hasCoreAlphaNum = false
    var index = 0
    while (index < sanitized.length) {
        val cp = sanitized.codePointAt(index)
        if (isFtsTokenCodePoint(cp)) {
            current.appendCodePoint(cp)
            hasCoreAlphaNum = hasCoreAlphaNum || isCoreFtsAlphaNum(cp)
        } else {
            flushFtsToken(current, hasCoreAlphaNum, tokens)
            hasCoreAlphaNum = false
        }
        index += Character.charCount(cp)
    }
    flushFtsToken(current, hasCoreAlphaNum, tokens)
    return tokens.take(MAX_FTS_QUERY_TOKENS)
}

private fun formatPrefixFtsToken(token: String): String {
    val escaped = token.replace("\"", "\"\"")
    return "\"$escaped\"*"
}

private fun formatExactFtsToken(token: String): String {
    val escaped = token.replace("\"", "\"\"")
    return "\"$escaped\""
}

private fun extractRawTokenFtsSubqueries(rawToken: String): List<String> {
    val hasPunctuation = rawToken.any { !it.isLetterOrDigit() }
    return extractFtsSubtokens(rawToken).map { subtoken ->
        if (hasPunctuation && subtoken.length == 1) {
            formatExactFtsToken(subtoken)
        } else {
            formatPrefixFtsToken(subtoken)
        }
    }
}

internal fun buildFtsClauseForRawToken(rawToken: String): String? {
    val subtokens = extractRawTokenFtsSubqueries(rawToken)
    return if (subtokens.isEmpty()) null else subtokens.joinToString(" ")
}

internal fun buildScopedDiaryFtsClauseForRawToken(rawToken: String): String? {
    val subtokens = extractRawTokenFtsSubqueries(rawToken)
    return if (subtokens.isEmpty()) {
        null
    } else {
        subtokens.joinToString(" AND ") { "{title creatorsJson} : $it" }
    }
}

internal fun buildSqlContainsPattern(rawQuery: String): String = "%${escapeSqlLikeValue(rawQuery)}%"

internal fun buildSqlPrefixPattern(rawQuery: String): String = "${escapeSqlLikeValue(rawQuery)}%"

internal fun buildInboxWorkspaceSearchRawQuery(
    terms: List<WorkspaceTermMatchSpec>,
    limit: Int = DEFAULT_FTS_SEARCH_LIMIT,
): RoomRawQuery {
    require(terms.isNotEmpty()) { EMPTY_TERMS_MSG }
    val textBindings = ArrayList<String>()
    val sql = StringBuilder("WITH ")
    terms.forEachIndexed { index, term ->
        if (index > 0) sql.append(", ")
        sql.append("t").append(index).append("(id) AS (")
        appendInboxTermBranches(sql, term, textBindings)
        sql.append(")")
    }
    sql.append(", matched_ids(id) AS (SELECT e.id FROM t0 ")
    for (index in 1 until terms.size) {
        sql.append("INNER JOIN t")
            .append(index)
            .append(" ON t")
            .append(index)
            .append(".id = t0.id ")
    }
    sql.append("INNER JOIN entries e ON e.id = t0.id ")
        .append("LEFT JOIN entry_state es ON es.entryId = e.id ")
        .append("LEFT JOIN entry_content ec ON ec.entryId = e.id ")
        .append("WHERE ")
        .append(IS_LIVE_ITEM_WHERE)
        .append(" ")
        .append(INBOX_MATCHED_ORDER_SQL)
        .append(" LIMIT ?) ")
        .append(INBOX_SEARCH_COLUMNS)
        .append("FROM matched_ids m ")
        .append("INNER JOIN entries e ON e.id = m.id ")
        .append("LEFT JOIN entry_state es ON es.entryId = e.id ")
        .append("LEFT JOIN entry_content ec ON ec.entryId = e.id ")
        .append(INBOX_MATCHED_ORDER_SQL)
    return buildRoomRawQuery(sql.toString(), textBindings, limit)
}

internal fun buildDiaryWorkspaceSearchRawQuery(
    terms: List<WorkspaceTermMatchSpec>,
    limit: Int = DEFAULT_EXTRA_SEARCH_LIMIT,
): RoomRawQuery {
    require(terms.isNotEmpty()) { EMPTY_TERMS_MSG }
    val textBindings = ArrayList<String>()
    val sql = StringBuilder("WITH ")
    terms.forEachIndexed { index, term ->
        if (index > 0) sql.append(", ")
        sql.append("t").append(index).append("(logRowId) AS (")
        appendDiaryTermBranches(sql, term, textBindings)
        sql.append(")")
    }
    sql.append(", matched(logRowId) AS (SELECT t0.logRowId FROM t0 ")
    for (index in 1 until terms.size) {
        sql.append("INNER JOIN t")
            .append(index)
            .append(" ON t")
            .append(index)
            .append(".logRowId = t0.logRowId ")
    }
    sql.append(") SELECT ")
        .append(DIARY_LOG_ROW_COLUMNS)
        .append(" FROM matched m ")
        .append("INNER JOIN consumption_log cl ON cl.rowid = m.logRowId ")
        .append("INNER JOIN entries e ON e.id = cl.entryId ")
        .append(DIARY_MATCHED_ORDER_SQL)
        .append(" LIMIT ?")
    return buildRoomRawQuery(sql.toString(), textBindings, limit)
}

private fun appendInboxTermBranches(
    sql: StringBuilder,
    term: WorkspaceTermMatchSpec,
    textBindings: MutableList<String>,
) {
    val branches = ArrayList<String>()
    if (term.ftsClause != null) {
        branches.add(ENTRY_FTS_BRANCH_SQL)
        textBindings.add(term.ftsClause)
        branches.add(CONTENT_FTS_BRANCH_SQL)
        textBindings.add(term.ftsClause)
    }
    if (term.collectionIds.isNotEmpty()) {
        branches.add(COLLECTION_IDS_BRANCH_SQL)
        textBindings.add(encodeSqlStringJsonArray(term.collectionIds.toList()))
    }
    if (term.fallbackEntryIds.isNotEmpty()) {
        branches.add(FALLBACK_IDS_BRANCH_SQL)
        textBindings.add(encodeSqlStringJsonArray(term.fallbackEntryIds.toList()))
    }
    if (branches.isEmpty()) {
        branches.add(EMPTY_MATCH_BRANCH_SQL)
    }
    sql.append(branches.joinToString(UNION_SEP))
}

private fun appendDiaryTermBranches(
    sql: StringBuilder,
    term: WorkspaceTermMatchSpec,
    textBindings: MutableList<String>,
) {
    val branches = ArrayList<String>()
    if (term.diaryFtsClause != null) {
        branches.add(DIARY_FTS_BRANCH_SQL)
        textBindings.add(term.diaryFtsClause)
    }
    branches.add(DIARY_NOTES_BRANCH_SQL)
    textBindings.add(term.likePattern)
    if (term.feedIds.isNotEmpty()) {
        branches.add(DIARY_FEED_IDS_BRANCH_SQL)
        textBindings.add(encodeSqlStringJsonArray(term.feedIds.toList()))
    }
    sql.append(branches.joinToString(UNION_SEP))
}

private fun buildRoomRawQuery(
    sql: String,
    textBindings: List<String>,
    limit: Int,
): RoomRawQuery =
    RoomRawQuery(sql) { stmt ->
        textBindings.forEachIndexed { idx, value -> stmt.bindText(idx + 1, value) }
        stmt.bindLong(textBindings.size + 1, limit.toLong())
    }

private fun flushFtsToken(
    current: StringBuilder,
    hasCoreAlphaNum: Boolean,
    tokens: MutableList<String>,
) {
    if (current.isNotEmpty()) {
        if (hasCoreAlphaNum) {
            tokens.add(current.toString())
        }
        current.setLength(0)
    }
}

private fun isCoreFtsAlphaNum(cp: Int): Boolean =
    Character.isLetterOrDigit(cp) ||
        when (Character.getType(cp).toByte()) {
            Character.LETTER_NUMBER,
            Character.OTHER_NUMBER -> true
            else -> false
        }

private fun isFtsTokenCodePoint(cp: Int): Boolean =
    isCoreFtsAlphaNum(cp) ||
        when (Character.getType(cp).toByte()) {
            Character.NON_SPACING_MARK,
            Character.COMBINING_SPACING_MARK,
            Character.ENCLOSING_MARK -> true
            else -> false
        }

private fun escapeSqlLikeValue(rawQuery: String): String {
    val sanitized = rawQuery.replace(NUL_CHAR_STR, EMPTY_STR).trim()
    return buildString(sanitized.length) {
        for (ch in sanitized) {
            if (ch == '\\' || ch == '%' || ch == '_') {
                append('\\')
            }
            append(ch)
        }
    }
}
