package com.grayvines.roche.bench

import androidx.sqlite.SQLiteConnection
import com.grayvines.roche.data.InboxBatchDismissScopeKey
import com.grayvines.roche.data.InboxWindowData
import com.grayvines.roche.data.InboxWindowQuery
import com.grayvines.roche.data.RecentEntryCache
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.hydratePreviewEntriesByIds
import com.grayvines.roche.data.loadHomeDomainDataWithStatus
import com.grayvines.roche.data.loadInboxBatchDismissSummary
import com.grayvines.roche.data.loadInboxWindowData
import com.grayvines.roche.data.local.COUNT_VISIBLE_UNREAD_INBOX_SQL
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.FEED_SCOPED_ALL_FORMAT_INBOX_IDS_SQL
import com.grayvines.roche.data.local.FEED_STATS_SQL
import com.grayvines.roche.data.local.FeedRow
import com.grayvines.roche.data.local.IN_PROGRESS_READER_ENTRY_IDS_SQL
import com.grayvines.roche.data.local.LEGACY_FEED_LINKS_FOR_ENTRIES_SQL
import com.grayvines.roche.data.local.LocalSyncFlagEntity
import com.grayvines.roche.data.local.RocheDatabase
import com.grayvines.roche.data.local.TAG_SCOPED_ALL_FORMAT_INBOX_IDS_SQL
import com.grayvines.roche.data.local.TAG_UNREAD_COUNTS_SQL
import com.grayvines.roche.data.local.VISIBLE_ARCHIVED_ALL_FORMAT_INBOX_IDS_SQL
import com.grayvines.roche.data.local.VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL
import com.grayvines.roche.data.local.VISIBLE_UNREAD_ALL_FORMAT_INBOX_IDS_SQL
import com.grayvines.roche.data.local.VISIBLE_UNREAD_FORMATTED_CORR_INBOX_IDS_SQL
import com.grayvines.roche.model.InboxFilter
import com.grayvines.roche.model.InboxFormatFilter
import com.grayvines.roche.ranking.EpRankingEngine
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import kotlin.math.roundToLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

internal val FIXED_BENCH_NOW: Instant = Instant.parse("2026-04-01T12:00:00Z")
private const val CONTENTION_WRITES_PER_ITER = 5
private const val IN_PROGRESS_READER_LIMIT = 10
private const val EXPLAIN_MAX_CHARS = 512
private const val EXPLAIN_LEGACY_LINK_ID_COUNT = 150

internal enum class AndroidCaseKind(
    val id: String,
    val group: String,
    val usesDb: Boolean = true,
) {
    INBOX_WINDOW_UNREAD_ALL_WARM("inbox[window_unread_all_warm]", "inbox"),
    INBOX_WINDOW_UNREAD_ALL_COLD("inbox[window_unread_all_cold]", "inbox"),
    INBOX_WINDOW_UNREAD_ARTICLES("inbox[window_unread_articles]", "inbox"),
    INBOX_WINDOW_ARCHIVED_ALL("inbox[window_archived_all]", "inbox"),
    INBOX_WINDOW_FEED_SCOPED("inbox[window_feed_scoped]", "inbox"),
    INBOX_WINDOW_TAG_SCOPED("inbox[window_tag_scoped]", "inbox"),
    INBOX_IDS_UNREAD_ALL("inbox[ids_unread_all]", "inbox"),
    INBOX_HYDRATE_150("inbox[hydrate_150]", "inbox"),
    INBOX_LEGACY_FEED_LINKS("inbox[legacy_feed_links]", "inbox"),
    INBOX_TAG_UNREAD_COUNTS("inbox[tag_unread_counts]", "inbox"),
    INBOX_COUNT_UNREAD("inbox[count_unread]", "inbox"),
    INBOX_BATCH_DISMISS_SUMMARY("inbox[batch_dismiss_summary]", "inbox"),
    INBOX_CONTENTION_WINDOW_VS_SUMMARY_AND_WRITE(
        "inbox[contention_window_vs_summary_and_write]",
        "inbox",
    ),
    HOME_COLD_LOAD("home[cold_load]", "home"),
    HOME_IN_PROGRESS_READER("home[in_progress_reader]", "home"),
    FEEDS_STATS_LOAD("feeds[stats_load]", "feeds"),
    SEARCH_DIARY_NOTES_LIKE("search[diary_notes_like]", "search"),
    RANKING_EP_SOLVE("ranking[ep_solve]", "ranking", usesDb = false),
}

