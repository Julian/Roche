@file:Suppress("MagicNumber")

package com.grayvines.roche.data.feeds

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import androidx.sqlite.driver.bundled.SQLITE_OPEN_URI
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.sanitizePublicHttpUrl
import java.io.File
import java.io.IOException
import uniffi.roche_core.MappedAntennaPodFeed
import uniffi.roche_core.PodcastChapter as CorePodcastChapter
import uniffi.roche_core.RawAntennaPodEpisode
import uniffi.roche_core.RawAntennaPodFeed
import uniffi.roche_core_ffi.FfiAntennaPodMappedEpisode
import uniffi.roche_core_ffi.FfiFeedException
import uniffi.roche_core_ffi.antennapodFallbackGuid
import uniffi.roche_core_ffi.antennapodMapEpisode
import uniffi.roche_core_ffi.antennapodMapFeed
import uniffi.roche_core_ffi.antennapodValidateDbHeader

internal const val MAX_ANTENNAPOD_DB_BYTES = 512L * 1024L * 1024L
internal const val MAX_ANTENNAPOD_FEEDS = 5_000
internal const val MAX_ANTENNAPOD_ITEMS = 250_000
internal const val MAX_ANTENNAPOD_CHAPTERS = 500_000
internal const val MAX_ANTENNAPOD_CHAPTERS_PER_ITEM = 500
internal const val MAX_ANTENNAPOD_QUEUE_ITEMS = 2_000
internal const val MAX_ANTENNAPOD_WARNINGS = 50
private const val MAX_VALID_CHAPTER_START_MS = 31_536_000_000L
private const val SQLITE_HEADER_BYTES = 64
private const val HEX_MASK = 0xFF
private const val HEX_SHIFT = 4
private const val HEX_LOW_MASK = 0x0F
private const val HEX_DIGITS = "0123456789ABCDEF"
private const val COL_ID = "id"
private const val COL_FEED = "feed"
private const val COL_FEEDITEM = "feeditem"
private const val COL_TITLE = "title"
private const val COL_LINK = "link"
private const val COL_IMAGE_URL = "image_url"
private const val COL_DOWNLOAD_URL = "download_url"
private const val COL_DESCRIPTION = "description"
private const val COL_START = "start"
private const val SQL_SELECT = "SELECT "

internal class InvalidAntennaPodBackupException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

internal data class PreparedAntennaPodEpisode(
    val apItemId: Long,
    val apFeedId: Long,
    val mapped: FfiAntennaPodMappedEpisode,
    val fallbackGuid: String? = null,
    val hasSharedMediaUrl: Boolean = false,
)

internal data class PreparedAntennaPodImport(
    val feeds: List<Pair<Long, MappedAntennaPodFeed>>,
    val episodes: List<PreparedAntennaPodEpisode>,
    val favoriteItemIds: List<Long>,
    val queueItemIds: List<Long>,
    val feedsSkipped: Int,
    val episodesSkipped: Int,
    val warnings: List<String>,
)

private data class RawFeedMediaRow(
    val id: Long,
    val feedItemId: Long?,
    val downloadUrl: String?,
    val durationMs: Long?,
    val positionMs: Long?,
    val fileSize: Long?,
    val mimeType: String?,
    val playbackCompletionMs: Long?,
    val lastPlayedMs: Long?,
    val playedDurationMs: Long?,
)

private data class ParsedAntennaPodFeedRow(
    val id: Long,
    val raw: RawAntennaPodFeed,
)

private data class ParsedAntennaPodItemRow(
    val id: Long,
    val feedId: Long,
    val raw: RawAntennaPodEpisode,
)

private data class ParsedAntennaPodBackup(
    val feeds: List<ParsedAntennaPodFeedRow>,
    val items: List<ParsedAntennaPodItemRow>,
    val favoriteItemIds: List<Long>,
    val queueItemIds: List<Long>,
    val warnings: List<String>,
)

private data class IndexedChapter(
    val chapterId: Long,
    val chapter: CorePodcastChapter,
)

private data class QueuedItemRow(
    val queueId: Long?,
    val seq: Int,
    val feedItemId: Long,
)

private data class ReadTableContext(
    val conn: SQLiteConnection,
    val totalBytes: Long,
    val importNowMs: Long,
    val budget: AntennaPodReadBudget,
    val touchedFeedIds: MutableSet<Long> = HashSet(),
    val warnings: MutableList<String> = ArrayList(),
)

internal fun readAndPrepareAntennaPodBackup(
    backupFile: File,
    importNowMs: Long = System.currentTimeMillis(),
): PreparedAntennaPodImport =
    readAndPrepareAntennaPodBackupWithLimits(
        backupFile = backupFile,
        importNowMs = importNowMs,
        maxTextBytes = MAX_ANTENNAPOD_TOTAL_TEXT_BYTES,
        timeoutMs = ANTENNAPOD_READ_TIMEOUT_MS,
    )

