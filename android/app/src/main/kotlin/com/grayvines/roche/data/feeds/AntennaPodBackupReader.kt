@file:Suppress("MagicNumber")

package com.grayvines.roche.data.feeds

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import androidx.sqlite.driver.bundled.SQLITE_OPEN_URI
import androidx.sqlite.execSQL
import com.grayvines.roche.core.canonicalizeSyncUrl
import com.grayvines.roche.core.sanitizePublicHttpUrl
import java.io.File
import java.io.IOException
import java.util.Locale
import uniffi.roche_core.MappedAntennaPodFeed
import uniffi.roche_core.PodcastChapter as CorePodcastChapter
import uniffi.roche_core.RawAntennaPodEpisode
import uniffi.roche_core.RawAntennaPodFeed
import uniffi.roche_core_ffi.FfiAntennaPodMappedEpisode
import uniffi.roche_core_ffi.FfiFeedException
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
private const val SQL_ORDER_BY_ID_ASC = "ORDER BY id ASC"

internal class InvalidAntennaPodBackupException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

internal data class PreparedAntennaPodEpisode(
    val apItemId: Long,
    val apFeedId: Long,
    val mapped: FfiAntennaPodMappedEpisode,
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

private data class ReadTableContext(
    val conn: SQLiteConnection,
    val importNowMs: Long,
    val touchedFeedIds: MutableSet<Long> = HashSet(),
    val warnings: MutableList<String> = ArrayList(),
)

internal fun readAndPrepareAntennaPodBackup(
    backupFile: File,
    importNowMs: Long = System.currentTimeMillis(),
): PreparedAntennaPodImport {
    validateBackupFileHeader(backupFile)
    val backup = openAndReadBackupTables(backupFile, importNowMs)
    return mapBackupRowsViaFfi(backup)
}

private fun validateBackupFileHeader(backupFile: File) {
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
    importNowMs: Long,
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
        conn.execSQL("PRAGMA query_only = ON")
        readAllBackupTables(ReadTableContext(conn = conn, importNowMs = importNowMs))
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
    val feedCols = readTableColumns(ctx.conn, "Feeds")
    val itemCols = readTableColumns(ctx.conn, "FeedItems")
    if (feedCols.isEmpty() || itemCols.isEmpty()) {
        throw InvalidAntennaPodBackupException(
            "Not a valid AntennaPod backup: missing required Feeds or FeedItems table"
        )
    }
    val mediaCols = readTableColumns(ctx.conn, "FeedMedia")
    val chapterCols = readTableColumns(ctx.conn, "SimpleChapters")
    val favCols = readTableColumns(ctx.conn, "Favorites")
    val queueCols = readTableColumns(ctx.conn, "Queue")

    val favoriteItemIds = readFavorites(ctx, favCols)
    val queueItemIds = readQueue(ctx, queueCols)
    val (mediaByItem, mediaById) = readFeedMedia(ctx.conn, mediaCols)
    val chaptersByItem = readSimpleChapters(ctx, chapterCols)
    val items =
        readFeedItems(
            ctx = ctx,
            itemCols = itemCols,
            favSet = favoriteItemIds.toHashSet(),
            queueSet = queueItemIds.toHashSet(),
            mediaByItem = mediaByItem,
            mediaById = mediaById,
            chaptersByItem = chaptersByItem,
        )
    val feeds = readFeeds(ctx, feedCols)
    return ParsedAntennaPodBackup(
        feeds = feeds,
        items = items,
        favoriteItemIds = favoriteItemIds,
        queueItemIds = queueItemIds,
        warnings = ctx.warnings,
    )
}

private fun readTableColumns(conn: SQLiteConnection, tableName: String): Set<String> {
    val cols = HashSet<String>()
    conn.prepare("PRAGMA table_info(\"$tableName\")").use { stmt ->
        while (stmt.step()) {
            // PRAGMA table_info columns: 0=cid, 1=name
            if (!stmt.isNull(1)) {
                cols.add(stmt.getText(1).lowercase(Locale.ROOT))
            }
        }
    }
    return cols
}

private fun readFavorites(ctx: ReadTableContext, favCols: Set<String>): List<Long> {
    if (COL_FEEDITEM !in favCols) return emptyList()
    val sql =
        "SELECT $COL_FEEDITEM AS $COL_FEEDITEM, ${optCol(favCols, COL_FEED)} " +
            "FROM Favorites LIMIT ${MAX_ANTENNAPOD_ITEMS + 1}"
    val ids = ArrayList<Long>()
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step() && ids.size < MAX_ANTENNAPOD_ITEMS) {
            getOptLong(stmt, 0)?.let(ids::add)
            getOptLong(stmt, 1)?.let(ctx.touchedFeedIds::add)
        }
    }
    return ids
}