internal data class CaseRunOutcome(
    val parity: String,
    val resultCount: Int,
) {
    fun toRunOut(handles: AndroidFixtureHandles): MelSuite.RunOut =
        MelSuite.RunOut(
            parity = parity,
            extraInfo =
                mapOf(
                    "scale" to handles.scaleEntries,
                    "total_entries" to handles.totalEntries,
                    "feed_count" to handles.feedCount,
                    "result_count" to resultCount,
                ),
        )
}

internal data class BenchContext(
    val sourceDbFile: File,
    val db: RocheDatabase,
    val handles: AndroidFixtureHandles,
    val feedsById: Map<String, FeedRow>,
)

internal suspend fun closeBenchResources(
    scope: CoroutineScope,
    db: RocheDatabase?,
    scratchDir: File,
) {
    withContext(NonCancellable) {
        try {
            scope.coroutineContext[Job]?.cancelAndJoin()
        } finally {
            try {
                db?.close()
            } finally {
                deleteScratchDirQuietly(scratchDir)
            }
        }
    }
}

private class ColdInboxSession(
    val dir: File,
    val scope: CoroutineScope,
    val db: RocheDatabase,
) {
    suspend fun close() {
        closeBenchResources(scope, db, dir)
    }
}

private suspend fun openColdInboxSession(sourceDbFile: File): ColdInboxSession {
    val (coldDir, coldDbFile) = copySqliteToScratchDir(sourceDbFile, "roche-android-bench-cold-")
    val freshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var opened: RocheDatabase? = null
    var ok = false
    try {
        val db = openBenchRocheDatabase(coldDbFile, freshScope)
        opened = db
        ok = true
        return ColdInboxSession(coldDir, freshScope, db)
    } finally {
        if (!ok) {
            closeBenchResources(freshScope, opened, coldDir)
        }
    }
}

internal suspend fun measureAndroidCase(
    runCtx: MelSuite.RunCtx,
    benchCtx: BenchContext,
    kind: AndroidCaseKind,
): MelSuite.TimedOut {
    var last: CaseRunOutcome? = null
    val t0 = System.nanoTime()
    var i = 0
    while (i < runCtx.iters) {
        val outcome = executeCaseOnce(benchCtx, kind)
        MelSuite.blackhole(outcome)
        last = outcome
        i += 1
    }
    val totalNs = (System.nanoTime() - t0).coerceAtLeast(0L)
    return MelSuite.TimedOut(
        totalNs = totalNs,
        out = requireNotNull(last).toRunOut(benchCtx.handles),
    )
}

internal suspend fun measureColdInboxWindow(
    ctx: MelSuite.RunCtx,
    sourceDbFile: File,
    handles: AndroidFixtureHandles,
): MelSuite.TimedOut {
    val query = InboxWindowQuery(filter = InboxFilter.UNREAD, formatFilter = InboxFormatFilter.ALL)
    var lastOutcome: CaseRunOutcome? = null
    val timed =
        ctx.measureEach(
            setup = { openColdInboxSession(sourceDbFile) },
            teardown = { it.close() },
        ) { session ->
            val data =
                loadInboxWindowData(
                    dao = session.db.dao(),
                    query = query,
                    recentCache = RecentEntryCache(),
                    nowInstant = FIXED_BENCH_NOW,
                    includeBatchDismissSummary = false,
                )
            val outcome = hashWindowData(data)
            MelSuite.blackhole(outcome)
            lastOutcome = outcome
            MelSuite.RunOut()
        }
    return MelSuite.TimedOut(
        totalNs = timed.totalNs,
        out = requireNotNull(lastOutcome).toRunOut(handles),
    )
}

internal suspend fun measureContentionWindow(
    ctx: MelSuite.RunCtx,
    db: RocheDatabase,
    handles: AndroidFixtureHandles,
): MelSuite.TimedOut {
    val query = InboxWindowQuery(filter = InboxFilter.UNREAD, formatFilter = InboxFormatFilter.ALL)
    val summaryScope = InboxBatchDismissScopeKey(filter = InboxFilter.UNREAD)
    var totalNs = 0L
    var lastOutcome: CaseRunOutcome? = null
    repeat(ctx.iters) { iter ->
        val (dtNs, outcome) = runSingleContentionIteration(db, query, summaryScope, iter)
        totalNs += dtNs
        MelSuite.blackhole(outcome)
        lastOutcome = outcome
    }
    return MelSuite.TimedOut(
        totalNs = totalNs,
        out = requireNotNull(lastOutcome).toRunOut(handles),
    )
}