internal fun readAndPrepareAntennaPodBackupWithLimits(
    backupFile: File,
    importNowMs: Long = System.currentTimeMillis(),
    maxTextBytes: Long = MAX_ANTENNAPOD_TOTAL_TEXT_BYTES,
    timeoutMs: Long = ANTENNAPOD_READ_TIMEOUT_MS,
): PreparedAntennaPodImport {
    val totalBytes = validateBackupFileHeader(backupFile)
    val backup =
        openAndReadBackupTables(
            backupFile = backupFile,
            totalBytes = totalBytes,
            importNowMs = importNowMs,
            budget = AntennaPodReadBudget(maxTextBytes = maxTextBytes, timeoutMs = timeoutMs),
        )
    return mapBackupRowsViaFfi(backup)
}

private fun validateBackupFileHeader(backupFile: File): Long {
    if (!backupFile.exists() || !backupFile.isFile) {
        throw InvalidAntennaPodBackupException("Backup file not found")
    }
    val totalBytes = backupFile.length()
    val header = readBackupHeaderBytes(backupFile)
    try {
        antennapodValidateDbHeader(header, totalBytes.coerceAtLeast(0L).toULong())
    } catch (err: FfiFeedException) {
        throw InvalidAntennaPodBackupException(err.message ?: "Invalid AntennaPod backup", err)
    }
    return totalBytes
}

private fun readBackupHeaderBytes(backupFile: File): ByteArray =
    try {
        backupFile.inputStream().use { stream ->
            val buf = ByteArray(SQLITE_HEADER_BYTES)
            var offset = 0
            while (offset < buf.size) {
                val read = stream.read(buf, offset, buf.size - offset)
                if (read <= 0) break
                offset += read
            }
            if (offset == buf.size) buf else buf.copyOf(offset)
        }
    } catch (err: IOException) {
        throw InvalidAntennaPodBackupException(
            "Cannot read backup file: ${err.message ?: "I/O error"}",
            err,
        )
    }

private fun openAndReadBackupTables(
    backupFile: File,
    totalBytes: Long,
    importNowMs: Long,
    budget: AntennaPodReadBudget,
): ParsedAntennaPodBackup {
    val conn =
        try {
            BundledSQLiteDriver()
                .open(immutableSqliteFileUri(backupFile), SQLITE_OPEN_READONLY or SQLITE_OPEN_URI)
        } catch (err: SQLiteException) {
            throw InvalidAntennaPodBackupException(
                "Invalid SQLite backup: ${err.message ?: "cannot open database"}",
                err,
            )
        }
    return try {
        readAllBackupTables(
            ReadTableContext(
                conn = conn,
                totalBytes = totalBytes,
                importNowMs = importNowMs,
                budget = budget,
            )
        )
    } catch (err: SQLiteException) {
        throw InvalidAntennaPodBackupException(
            "Failed reading AntennaPod SQLite database: ${err.message ?: "corrupt database"}",
            err,
        )
    } finally {
        conn.close()
    }
}

private fun readAllBackupTables(ctx: ReadTableContext): ParsedAntennaPodBackup {
    val presentTables = configureAndValidateAntennaPodSqlite(ctx.conn, ctx.totalBytes, ctx.budget)
    val feedSchema = inspectAndVerifyTargetTable(ctx.conn, presentTables, "Feeds")
    val itemSchema = inspectAndVerifyTargetTable(ctx.conn, presentTables, "FeedItems")
    if (feedSchema.cols.isEmpty() || itemSchema.cols.isEmpty()) {
        throw InvalidAntennaPodBackupException(
            "Not a valid AntennaPod backup: missing required Feeds or FeedItems table"
        )
    }
    val mediaSchema = inspectAndVerifyTargetTable(ctx.conn, presentTables, "FeedMedia")
    val chapterSchema = inspectAndVerifyTargetTable(ctx.conn, presentTables, "SimpleChapters")
    val favSchema = inspectAndVerifyTargetTable(ctx.conn, presentTables, "Favorites")
    val queueSchema = inspectAndVerifyTargetTable(ctx.conn, presentTables, "Queue")

    val favoriteItemIds = readFavorites(ctx, favSchema.cols)
    val queueItemIds = readQueue(ctx, queueSchema)
    val (mediaByItem, mediaById) = readFeedMedia(ctx, mediaSchema)
    val chaptersByItem = readSimpleChapters(ctx, chapterSchema)
    val items =
        readFeedItems(
            ctx = ctx,
            itemSchema = itemSchema,
            favSet = favoriteItemIds.toHashSet(),
            queueSet = queueItemIds.toHashSet(),
            mediaByItem = mediaByItem,
            mediaById = mediaById,
            chaptersByItem = chaptersByItem,
        )
    val feeds = readFeeds(ctx, feedSchema)
    accountFeedFallbackFanout(feeds, items, ctx.budget)
    return ParsedAntennaPodBackup(
        feeds = feeds,
        items = items,
        favoriteItemIds = favoriteItemIds,
        queueItemIds = queueItemIds,
        warnings = ctx.warnings,
    )
}