private fun readQueue(ctx: ReadTableContext, queueCols: Set<String>): List<Long> {
    if (COL_FEEDITEM !in queueCols) return emptyList()
    val orderClause = if (COL_ID in queueCols) SQL_ORDER_BY_ID_ASC else ""
    val sql =
        "SELECT $COL_FEEDITEM AS $COL_FEEDITEM, ${optCol(queueCols, COL_FEED)} " +
            "FROM Queue $orderClause LIMIT ${MAX_ANTENNAPOD_QUEUE_ITEMS + 1}"
    val ids = ArrayList<Long>()
    var totalRows = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            totalRows++
            if (totalRows > MAX_ANTENNAPOD_QUEUE_ITEMS) {
                ctx.warnings.add(
                    "Queue exceeded maximum of $MAX_ANTENNAPOD_QUEUE_ITEMS items and was truncated"
                )
                break
            }
            getOptLong(stmt, 0)?.let(ids::add)
            getOptLong(stmt, 1)?.let(ctx.touchedFeedIds::add)
        }
    }
    return ids
}

private fun readFeedMedia(
    conn: SQLiteConnection,
    mediaCols: Set<String>,
): Pair<Map<Long, RawFeedMediaRow>, Map<Long, RawFeedMediaRow>> {
    val byItem = HashMap<Long, RawFeedMediaRow>()
    val byId = HashMap<Long, RawFeedMediaRow>()
    if (mediaCols.isEmpty()) return byItem to byId
    val sql =
        SQL_SELECT +
            "${defaultIntCol(mediaCols, COL_ID, 0)}, " +
            "${optCol(mediaCols, COL_FEEDITEM)}, " +
            "${optCol(mediaCols, COL_DOWNLOAD_URL)}, " +
            "${optCol(mediaCols, "duration")}, " +
            "${optCol(mediaCols, "position")}, " +
            "${optCol(mediaCols, "filesize")}, " +
            "${optCol(mediaCols, "mime_type")}, " +
            "${optCol(mediaCols, "playback_completion_date")}, " +
            "${optCol(mediaCols, "last_played_time")}, " +
            "${optCol(mediaCols, "played_duration")} " +
            "FROM FeedMedia LIMIT ${MAX_ANTENNAPOD_ITEMS + 1}"
    var count = 0
    conn.prepare(sql).use { stmt ->
        while (stmt.step() && count < MAX_ANTENNAPOD_ITEMS) {
            count++
            val row =
                RawFeedMediaRow(
                    id = getOptLong(stmt, 0) ?: 0L,
                    feedItemId = getOptLong(stmt, 1),
                    downloadUrl = getOptText(stmt, 2),
                    durationMs = getOptLong(stmt, 3),
                    positionMs = getOptLong(stmt, 4),
                    fileSize = getOptLong(stmt, 5),
                    mimeType = getOptText(stmt, 6),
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
    chapterCols: Set<String>,
): MutableMap<Long, MutableList<CorePodcastChapter>> {
    val chaptersByItem = HashMap<Long, MutableList<CorePodcastChapter>>()
    if (COL_FEEDITEM !in chapterCols || COL_START !in chapterCols) return chaptersByItem
    val orderClause =
        if (COL_ID in chapterCols) {
            "ORDER BY $COL_START ASC, $COL_ID ASC"
        } else {
            "ORDER BY $COL_START ASC"
        }
    val sql =
        "SELECT $COL_FEEDITEM AS $COL_FEEDITEM, ${optCol(chapterCols, COL_TITLE)}, " +
            "$COL_START AS $COL_START, " +
            "${optCol(chapterCols, COL_LINK)}, ${optCol(chapterCols, COL_IMAGE_URL)} " +
            "FROM SimpleChapters $orderClause LIMIT ${MAX_ANTENNAPOD_CHAPTERS + 1}"
    var totalRows = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            totalRows++
            if (totalRows > MAX_ANTENNAPOD_CHAPTERS) {
                ctx.warnings.add(
                    "Chapters exceeded maximum of $MAX_ANTENNAPOD_CHAPTERS rows and were truncated"
                )
                break
            }
            appendChapterRow(stmt, chaptersByItem)
        }
    }
    return chaptersByItem
}

private fun appendChapterRow(
    stmt: SQLiteStatement,
    chaptersByItem: MutableMap<Long, MutableList<CorePodcastChapter>>,
) {
    val feedItemId = getOptLong(stmt, 0)
    val startMs = getOptLong(stmt, 2)
    if (feedItemId != null && startMs != null) {
        val list = chaptersByItem.getOrPut(feedItemId) { ArrayList() }
        if (list.size < MAX_ANTENNAPOD_CHAPTERS_PER_ITEM) {
            list.add(
                CorePodcastChapter(
                    title = getOptText(stmt, 1).orEmpty(),
                    startMs = startMs,
                    link = getOptText(stmt, 3),
                    imageUrl = getOptText(stmt, 4),
                )
            )
        }
    }
}

private fun readFeedItems(
    ctx: ReadTableContext,
    itemCols: Set<String>,
    favSet: Set<Long>,
    queueSet: Set<Long>,
    mediaByItem: Map<Long, RawFeedMediaRow>,
    mediaById: Map<Long, RawFeedMediaRow>,
    chaptersByItem: MutableMap<Long, MutableList<CorePodcastChapter>>,
): List<ParsedAntennaPodItemRow> {
    val orderClause = if (COL_ID in itemCols) SQL_ORDER_BY_ID_ASC else ""
    val sql =
        SQL_SELECT +
            "${defaultIntCol(itemCols, COL_ID, 0)}, " +
            "${defaultIntCol(itemCols, COL_FEED, 0)}, " +
            "${optCol(itemCols, COL_TITLE)}, " +
            "${optCol(itemCols, "pubdate")}, " +
            "${defaultIntCol(itemCols, "read", 0)}, " +
            "${optCol(itemCols, COL_LINK)}, " +
            "${optCol(itemCols, COL_DESCRIPTION)}, " +
            "${optCol(itemCols, "media")}, " +
            "${optCol(itemCols, "item_identifier")}, " +
            "${optCol(itemCols, COL_IMAGE_URL)}, " +
            "${optCol(itemCols, "podcastindex_chapter_url")}, " +
            "${optCol(itemCols, "podcastindex_transcript_url")}, " +
            "${optCol(itemCols, "podcastindex_transcript_type")} " +
            "FROM FeedItems $orderClause LIMIT ${MAX_ANTENNAPOD_ITEMS + 1}"
    val items = ArrayList<ParsedAntennaPodItemRow>()
    var totalRows = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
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
    val media = mediaByItem[itemId] ?: mediaFk?.let { mediaById[it] }
    if (isUserTouchedItem(read, media, itemId, favSet, queueSet)) {
        ctx.touchedFeedIds.add(feedId)
    }
    val chapters = chaptersByItem.remove(itemId).orEmpty()
    return ParsedAntennaPodItemRow(
        id = itemId,
        feedId = feedId,
        raw =
            RawAntennaPodEpisode(
                title = getOptText(stmt, 2),
                pubDateMs = getOptLong(stmt, 3),
                read = read,
                inQueue = itemId in queueSet,
                isSharedLink = false,
                link = getOptText(stmt, 5),
                description = getOptText(stmt, 6),
                itemIdentifier = getOptText(stmt, 8),
                imageUrl = getOptText(stmt, 9),
                podcastindexChapterUrl = getOptText(stmt, 10),
                podcastindexTranscriptUrl = getOptText(stmt, 11),
                podcastindexTranscriptType = getOptText(stmt, 12),
                mediaDownloadUrl = media?.downloadUrl,
                mediaDurationMs = media?.durationMs,
                mediaPositionMs = media?.positionMs,
                mediaFilesize = media?.fileSize,
                mediaMimeType = media?.mimeType,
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
    feedCols: Set<String>,
): List<ParsedAntennaPodFeedRow> {
    val orderClause = if (COL_ID in feedCols) SQL_ORDER_BY_ID_ASC else ""
    val sql =
        SQL_SELECT +
            "${defaultIntCol(feedCols, COL_ID, 0)}, " +
            "${optCol(feedCols, COL_TITLE)}, " +
            "${optCol(feedCols, "custom_title")}, " +
            "${optCol(feedCols, COL_DOWNLOAD_URL)}, " +
            "${optCol(feedCols, COL_LINK)}, " +
            "${optCol(feedCols, COL_DESCRIPTION)}, " +
            "${optCol(feedCols, "language")}, " +
            "${optCol(feedCols, "author")}, " +
            "${optCol(feedCols, COL_IMAGE_URL)}, " +
            "${optCol(feedCols, "username")}, " +
            "${optCol(feedCols, "password")}, " +
            "${defaultIntCol(feedCols, "auto_download", 0)}, " +
            "${optCol(feedCols, "include_filter")}, " +
            "${optCol(feedCols, "exclude_filter")}, " +
            "${optCol(feedCols, "minimal_duration_filter")}, " +
            "${defaultIntCol(feedCols, "keep_updated", 1)}, " +
            "${optCol(feedCols, "feed_playback_speed")}, " +
            "${defaultIntCol(feedCols, "feed_skip_intro", 0)}, " +
            "${defaultIntCol(feedCols, "feed_skip_ending", 0)}, " +
            "${defaultIntCol(feedCols, "new_episodes_action", 0)}, " +
            "${optCol(feedCols, "feed_skip_silence")}, " +
            "${optCol(feedCols, "tags")}, " +
            "${defaultIntCol(feedCols, "state", 0)}, " +
            "${optCol(feedCols, "feed_volume_adaption")} " +
            "FROM Feeds $orderClause LIMIT ${MAX_ANTENNAPOD_FEEDS + 1}"
    val feeds = ArrayList<ParsedAntennaPodFeedRow>()
    var totalRows = 0
    ctx.conn.prepare(sql).use { stmt ->
        while (stmt.step()) {
            totalRows++
            if (totalRows > MAX_ANTENNAPOD_FEEDS) {
                ctx.warnings.add(
                    "Backup exceeded maximum of $MAX_ANTENNAPOD_FEEDS feeds and was truncated"
                )
                break
            }
            feeds.add(extractFeedRow(stmt, ctx.touchedFeedIds))
        }
    }
    return feeds
}

private fun extractFeedRow(
    stmt: SQLiteStatement,
    touchedFeedIds: Set<Long>,
): ParsedAntennaPodFeedRow {
    val feedId = getOptLong(stmt, 0) ?: 0L
    return ParsedAntennaPodFeedRow(
        id = feedId,
        raw =
            RawAntennaPodFeed(
                title = getOptText(stmt, 1),
                customTitle = getOptText(stmt, 2),
                downloadUrl = getOptText(stmt, 3),
                link = getOptText(stmt, 4),
                description = getOptText(stmt, 5),
                language = getOptText(stmt, 6),
                author = getOptText(stmt, 7),
                imageUrl = getOptText(stmt, 8),
                username = getOptText(stmt, 9),
                password = getOptText(stmt, 10),
                autoDownload = getOptLong(stmt, 11) ?: 0L,
                includeFilter = getOptText(stmt, 12),
                excludeFilter = getOptText(stmt, 13),
                minimalDurationFilter = getOptLong(stmt, 14),
                keepUpdated = getOptLong(stmt, 15) ?: 1L,
                feedPlaybackSpeed = getOptDouble(stmt, 16),
                feedSkipIntro = getOptLong(stmt, 17) ?: 0L,
                feedSkipEnding = getOptLong(stmt, 18) ?: 0L,
                newEpisodesAction = getOptLong(stmt, 19) ?: 0L,
                feedSkipSilence = getOptLong(stmt, 20),
                feedVolumeAdaption = getOptLong(stmt, 23),
                tags = getOptText(stmt, 21),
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
    val finalizedEpisodes = markRepeatingMappedUrlsAsShared(mappedEpisodes)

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

private fun markRepeatingMappedUrlsAsShared(
    episodes: List<PreparedAntennaPodEpisode>
): List<PreparedAntennaPodEpisode> {
    val urlCounts = HashMap<String, Int>(episodes.size)
    for (ep in episodes) {
        val canon = canonicalizeSyncUrl(ep.mapped.url)
        urlCounts[canon] = (urlCounts[canon] ?: 0) + 1
    }
    return episodes.map { ep ->
        val count = urlCounts[canonicalizeSyncUrl(ep.mapped.url)] ?: 0
        if (count > 1 && !ep.mapped.hasSharedUrl) {
            ep.copy(mapped = ep.mapped.copy(hasSharedUrl = true))
        } else {
            ep
        }
    }
}

private fun canonicalPublicLinkOrNull(rawLink: String?): String? =
    sanitizePublicHttpUrl(rawLink)?.let(::canonicalizeSyncUrl)?.takeIf { it.isNotEmpty() }

private fun optCol(cols: Set<String>, col: String): String =
    if (col in cols) "$col AS $col" else "NULL AS $col"

private fun defaultIntCol(cols: Set<String>, col: String, defaultVal: Long): String =
    if (col in cols) "COALESCE($col, $defaultVal) AS $col" else "$defaultVal AS $col"

private fun getOptText(stmt: SQLiteStatement, index: Int): String? =
    if (stmt.isNull(index)) null else runCatching { stmt.getText(index) }.getOrNull()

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