private suspend fun runSingleContentionIteration(
    db: RocheDatabase,
    query: InboxWindowQuery,
    summaryScope: InboxBatchDismissScopeKey,
    iter: Int,
): Pair<Long, CaseRunOutcome> = coroutineScope {
    val dao = db.dao()
    val startGate = CompletableDeferred<Unit>()
    val windowJob =
        async(Dispatchers.Default) {
            startGate.await()
            val data =
                loadInboxWindowData(
                    dao = dao,
                    query = query,
                    recentCache = RecentEntryCache(),
                    nowInstant = FIXED_BENCH_NOW,
                    includeBatchDismissSummary = false,
                )
            hashWindowData(data)
        }
    val summaryJob =
        async(Dispatchers.IO) {
            startGate.await()
            loadInboxBatchDismissSummary(dao, summaryScope, nowInstant = FIXED_BENCH_NOW)
        }
    val writeJob =
        async(Dispatchers.IO) {
            startGate.await()
            writeContentionTicks(db, iter)
        }
    val t0 = System.nanoTime()
    startGate.complete(Unit)
    awaitAll(windowJob, summaryJob, writeJob)
    val dtNs = (System.nanoTime() - t0).coerceAtLeast(0L)
    val winOutcome = windowJob.await()
    val summary = summaryJob.await()
    MelSuite.blackhole(summary)
    val combined =
        CaseRunOutcome(
            parity = "${winOutcome.parity}:d=${summary.dismissibleCount}",
            resultCount = winOutcome.resultCount,
        )
    dtNs to combined
}

private suspend fun writeContentionTicks(db: RocheDatabase, iter: Int) {
    val dao = db.dao()
    repeat(CONTENTION_WRITES_PER_ITER) { step ->
        db.inBackgroundWriteTx {
            dao.upsertLocalSyncFlag(
                LocalSyncFlagEntity(
                    flagKey = "bench_contention_tick",
                    flagValue = "$iter:$step",
                )
            )
        }
    }
}

internal suspend fun executeCaseOnce(ctx: BenchContext, kind: AndroidCaseKind): CaseRunOutcome =
    executeWindowCaseOrNull(ctx, kind)
        ?: executeInboxDaoCaseOrNull(ctx, kind)
        ?: executeDomainCase(ctx, kind)

private suspend fun executeWindowCaseOrNull(
    ctx: BenchContext,
    kind: AndroidCaseKind,
): CaseRunOutcome? {
    val query =
        when (kind) {
            AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_WARM ->
                InboxWindowQuery(filter = InboxFilter.UNREAD)
            AndroidCaseKind.INBOX_WINDOW_UNREAD_ARTICLES ->
                InboxWindowQuery(
                    filter = InboxFilter.UNREAD,
                    formatFilter = InboxFormatFilter.ARTICLES,
                )
            AndroidCaseKind.INBOX_WINDOW_ARCHIVED_ALL ->
                InboxWindowQuery(filter = InboxFilter.ARCHIVED)
            AndroidCaseKind.INBOX_WINDOW_FEED_SCOPED ->
                InboxWindowQuery(
                    filter = InboxFilter.UNREAD,
                    selectedFeedId = ctx.handles.primaryFeedId,
                )
            AndroidCaseKind.INBOX_WINDOW_TAG_SCOPED ->
                InboxWindowQuery(
                    filter = InboxFilter.UNREAD,
                    selectedTag = ctx.handles.primaryTagName,
                )
            else -> null
        }
    if (query != null) {
        val data =
            loadInboxWindowData(
                dao = ctx.db.dao(),
                query = query,
                recentCache = RecentEntryCache(),
                nowInstant = FIXED_BENCH_NOW,
                includeBatchDismissSummary = false,
            )
        return hashWindowData(data)
    }
    return null
}

private suspend fun executeInboxDaoCaseOrNull(
    ctx: BenchContext,
    kind: AndroidCaseKind,
): CaseRunOutcome? =
    when (kind) {
        AndroidCaseKind.INBOX_IDS_UNREAD_ALL -> runIdsUnreadAll(ctx)
        AndroidCaseKind.INBOX_HYDRATE_150 -> runHydrate150(ctx)
        AndroidCaseKind.INBOX_LEGACY_FEED_LINKS -> runLegacyFeedLinks(ctx)
        AndroidCaseKind.INBOX_TAG_UNREAD_COUNTS -> runTagUnreadCounts(ctx)
        AndroidCaseKind.INBOX_COUNT_UNREAD -> runCountUnread(ctx)
        AndroidCaseKind.INBOX_BATCH_DISMISS_SUMMARY -> runBatchDismissSummary(ctx)
        else -> null
    }