private fun accountFeedFallbackFanout(
    feeds: List<ParsedAntennaPodFeedRow>,
    items: List<ParsedAntennaPodItemRow>,
    budget: AntennaPodReadBudget,
) {
    val fallbackCharsByFeed = HashMap<Long, Int>(feeds.size)
    for (feed in feeds) {
        val chars = (feed.raw.author?.length ?: 0) + (feed.raw.imageUrl?.length ?: 0)
        if (chars > 0) {
            fallbackCharsByFeed[feed.id] = chars
        }
    }
    for (item in items) {
        fallbackCharsByFeed[item.feedId]?.let(budget::accountCharCount)
    }
}

private fun readFavorites(ctx: ReadTableContext, favCols: Set<String>): List<Long> {
    if (COL_FEEDITEM !in favCols) return emptyList()
    val sql =
        SQL_SELECT +
            "${optIntColSql(favCols, COL_FEEDITEM)}, ${optIntColSql(favCols, COL_FEED)} " +
            "FROM Favorites NOT INDEXED LIMIT ${MAX_ANTENNAPOD_ITEMS + 1}"
    val ids = ArrayList<Long>()
    var seen = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            ctx.budget.checkRow()
            seen++
            if (seen > MAX_ANTENNAPOD_ITEMS) {
                ctx.warnings.add(
                    "Favorites exceeded maximum of $MAX_ANTENNAPOD_ITEMS rows and were truncated"
                )
                break
            }
            getOptLong(stmt, 0)?.let(ids::add)
            getOptLong(stmt, 1)?.let(ctx.touchedFeedIds::add)
        }
    }
    return ids
}

private fun readQueue(ctx: ReadTableContext, queueSchema: AntennaPodTableSchema): List<Long> {
    val queueCols = queueSchema.cols
    if (COL_FEEDITEM !in queueCols) return emptyList()
    val orderClause = queueSchema.orderByIdClause("Queue")
    val sortInMemory = !queueSchema.hasRowidPrimaryKeyId && COL_ID in queueCols
    val sql =
        SQL_SELECT +
            "${optIntColSql(queueCols, COL_ID)}, " +
            "${optIntColSql(queueCols, COL_FEEDITEM)}, " +
            "${optIntColSql(queueCols, COL_FEED)} " +
            "FROM Queue NOT INDEXED $orderClause LIMIT ${MAX_ANTENNAPOD_QUEUE_ITEMS + 1}"
    val rows = ArrayList<QueuedItemRow>()
    var totalRows = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            ctx.budget.checkRow()
            totalRows++
            if (totalRows > MAX_ANTENNAPOD_QUEUE_ITEMS) {
                ctx.warnings.add(
                    "Queue exceeded maximum of $MAX_ANTENNAPOD_QUEUE_ITEMS items and was truncated"
                )
                break
            }
            val queueId = getOptLong(stmt, 0)
            getOptLong(stmt, 1)?.let { fi -> rows.add(QueuedItemRow(queueId, totalRows, fi)) }
            getOptLong(stmt, 2)?.let(ctx.touchedFeedIds::add)
        }
    }
    if (sortInMemory) {
        rows.sortWith(compareBy<QueuedItemRow>({ it.queueId ?: Long.MIN_VALUE }, { it.seq }))
    }
    return rows.map { it.feedItemId }
}

private fun readFeedMedia(
    ctx: ReadTableContext,
    mediaSchema: AntennaPodTableSchema,
): Pair<Map<Long, RawFeedMediaRow>, Map<Long, RawFeedMediaRow>> {
    val mediaCols = mediaSchema.cols
    val byItem = HashMap<Long, RawFeedMediaRow>()
    val byId = HashMap<Long, RawFeedMediaRow>()
    if (mediaCols.isEmpty()) return byItem to byId
    val orderClause = mediaSchema.orderByIdClause("FeedMedia")
    val sql =
        SQL_SELECT +
            "${defaultIntColSql(mediaCols, COL_ID, 0)}, " +
            "${optIntColSql(mediaCols, COL_FEEDITEM)}, " +
            "${optTextColSql(mediaCols, COL_DOWNLOAD_URL, MAX_ANTENNAPOD_URL_CHARS)}, " +
            "${optIntColSql(mediaCols, "duration")}, " +
            "${optIntColSql(mediaCols, "position")}, " +
            "${optIntColSql(mediaCols, "filesize")}, " +
            "${optTextColSql(mediaCols, "mime_type", MAX_ANTENNAPOD_TINY_TEXT_CHARS)}, " +
            "${optIntColSql(mediaCols, "playback_completion_date")}, " +
            "${optIntColSql(mediaCols, "last_played_time")}, " +
            "${optIntColSql(mediaCols, "played_duration")} " +
            "FROM FeedMedia NOT INDEXED $orderClause LIMIT ${MAX_ANTENNAPOD_ITEMS + 1}"
    var count = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            ctx.budget.checkRow()
            count++
            if (count > MAX_ANTENNAPOD_ITEMS) {
                ctx.warnings.add(
                    "FeedMedia exceeded maximum of $MAX_ANTENNAPOD_ITEMS rows and was truncated"
                )
                break
            }
            val row =
                RawFeedMediaRow(
                    id = getOptLong(stmt, 0) ?: 0L,
                    feedItemId = getOptLong(stmt, 1),
                    downloadUrl = getOptText(stmt, 2, ctx.budget),
                    durationMs = getOptLong(stmt, 3),
                    positionMs = getOptLong(stmt, 4),
                    fileSize = getOptLong(stmt, 5),
                    mimeType = getOptText(stmt, 6, ctx.budget),
                    playbackCompletionMs = getOptLong(stmt, 7),
                    lastPlayedMs = getOptLong(stmt, 8),
                    playedDurationMs = getOptLong(stmt, 9),
                )
            if (row.id > 0L) byId[row.id] = row
            if (row.feedItemId != null && row.feedItemId !in byItem) {
                byItem[row.feedItemId] = row
            }
        }
    }
    return byItem to byId
}

private fun readSimpleChapters(
    ctx: ReadTableContext,
    chapterSchema: AntennaPodTableSchema,
): MutableMap<Long, MutableList<CorePodcastChapter>> {
    val chapterCols = chapterSchema.cols
    if (COL_FEEDITEM !in chapterCols || COL_START !in chapterCols) return HashMap()
    val rawByItem = HashMap<Long, MutableList<IndexedChapter>>()
    val orderClause = chapterSchema.orderByIdClause("SimpleChapters")
    val sql =
        SQL_SELECT +
            "${optIntColSql(chapterCols, COL_ID)}, " +
            "${optIntColSql(chapterCols, COL_FEEDITEM)}, " +
            "${optTextColSql(chapterCols, COL_TITLE, MAX_ANTENNAPOD_SHORT_TEXT_CHARS)}, " +
            "${optIntColSql(chapterCols, COL_START)}, " +
            "${optTextColSql(chapterCols, COL_LINK, MAX_ANTENNAPOD_URL_CHARS)}, " +
            "${optTextColSql(chapterCols, COL_IMAGE_URL, MAX_ANTENNAPOD_URL_CHARS)} " +
            "FROM SimpleChapters NOT INDEXED $orderClause LIMIT ${MAX_ANTENNAPOD_CHAPTERS + 1}"
    var totalRows = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            ctx.budget.checkRow()
            totalRows++
            if (totalRows > MAX_ANTENNAPOD_CHAPTERS) {
                ctx.warnings.add(
                    "Chapters exceeded maximum of $MAX_ANTENNAPOD_CHAPTERS rows and were truncated"
                )
                break
            }
            appendChapterRow(stmt, totalRows.toLong(), ctx.budget, rawByItem)
        }
    }
    val chaptersByItem = HashMap<Long, MutableList<CorePodcastChapter>>(rawByItem.size)
    for ((feedItemId, list) in rawByItem) {
        compactItemChapters(list)
        chaptersByItem[feedItemId] = list.mapTo(ArrayList(list.size)) { it.chapter }
    }
    return chaptersByItem
}

private fun appendChapterRow(
    stmt: SQLiteStatement,
    rowSeq: Long,
    budget: AntennaPodReadBudget,
    chaptersByItem: MutableMap<Long, MutableList<IndexedChapter>>,
) {
    val feedItemId = getOptLong(stmt, 1)
    val startMs = getOptLong(stmt, 3)
    if (feedItemId != null && startMs != null) {
        val chapterId = getOptLong(stmt, 0) ?: rowSeq
        val list = chaptersByItem.getOrPut(feedItemId) { ArrayList() }
        list.add(
            IndexedChapter(
                chapterId = chapterId,
                chapter =
                    CorePodcastChapter(
                        title = getOptText(stmt, 2, budget).orEmpty(),
                        startMs = startMs,
                        link = getOptText(stmt, 4, budget),
                        imageUrl = getOptText(stmt, 5, budget),
                    ),
            )
        )
        if (list.size >= MAX_ANTENNAPOD_CHAPTERS_PER_ITEM * 2) {
            compactItemChapters(list)
        }
    }
}

private fun compactItemChapters(chapters: MutableList<IndexedChapter>) {
    chapters.retainAll {
        it.chapter.startMs in 0L..MAX_VALID_CHAPTER_START_MS &&
            it.chapter.title.any { ch -> !ch.isISOControl() && !ch.isWhitespace() }
    }
    chapters.sortWith(compareBy<IndexedChapter>({ it.chapter.startMs }, { it.chapterId }))
    var writeIdx = 0
    var lastStartMs = Long.MIN_VALUE
    for (entry in chapters) {
        if (entry.chapter.startMs != lastStartMs) {
            chapters[writeIdx++] = entry
            lastStartMs = entry.chapter.startMs
            if (writeIdx >= MAX_ANTENNAPOD_CHAPTERS_PER_ITEM) break
        }
    }
    if (writeIdx < chapters.size) {
        chapters.subList(writeIdx, chapters.size).clear()
    }
}