private suspend fun executeDomainCase(ctx: BenchContext, kind: AndroidCaseKind): CaseRunOutcome =
    when (kind) {
        AndroidCaseKind.HOME_COLD_LOAD -> runHomeColdLoad(ctx)
        AndroidCaseKind.HOME_IN_PROGRESS_READER -> runHomeInProgressReader(ctx)
        AndroidCaseKind.FEEDS_STATS_LOAD -> runFeedsStatsLoad(ctx)
        AndroidCaseKind.SEARCH_DIARY_NOTES_LIKE -> runSearchDiaryNotesLike(ctx)
        AndroidCaseKind.RANKING_EP_SOLVE -> runRankingEpSolve(ctx)
        else -> error("Unhandled Android benchmark case: ${kind.id}")
    }

private suspend fun runIdsUnreadAll(ctx: BenchContext): CaseRunOutcome {
    val ids = ctx.db.dao().getVisibleUnreadInboxIds(formatMode = "all", limit = 151)
    return hashIdList(ids)
}

private suspend fun runHydrate150(ctx: BenchContext): CaseRunOutcome {
    val hydrated =
        hydratePreviewEntriesByIds(
            dao = ctx.db.dao(),
            entryIds = ctx.handles.sampleHydrateIds,
            knownFeedsById = ctx.feedsById,
            preserveOrder = true,
            recentCache = null,
        )
    val h = Fnv1a64()
    for (entry in hydrated) {
        h.updateString(entry.id)
        h.updateString(entry.title)
    }
    return CaseRunOutcome("n=${hydrated.size}:${h.finishHex()}", hydrated.size)
}

private suspend fun runLegacyFeedLinks(ctx: BenchContext): CaseRunOutcome {
    val links =
        ctx.db
            .dao()
            .getLegacyFeedLinksForEntries(ctx.handles.sampleHydrateIds)
            .sortedWith(compareBy({ it.entryId }, { it.collectionId }))
    val h = Fnv1a64()
    for (row in links) {
        h.updateString(row.entryId)
        h.updateString(row.collectionId)
    }
    return CaseRunOutcome("links=${links.size}:${h.finishHex()}", links.size)
}

private suspend fun runTagUnreadCounts(ctx: BenchContext): CaseRunOutcome {
    val rows = ctx.db.dao().getTagUnreadCounts().sortedBy { it.id }
    val h = Fnv1a64()
    var total = 0
    for (row in rows) {
        h.updateString(row.id)
        h.updateInt(row.unreadCount)
        total += row.unreadCount
    }
    return CaseRunOutcome("tags=${rows.size}:unread=$total:${h.finishHex()}", rows.size)
}

private suspend fun runCountUnread(ctx: BenchContext): CaseRunOutcome {
    val count = ctx.db.dao().countVisibleUnreadInboxItems()
    return CaseRunOutcome("count=$count", count)
}

private suspend fun runBatchDismissSummary(ctx: BenchContext): CaseRunOutcome {
    val summary =
        loadInboxBatchDismissSummary(
            dao = ctx.db.dao(),
            scope = InboxBatchDismissScopeKey(filter = InboxFilter.UNREAD),
            nowInstant = FIXED_BENCH_NOW,
        )
    val parity =
        "d=${summary.dismissibleCount}:d7=${summary.olderThan7DaysCount}:" +
            "d30=${summary.olderThan30DaysCount}:p=${summary.protectedCount}"
    return CaseRunOutcome(parity, summary.dismissibleCount)
}

private suspend fun runHomeColdLoad(ctx: BenchContext): CaseRunOutcome {
    val freshCatalog = CatalogStore(ctx.db)
    val loaded =
        loadHomeDomainDataWithStatus(
            dao = ctx.db.dao(),
            catalog = freshCatalog,
            recentCache = RecentEntryCache(),
        )
    val h = Fnv1a64()
    h.updateInt(loaded.data.inboxUnreadCount)
    for (entry in loaded.data.entries.sortedBy { it.id }) {
        h.updateString(entry.id)
    }
    val parity =
        "unread=${loaded.data.inboxUnreadCount}:entries=${loaded.data.entries.size}:" +
            "feeds=${loaded.data.subscribedFeedIds.size}:${h.finishHex()}"
    return CaseRunOutcome(parity, loaded.data.entries.size)
}