private fun readFeedItems(
    ctx: ReadTableContext,
    itemSchema: AntennaPodTableSchema,
    favSet: Set<Long>,
    queueSet: Set<Long>,
    mediaByItem: Map<Long, RawFeedMediaRow>,
    mediaById: Map<Long, RawFeedMediaRow>,
    chaptersByItem: MutableMap<Long, MutableList<CorePodcastChapter>>,
): List<ParsedAntennaPodItemRow> {
    val itemCols = itemSchema.cols
    val orderClause = itemSchema.orderByIdClause("FeedItems")
    val sql =
        SQL_SELECT +
            "${defaultIntColSql(itemCols, COL_ID, 0)}, " +
            "${defaultIntColSql(itemCols, COL_FEED, 0)}, " +
            "${optTextColSql(itemCols, COL_TITLE, MAX_ANTENNAPOD_SHORT_TEXT_CHARS)}, " +
            "${optIntColSql(itemCols, "pubdate")}, " +
            "${defaultIntColSql(itemCols, "read", 0)}, " +
            "${optTextColSql(itemCols, COL_LINK, MAX_ANTENNAPOD_URL_CHARS)}, " +
            "${optTextColSql(itemCols, COL_DESCRIPTION, MAX_ANTENNAPOD_ITEM_DESC_CHARS)}, " +
            "${optIntColSql(itemCols, "media")}, " +
            "${optTextColSql(itemCols, "item_identifier", MAX_ANTENNAPOD_SHORT_TEXT_CHARS)}, " +
            "${optTextColSql(itemCols, COL_IMAGE_URL, MAX_ANTENNAPOD_URL_CHARS)}, " +
            "${optTextColSql(itemCols, "podcastindex_chapter_url", MAX_ANTENNAPOD_URL_CHARS)}, " +
            "${optTextColSql(itemCols, "podcastindex_transcript_url", MAX_ANTENNAPOD_URL_CHARS)}, " +
            "${optTextColSql(itemCols, "podcastindex_transcript_type", MAX_ANTENNAPOD_TINY_TEXT_CHARS)} " +
            "FROM FeedItems NOT INDEXED $orderClause LIMIT ${MAX_ANTENNAPOD_ITEMS + 1}"
    val items = ArrayList<ParsedAntennaPodItemRow>()
    var totalRows = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            ctx.budget.checkRow()
            totalRows++
            if (totalRows > MAX_ANTENNAPOD_ITEMS) {
                ctx.warnings.add(
                    "Backup exceeded maximum of $MAX_ANTENNAPOD_ITEMS episodes and was truncated"
                )
                break
            }
            items.add(
                extractItemRow(
                    stmt = stmt,
                    ctx = ctx,
                    favSet = favSet,
                    queueSet = queueSet,
                    mediaByItem = mediaByItem,
                    mediaById = mediaById,
                    chaptersByItem = chaptersByItem,
                )
            )
        }
    }
    return items
}

private fun extractItemRow(
    stmt: SQLiteStatement,
    ctx: ReadTableContext,
    favSet: Set<Long>,
    queueSet: Set<Long>,
    mediaByItem: Map<Long, RawFeedMediaRow>,
    mediaById: Map<Long, RawFeedMediaRow>,
    chaptersByItem: MutableMap<Long, MutableList<CorePodcastChapter>>,
): ParsedAntennaPodItemRow {
    val itemId = getOptLong(stmt, 0) ?: 0L
    val feedId = getOptLong(stmt, 1) ?: 0L
    val read = getOptLong(stmt, 4) ?: 0L
    val mediaFk = getOptLong(stmt, 7)
    val media = mediaFk?.let { mediaById[it] } ?: mediaByItem[itemId]
    if (isUserTouchedItem(read, media, itemId, favSet, queueSet)) {
        ctx.touchedFeedIds.add(feedId)
    }
    val mediaDownloadUrl = ctx.budget.accountText(media?.downloadUrl)
    val mediaMimeType = ctx.budget.accountText(media?.mimeType)
    val chapters = chaptersByItem.remove(itemId).orEmpty()
    return ParsedAntennaPodItemRow(
        id = itemId,
        feedId = feedId,
        raw =
            RawAntennaPodEpisode(
                title = getOptText(stmt, 2, ctx.budget),
                pubDateMs = getOptLong(stmt, 3),
                read = read,
                inQueue = itemId in queueSet,
                isSharedLink = false,
                link = getOptText(stmt, 5, ctx.budget),
                description = getOptText(stmt, 6, ctx.budget),
                itemIdentifier = getOptText(stmt, 8, ctx.budget),
                imageUrl = getOptText(stmt, 9, ctx.budget),
                podcastindexChapterUrl = getOptText(stmt, 10, ctx.budget),
                podcastindexTranscriptUrl = getOptText(stmt, 11, ctx.budget),
                podcastindexTranscriptType = getOptText(stmt, 12, ctx.budget),
                mediaDownloadUrl = mediaDownloadUrl,
                mediaDurationMs = media?.durationMs,
                mediaPositionMs = media?.positionMs,
                mediaFilesize = media?.fileSize,
                mediaMimeType = mediaMimeType,
                mediaPlaybackCompletionMs = media?.playbackCompletionMs,
                mediaLastPlayedMs = media?.lastPlayedMs,
                mediaPlayedDurationMs = media?.playedDurationMs,
                chapters = chapters,
                fallbackAuthor = null,
                fallbackThumbnailUrl = null,
                importNowMs = ctx.importNowMs,
            ),
    )
}