private suspend fun runHomeInProgressReader(ctx: BenchContext): CaseRunOutcome {
    val ids = ctx.db.dao().getInProgressReaderEntryIds(limit = IN_PROGRESS_READER_LIMIT)
    return hashIdList(ids)
}

private suspend fun runFeedsStatsLoad(ctx: BenchContext): CaseRunOutcome {
    val rows = ctx.db.dao().getFeedStats().sortedBy { it.id }
    val h = Fnv1a64()
    var totalUnread = 0
    for (row in rows) {
        h.updateString(row.id)
        h.updateInt(row.unreadCount)
        h.updateInt(row.consumedCount)
        h.updateInt(row.entryCount)
        totalUnread += row.unreadCount
    }
    return CaseRunOutcome("feeds=${rows.size}:unread=$totalUnread:${h.finishHex()}", rows.size)
}

private suspend fun runSearchDiaryNotesLike(ctx: BenchContext): CaseRunOutcome {
    val rows = ctx.db.dao().searchDiaryLogsByLike(likePattern = "%distributed%")
    val h = Fnv1a64()
    for (row in rows) {
        h.updateString(row.id)
        h.updateString(row.entryId)
        h.updateString(row.ts)
    }
    return CaseRunOutcome("logs=${rows.size}:${h.finishHex()}", rows.size)
}

private fun runRankingEpSolve(ctx: BenchContext): CaseRunOutcome {
    val comps =
        EpRankingEngine.extractEpComponents(
            ctx.handles.rankingItemIds,
            ctx.handles.rankingOrderings,
        )
    val h = Fnv1a64()
    var solvedItems = 0
    for (comp in comps) {
        val scores = EpRankingEngine.solveEpComponent(comp) ?: continue
        solvedItems += scores.size
        for (score in scores) {
            h.updateLong((score.mean * 1_000_000.0).roundToLong())
            h.updateLong((score.variance * 1_000_000.0).roundToLong())
        }
    }
    return CaseRunOutcome("comps=${comps.size}:items=$solvedItems:${h.finishHex()}", solvedItems)
}

private fun hashWindowData(data: InboxWindowData): CaseRunOutcome {
    val h = Fnv1a64()
    for (entry in data.visibleEntries) {
        h.updateString(entry.id)
    }
    h.updateInt(if (data.hasMore) 1 else 0)
    h.updateInt(data.feeds.size)
    h.updateInt(data.tags.size)
    val parity = "n=${data.visibleEntries.size}:more=${if (data.hasMore) 1 else 0}:${h.finishHex()}"
    return CaseRunOutcome(parity, data.visibleEntries.size)
}

private fun hashIdList(ids: List<String>): CaseRunOutcome {
    val h = Fnv1a64()
    for (id in ids) {
        h.updateString(id)
    }
    return CaseRunOutcome("n=${ids.size}:${h.finishHex()}", ids.size)
}

internal fun collectExplainSummaries(
    scratchDbFile: File,
    handles: AndroidFixtureHandles,
): Map<AndroidCaseKind, String> {
    val out = LinkedHashMap<AndroidCaseKind, String>()
    ConfiguredBundledSQLiteDriver().open(scratchDbFile.absolutePath).use { conn ->
        collectInboxWindowExplains(conn, handles, out)
        collectAuxQueryExplains(conn, handles, out)
    }
    return out
}