private fun isUserTouchedItem(
    read: Long,
    media: RawFeedMediaRow?,
    itemId: Long,
    favSet: Set<Long>,
    queueSet: Set<Long>,
): Boolean {
    val posMs = media?.positionMs ?: 0L
    val playedOrStarted = read == 1L || posMs > 0L
    val starredOrQueued = itemId in favSet || itemId in queueSet
    return playedOrStarted || starredOrQueued
}

private fun readFeeds(
    ctx: ReadTableContext,
    feedSchema: AntennaPodTableSchema,
): List<ParsedAntennaPodFeedRow> {
    val feedCols = feedSchema.cols
    val orderClause = feedSchema.orderByIdClause("Feeds")
    val sql =
        SQL_SELECT +
            "${defaultIntColSql(feedCols, COL_ID, 0)}, " +
            "${optTextColSql(feedCols, COL_TITLE, MAX_ANTENNAPOD_SHORT_TEXT_CHARS)}, " +
            "${optTextColSql(feedCols, "custom_title", MAX_ANTENNAPOD_SHORT_TEXT_CHARS)}, " +
            "${optTextColSql(feedCols, COL_DOWNLOAD_URL, MAX_ANTENNAPOD_URL_CHARS)}, " +
            "${optTextColSql(feedCols, COL_LINK, MAX_ANTENNAPOD_URL_CHARS)}, " +
            "${optTextColSql(feedCols, COL_DESCRIPTION, MAX_ANTENNAPOD_FEED_DESC_CHARS)}, " +
            "${optTextColSql(feedCols, "language", MAX_ANTENNAPOD_TINY_TEXT_CHARS)}, " +
            "${optTextColSql(feedCols, "author", MAX_ANTENNAPOD_SHORT_TEXT_CHARS)}, " +
            "${optTextColSql(feedCols, COL_IMAGE_URL, MAX_ANTENNAPOD_URL_CHARS)}, " +
            "${optTextColSql(feedCols, "username", MAX_ANTENNAPOD_TINY_TEXT_CHARS)}, " +
            "${optTextColSql(feedCols, "password", MAX_ANTENNAPOD_TINY_TEXT_CHARS)}, " +
            "${defaultIntColSql(feedCols, "auto_download", 0)}, " +
            "${optTextColSql(feedCols, "include_filter", MAX_ANTENNAPOD_SHORT_TEXT_CHARS)}, " +
            "${optTextColSql(feedCols, "exclude_filter", MAX_ANTENNAPOD_SHORT_TEXT_CHARS)}, " +
            "${optIntColSql(feedCols, "minimal_duration_filter")}, " +
            "${defaultIntColSql(feedCols, "keep_updated", 1)}, " +
            "${optRealColSql(feedCols, "feed_playback_speed")}, " +
            "${defaultIntColSql(feedCols, "feed_skip_intro", 0)}, " +
            "${defaultIntColSql(feedCols, "feed_skip_ending", 0)}, " +
            "${defaultIntColSql(feedCols, "new_episodes_action", 0)}, " +
            "${optIntColSql(feedCols, "feed_skip_silence")}, " +
            "${optTextColSql(feedCols, "tags", MAX_ANTENNAPOD_SHORT_TEXT_CHARS)}, " +
            "${defaultIntColSql(feedCols, "state", 0)}, " +
            "${optIntColSql(feedCols, "feed_volume_adaption")} " +
            "FROM Feeds NOT INDEXED $orderClause LIMIT ${MAX_ANTENNAPOD_FEEDS + 1}"
    val feeds = ArrayList<ParsedAntennaPodFeedRow>()
    var totalRows = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            ctx.budget.checkRow()
            totalRows++
            if (totalRows > MAX_ANTENNAPOD_FEEDS) {
                ctx.warnings.add(
                    "Backup exceeded maximum of $MAX_ANTENNAPOD_FEEDS feeds and was truncated"
                )
                break
            }
            feeds.add(extractFeedRow(stmt, ctx.touchedFeedIds, ctx.budget))
        }
    }
    return feeds
}