private fun collectInboxWindowExplains(
    conn: SQLiteConnection,
    handles: AndroidFixtureHandles,
    out: MutableMap<AndroidCaseKind, String>,
) {
    val unreadAllSql = VISIBLE_UNREAD_ALL_FORMAT_INBOX_IDS_SQL.replace(":limit", "151")
    val unreadAllPlan = explainCompact(conn, unreadAllSql)
    out[AndroidCaseKind.INBOX_IDS_UNREAD_ALL] = unreadAllPlan
    out[AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_WARM] = unreadAllPlan
    out[AndroidCaseKind.INBOX_WINDOW_UNREAD_ALL_COLD] = unreadAllPlan

    val articlesSql =
        VISIBLE_UNREAD_FORMATTED_CORR_INBOX_IDS_SQL.replace(":formatMode", "'articles'")
            .replace(":limit", "151")
    out[AndroidCaseKind.INBOX_WINDOW_UNREAD_ARTICLES] = explainCompact(conn, articlesSql)

    val archivedSql = VISIBLE_ARCHIVED_ALL_FORMAT_INBOX_IDS_SQL.replace(":limit", "151")
    out[AndroidCaseKind.INBOX_WINDOW_ARCHIVED_ALL] = explainCompact(conn, archivedSql)

    val feedSql =
        FEED_SCOPED_ALL_FORMAT_INBOX_IDS_SQL.replace(
                ":feedId",
                sqlStringLiteral(handles.primaryFeedId),
            )
            .replace(":statusMode", "'unread'")
            .replace(":limit", "151")
    out[AndroidCaseKind.INBOX_WINDOW_FEED_SCOPED] = explainCompact(conn, feedSql)

    val tagSql =
        TAG_SCOPED_ALL_FORMAT_INBOX_IDS_SQL.replace(
                ":tagName",
                sqlStringLiteral(handles.primaryTagName),
            )
            .replace(":statusMode", "'unread'")
            .replace(":limit", "151")
    out[AndroidCaseKind.INBOX_WINDOW_TAG_SCOPED] = explainCompact(conn, tagSql)
}

private fun collectAuxQueryExplains(
    conn: SQLiteConnection,
    handles: AndroidFixtureHandles,
    out: MutableMap<AndroidCaseKind, String>,
) {
    out[AndroidCaseKind.INBOX_COUNT_UNREAD] = explainCompact(conn, COUNT_VISIBLE_UNREAD_INBOX_SQL)

    val summarySql =
        VISIBLE_UNREAD_ALL_FORMAT_BATCH_DISMISS_SUMMARY_SQL.replace(
                ":cutoff7dIso",
                "'2026-03-25T12:00:00.000Z'",
            )
            .replace(":cutoff30dIso", "'2026-03-02T12:00:00.000Z'")
    out[AndroidCaseKind.INBOX_BATCH_DISMISS_SUMMARY] = explainCompact(conn, summarySql)

    out[AndroidCaseKind.INBOX_TAG_UNREAD_COUNTS] = explainCompact(conn, TAG_UNREAD_COUNTS_SQL)
    out[AndroidCaseKind.FEEDS_STATS_LOAD] = explainCompact(conn, FEED_STATS_SQL)

    val sampleIds =
        handles.sampleHydrateIds.ifEmpty {
            List(EXPLAIN_LEGACY_LINK_ID_COUNT) { idx ->
                "bench-fi-${idx.toString().padStart(6, '0')}"
            }
        }
    val legacyInList = sampleIds.joinToString(", ", transform = ::sqlStringLiteral)
    val legacySql = LEGACY_FEED_LINKS_FOR_ENTRIES_SQL.replace(":entryIds", legacyInList)
    out[AndroidCaseKind.INBOX_LEGACY_FEED_LINKS] = explainCompact(conn, legacySql)

    val inProgressSql =
        IN_PROGRESS_READER_ENTRY_IDS_SQL.replace(":limit", IN_PROGRESS_READER_LIMIT.toString())
    out[AndroidCaseKind.HOME_IN_PROGRESS_READER] = explainCompact(conn, inProgressSql)
}

private fun sqlStringLiteral(raw: String): String = "'${raw.replace("'", "''")}'"

private fun explainCompact(conn: SQLiteConnection, sql: String): String {
    val lines = ArrayList<String>()
    conn.prepare("EXPLAIN QUERY PLAN $sql").use { stmt ->
        while (stmt.step()) {
            lines.add(stmt.getText(3))
        }
    }
    val joined = lines.joinToString(" | ")
    return if (joined.length <= EXPLAIN_MAX_CHARS) {
        joined
    } else {
        joined.take(EXPLAIN_MAX_CHARS - 3) + "..."
    }
}

private class Fnv1a64 {
    private var state: ULong = 0xcbf29ce484222325uL

    fun updateBytes(bytes: ByteArray) {
        for (b in bytes) {
            state = (state xor b.toUByte().toULong()) * 0x0100000001b3uL
        }
    }

    fun updateString(value: String) {
        updateBytes(value.toByteArray(StandardCharsets.UTF_8))
        state = (state xor 0xffuL) * 0x0100000001b3uL
    }

    fun updateLong(value: Long) {
        var x = value.toULong()
        repeat(8) {
            state = (state xor (x and 0xffuL)) * 0x0100000001b3uL
            x = x shr 8
        }
    }

    fun updateInt(value: Int) {
        updateLong(value.toLong())
    }

    fun finishHex(): String = state.toString(16).padStart(16, '0')
}