private fun extractFeedRow(
    stmt: SQLiteStatement,
    touchedFeedIds: Set<Long>,
    budget: AntennaPodReadBudget,
): ParsedAntennaPodFeedRow {
    val feedId = getOptLong(stmt, 0) ?: 0L
    return ParsedAntennaPodFeedRow(
        id = feedId,
        raw =
            RawAntennaPodFeed(
                title = getOptText(stmt, 1, budget),
                customTitle = getOptText(stmt, 2, budget),
                downloadUrl = getOptText(stmt, 3, budget),
                link = getOptText(stmt, 4, budget),
                description = getOptText(stmt, 5, budget),
                language = getOptText(stmt, 6, budget),
                author = getOptText(stmt, 7, budget),
                imageUrl = getOptText(stmt, 8, budget),
                username = getOptText(stmt, 9, budget),
                password = getOptText(stmt, 10, budget),
                autoDownload = getOptLong(stmt, 11) ?: 0L,
                includeFilter = getOptText(stmt, 12, budget),
                excludeFilter = getOptText(stmt, 13, budget),
                minimalDurationFilter = getOptLong(stmt, 14),
                keepUpdated = getOptLong(stmt, 15) ?: 1L,
                feedPlaybackSpeed = getOptDouble(stmt, 16),
                feedSkipIntro = getOptLong(stmt, 17) ?: 0L,
                feedSkipEnding = getOptLong(stmt, 18) ?: 0L,
                newEpisodesAction = getOptLong(stmt, 19) ?: 0L,
                feedSkipSilence = getOptLong(stmt, 20),
                feedVolumeAdaption = getOptLong(stmt, 23),
                tags = getOptText(stmt, 21, budget),
                state = getOptLong(stmt, 22) ?: 0L,
                hasUserTouchedEpisodes = feedId in touchedFeedIds,
            ),
    )
}

private fun mapBackupRowsViaFfi(backup: ParsedAntennaPodBackup): PreparedAntennaPodImport {
    val warnings = backup.warnings.toMutableList()
    val mappedFeeds = ArrayList<Pair<Long, MappedAntennaPodFeed>>()
    val feedsById = HashMap<Long, MappedAntennaPodFeed>()
    val feedHomeUrls = HashMap<Long, Set<String>>()
    var feedsSkipped = 0
    for (row in backup.feeds) {
        val result = antennapodMapFeed(row.raw)
        val mapped = result.feed
        if (mapped != null) {
            feedsById[row.id] = mapped
            feedHomeUrls[row.id] = buildFeedHomeUrls(mapped)
            mappedFeeds.add(row.id to mapped)
        } else {
            feedsSkipped++
            result.skipReason?.let(warnings::add)
        }
    }

    val linkCounts = countCanonicalItemLinks(backup.items, feedsById)
    val (mappedEpisodes, episodesSkipped) =
        mapEpisodesViaFfi(backup.items, feedsById, feedHomeUrls, linkCounts, warnings)
    val finalizedEpisodes = finalizeMappedEpisodes(mappedEpisodes)

    return PreparedAntennaPodImport(
        feeds = mappedFeeds,
        episodes = finalizedEpisodes,
        favoriteItemIds = backup.favoriteItemIds,
        queueItemIds = backup.queueItemIds,
        feedsSkipped = feedsSkipped,
        episodesSkipped = episodesSkipped,
        warnings = warnings,
    )
}

private fun buildFeedHomeUrls(mapped: MappedAntennaPodFeed): Set<String> = buildSet {
    add(canonicalizeSyncUrl(mapped.feedUrl))
    mapped.siteUrl?.let { add(canonicalizeSyncUrl(it)) }
}

private fun countCanonicalItemLinks(
    items: List<ParsedAntennaPodItemRow>,
    feedsById: Map<Long, MappedAntennaPodFeed>,
): Map<String, Int> {
    val counts = HashMap<String, Int>()
    for (item in items) {
        val canon = if (item.feedId in feedsById) canonicalPublicLinkOrNull(item.raw.link) else null
        if (canon != null) {
            counts[canon] = (counts[canon] ?: 0) + 1
        }
    }
    return counts
}

private fun isSharedCandidateLink(
    canonLink: String?,
    feedId: Long,
    feedHomeUrls: Map<Long, Set<String>>,
    linkCounts: Map<String, Int>,
): Boolean {
    if (canonLink == null) return false
    val count = linkCounts[canonLink] ?: 0
    val repeats = count > 1
    val matchesHome = feedHomeUrls[feedId]?.contains(canonLink) == true
    return repeats || matchesHome
}

private fun mapEpisodesViaFfi(
    items: List<ParsedAntennaPodItemRow>,
    feedsById: Map<Long, MappedAntennaPodFeed>,
    feedHomeUrls: Map<Long, Set<String>>,
    linkCounts: Map<String, Int>,
    warnings: MutableList<String>,
): Pair<List<PreparedAntennaPodEpisode>, Int> {
    val mappedEpisodes = ArrayList<PreparedAntennaPodEpisode>()
    var episodesSkipped = 0
    for (item in items) {
        val parentFeed = feedsById[item.feedId]
        if (parentFeed == null) {
            episodesSkipped++
            continue
        }
        val canonLink = canonicalPublicLinkOrNull(item.raw.link)
        val isSharedLink = isSharedCandidateLink(canonLink, item.feedId, feedHomeUrls, linkCounts)
        val result =
            antennapodMapEpisode(
                item.raw.copy(
                    isSharedLink = isSharedLink,
                    fallbackAuthor = parentFeed.author,
                    fallbackThumbnailUrl = parentFeed.thumbnailUrl,
                )
            )
        val mapped = result.episode
        if (mapped != null) {
            mappedEpisodes.add(PreparedAntennaPodEpisode(item.id, item.feedId, mapped))
        } else {
            episodesSkipped++
            result.skipReason?.let(warnings::add)
        }
    }
    return mappedEpisodes to episodesSkipped
}

private data class FallbackOccurrenceKey(
    val apFeedId: Long,
    val canonUrl: String,
    val trimmedTitle: String,
    val publishedAtMs: Long?,
)

private fun computeFallbackGuidForEpisode(
    apFeedId: Long,
    canonUrl: String,
    mapped: FfiAntennaPodMappedEpisode,
    fallbackOccurrences: MutableMap<FallbackOccurrenceKey, Int>,
): String? {
    if (mapped.guid != null) return null
    val key =
        FallbackOccurrenceKey(
            apFeedId = apFeedId,
            canonUrl = canonUrl,
            trimmedTitle = mapped.title.trim(),
            publishedAtMs = mapped.publishedAtMs,
        )
    val occ = fallbackOccurrences[key] ?: 0
    fallbackOccurrences[key] = occ + 1
    return antennapodFallbackGuid(
        url = mapped.url,
        title = mapped.title,
        publishedAtMs = mapped.publishedAtMs,
        occurrence = occ.toUInt(),
    )
}

private fun finalizeMappedEpisodes(
    episodes: List<PreparedAntennaPodEpisode>
): List<PreparedAntennaPodEpisode> {
    val canonUrls = ArrayList<String>(episodes.size)
    val canonMediaUrls = ArrayList<String?>(episodes.size)
    val urlCounts = HashMap<String, Int>(episodes.size)
    val mediaUrlCounts = HashMap<String, Int>(episodes.size)
    for (ep in episodes) {
        val canon = canonicalizeSyncUrl(ep.mapped.url)
        canonUrls.add(canon)
        urlCounts[canon] = (urlCounts[canon] ?: 0) + 1
        val mediaUrl = ep.mapped.audioUrl ?: ep.mapped.videoUrl
        val canonMedia = if (!mediaUrl.isNullOrBlank()) canonicalizeSyncUrl(mediaUrl) else null
        canonMediaUrls.add(canonMedia)
        if (canonMedia != null) {
            mediaUrlCounts[canonMedia] = (mediaUrlCounts[canonMedia] ?: 0) + 1
        }
    }
    val fallbackOccurrences = HashMap<FallbackOccurrenceKey, Int>()
    return episodes.mapIndexed { idx, ep ->
        val canonUrl = canonUrls[idx]
        val urlCount = urlCounts[canonUrl] ?: 0
        val updatedMapped =
            if (urlCount > 1 && !ep.mapped.hasSharedUrl) {
                ep.mapped.copy(hasSharedUrl = true)
            } else {
                ep.mapped
            }
        val canonMedia = canonMediaUrls[idx]
        val mediaCount = if (canonMedia != null) mediaUrlCounts[canonMedia] ?: 0 else 0
        val hasSharedMedia = mediaCount > 1
        val fallbackGuid =
            computeFallbackGuidForEpisode(ep.apFeedId, canonUrl, updatedMapped, fallbackOccurrences)
        ep.copy(
            mapped = updatedMapped,
            fallbackGuid = fallbackGuid,
            hasSharedMediaUrl = hasSharedMedia,
        )
    }
}

private fun canonicalPublicLinkOrNull(rawLink: String?): String? =
    sanitizePublicHttpUrl(rawLink)?.let(::canonicalizeSyncUrl)?.takeIf { it.isNotEmpty() }

private fun getOptText(
    stmt: SQLiteStatement,
    index: Int,
    budget: AntennaPodReadBudget,
): String? =
    if (stmt.isNull(index)) {
        null
    } else {
        budget.accountText(runCatching { stmt.getText(index) }.getOrNull())
    }

private fun getOptLong(stmt: SQLiteStatement, index: Int): Long? =
    if (stmt.isNull(index)) null else runCatching { stmt.getLong(index) }.getOrNull()

private fun getOptDouble(stmt: SQLiteStatement, index: Int): Double? =
    if (stmt.isNull(index)) null else runCatching { stmt.getDouble(index) }.getOrNull()

internal fun immutableSqliteFileUri(file: File): String {
    val rawPath = file.absolutePath.replace('\\', '/')
    val leadingSlash = if (rawPath.startsWith("/")) "" else "/"
    val encoded =
        buildString(rawPath.length + 16) {
            append("file://")
            append(leadingSlash)
            for (byte in rawPath.toByteArray(Charsets.UTF_8)) {
                val code = byte.toInt() and HEX_MASK
                if (isSafeUriPathByte(code)) {
                    append(code.toChar())
                } else {
                    append('%')
                    append(HEX_DIGITS[code shr HEX_SHIFT and HEX_LOW_MASK])
                    append(HEX_DIGITS[code and HEX_LOW_MASK])
                }
            }
            append("?immutable=1")
        }
    return encoded
}

private const val ASCII_LIMIT = 128
private const val SAFE_URI_PATH_PUNCT = "/-_.~"

private fun isSafeUriPathByte(code: Int): Boolean {
    if (code >= ASCII_LIMIT) return false
    val ch = code.toChar()
    return ch.isLetterOrDigit() || ch in SAFE_URI_PATH_PUNCT
}
