package com.grayvines.roche.bench

import androidx.room3.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID
import com.grayvines.roche.core.runCatchingIgnoring
import com.grayvines.roche.data.catalog.CatalogStore
import com.grayvines.roche.data.local.ConfiguredBundledSQLiteDriver
import com.grayvines.roche.data.local.RocheDatabase
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

internal const val DEFAULT_BENCH_SEED: Long = 0x524F4348455F4245L
internal const val COMPILED_ROOM_SCHEMA_VERSION: Int = 30
private const val FIXTURE_LAYOUT_TAG = "f1"
private const val BASE_EPOCH_SECS = 1_640_995_200L
private const val SPAN_SECS = 134_000_000L
private const val SEED_HLC = "1743465600000-0000-bench"

private val ISO_MILLIS_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).withZone(ZoneOffset.UTC)

private val TAG_SPECS: List<Pair<String, String>> =
    listOf(
        "Essays" to "#4A90D9",
        "Systems" to "#3E8E6E",
        "Audio" to "#B86B2B",
        "Papers" to "#7A5CC7",
        "Cinema" to "#C24B5B",
        "Science" to "#2E86AB",
        "Longform" to "#6B7B8C",
    )

private val TOPIC_WORDS: List<String> =
    listOf(
        "distributed",
        "storage",
        "compaction",
        "podcast",
        "architecture",
        "compiler",
        "indexing",
        "consensus",
        "history",
        "design",
        "cinema",
        "acoustics",
        "typography",
        "algorithms",
        "economics",
        "astronomy",
        "biology",
        "linguistics",
        "geometry",
        "networking",
        "rendering",
        "scheduling",
        "telemetry",
        "cryptography",
    )

private val CREATOR_NAMES: List<String> =
    listOf(
        "Ada Mercer",
        "Linus Kestrel",
        "Nadia Solis",
        "Toby Vance",
        "Maren Halvorsen",
        "Devon Takahashi",
        "Claire Okafor",
        "Samir Patel",
        "Hannah Lind",
        "Owen Delgado",
        "Priya Raman",
        "Felix Kowalski",
        "Elena Novak",
        "Marcus Reid",
        "Sora Watanabe",
        "Iris Lindqvist",
    )

internal data class BenchScale(val entries: Int) {
    val label: String
        get() =
            when (entries) {
                2_000 -> "small"
                25_000 -> "medium"
                110_000 -> "prod"
                250_000 -> "xl"
                else -> entries.toString()
            }

    companion object {
        val SMALL = BenchScale(2_000)
        val MEDIUM = BenchScale(25_000)
        val PROD = BenchScale(110_000)
        val XL = BenchScale(250_000)

        fun parse(raw: String): BenchScale {
            val trimmed = raw.trim().lowercase(Locale.US)
            return when (trimmed) {
                "small" -> SMALL
                "medium" -> MEDIUM
                "prod" -> PROD
                "xl" -> XL
                else -> parseNumericScale(raw, trimmed)
            }
        }

        private fun parseNumericScale(raw: String, trimmed: String): BenchScale {
            val parsed = trimmed.toIntOrNull()
            require(parsed != null && parsed >= 100) {
                "Invalid scale '$raw': expected small, medium, prod, xl, or integer >= 100"
            }
            return BenchScale(parsed)
        }
    }
}

internal class SplitMix64(seed: Long) {
    private var state: ULong = seed.toULong()

    fun nextULong(): ULong {
        state += 0x9e3779b97f4a7c15uL
        var z = state
        z = (z xor (z shr 30)) * 0xbf58476d1ce4e5b9uL
        z = (z xor (z shr 27)) * 0x94d049bb133111ebuL
        return z xor (z shr 31)
    }

    fun nextInt(bound: Int): Int {
        if (bound <= 1) return 0
        return (nextULong() % bound.toULong()).toInt()
    }

    fun nextBps(): Int = (nextULong() % 10_000uL).toInt()
}

internal data class AndroidFixtureHandles(
    val dbFile: File,
    val schemaVersion: Int,
    val scaleEntries: Int,
    val analyzed: Boolean,
    val totalEntries: Int,
    val feedCount: Int,
    val tagCount: Int,
    val consumptionLogCount: Int,
    val rebroadcastCount: Int,
    val simulcastCount: Int,
    val comparisonCount: Int,
    val primaryFeedId: String,
    val primaryTagName: String,
    val sampleHydrateIds: List<String>,
    val rankingItemIds: List<String>,
    val rankingOrderings: List<List<List<String>>>,
)

internal fun cachedAndroidFixtureFile(
    cacheDir: File,
    schemaVersion: Int,
    scale: BenchScale,
    seed: Long,
    analyze: Boolean,
): File {
    val seedHex = seed.toULong().toString(16).padStart(16, '0')
    val analyzeFlag = if (analyze) 1 else 0
    return File(
        cacheDir,
        "android_v${schemaVersion}_${FIXTURE_LAYOUT_TAG}_n${scale.entries}_a${analyzeFlag}_s$seedHex.db",
    )
}

internal fun copySqliteToScratchDir(
    sourceDbFile: File,
    prefix: String,
): Pair<File, File> {
    require(sourceDbFile.isFile) { "Fixture database not found: ${sourceDbFile.path}" }
    val scratchDir = Files.createTempDirectory(prefix).toFile()
    var succeeded = false
    try {
        val scratchDb = File(scratchDir, "bench.db")
        Files.copy(
            sourceDbFile.toPath(),
            scratchDb.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
        scratchDb.setWritable(true, false)
        for (suffix in listOf("-wal", "-shm")) {
            val srcSidecar = File("${sourceDbFile.path}$suffix")
            if (srcSidecar.isFile) {
                val dstSidecar = File("${scratchDb.path}$suffix")
                Files.copy(
                    srcSidecar.toPath(),
                    dstSidecar.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                dstSidecar.setWritable(true, false)
            }
        }
        succeeded = true
        return scratchDir to scratchDb
    } finally {
        if (!succeeded) {
            deleteScratchDirQuietly(scratchDir)
        }
    }
}

internal fun deleteScratchDirQuietly(scratchDir: File) {
    runCatchingIgnoring { scratchDir.deleteRecursively() }
}

internal fun openBenchRocheDatabase(
    dbFile: File,
    scope: CoroutineScope,
): RocheDatabase =
    Room.databaseBuilder<RocheDatabase>(name = dbFile.absolutePath)
        .setDriver(ConfiguredBundledSQLiteDriver())
        .setQueryCoroutineContext(scope.coroutineContext)
        .addCallback(RocheDatabase.schemaCallback())
        .build()

internal fun ensureCachedAndroidFixture(
    cacheDir: File,
    scale: BenchScale,
    seed: Long = DEFAULT_BENCH_SEED,
    analyze: Boolean = false,
    rebuild: Boolean = false,
): File {
    val target =
        cachedAndroidFixtureFile(cacheDir, COMPILED_ROOM_SCHEMA_VERSION, scale, seed, analyze)
    if (!rebuild && target.exists()) {
        return target
    }
    cacheDir.mkdirs()
    val pid = ProcessHandle.current().pid()
    val nonce = System.nanoTime()
    val tmpFile = File(cacheDir, ".tmp_${target.name}_${pid}_$nonce.db")
    cleanupSqliteFiles(tmpFile)
    try {
        initializeEmptyRoomSchemaAndSeedSystem(tmpFile)
        seedAndroidSqliteDirect(tmpFile, scale, seed, analyze)
        moveFixtureIntoPlace(tmpFile, target, rebuild)
    } finally {
        // Always remove temp DB (if unmoved on failure/race) and its SQLite/Room sidecars
        // (`-wal`, `-shm`, `.lck`) so Room 3's exclusive lock file never leaks in cacheDir.
        cleanupSqliteFiles(tmpFile)
    }
    return target
}

private fun moveFixtureIntoPlace(tmpFile: File, target: File, rebuild: Boolean) {
    if (target.exists() && !rebuild) {
        cleanupSqliteFiles(tmpFile)
        return
    }
    // Remove any stale sidecars (`-wal`, `-shm`, `.lck`) before atomically replacing `target`,
    // without unlinking `target` first so concurrent readers never observe a missing cache file.
    cleanupSqliteSidecars(target)
    try {
        Files.move(
            tmpFile.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (_: IOException) {
        if (rebuild || !target.exists()) {
            Files.move(tmpFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } else {
            cleanupSqliteFiles(tmpFile)
        }
    }
}

private fun cleanupSqliteSidecars(dbFile: File) {
    File("${dbFile.path}-wal").delete()
    File("${dbFile.path}-shm").delete()
    File("${dbFile.path}.lck").delete()
}

private fun cleanupSqliteFiles(dbFile: File) {
    dbFile.delete()
    cleanupSqliteSidecars(dbFile)
}

private fun initializeEmptyRoomSchemaAndSeedSystem(dbFile: File) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val db = openBenchRocheDatabase(dbFile, scope)
    try {
        runBlocking { CatalogStore(db).ensureSystemSeeded() }
    } finally {
        runBlocking { scope.coroutineContext[Job]?.cancelAndJoin() }
        db.close()
    }
}

private data class SeedFeedSpec(
    val id: String,
    val sourceType: String,
    val entryKind: String,
    val showInInbox: Int,
    val title: String,
    val url: String,
)

private data class FeedBucketIndex(
    val podFeeds: List<Int>,
    val rssFeeds: List<Int>,
    val ytFeeds: List<Int>,
    val arxivFeeds: List<Int>,
)

private class MergeHistory {
    var lastLivePod: String? = null
    var lastLiveArt: String? = null
    var lastLiveVid: String? = null

    fun resolveMergeTarget(idx: Int, kind: String, rng: SplitMix64): String? {
        if (idx <= 16 || rng.nextBps() >= 380) return null
        return when (kind) {
            "podcast_episode" -> lastLivePod
            "article" -> lastLiveArt
            "video" -> lastLiveVid
            else -> null
        }
    }

    fun recordLive(kind: String, id: String) {
        when (kind) {
            "podcast_episode" -> lastLivePod = id
            "article" -> lastLiveArt = id
            "video" -> lastLiveVid = id
        }
    }
}

private data class SeedFeedItemSpec(
    val id: String,
    val feedIdx: Int,
    val kind: String,
    val contentType: String,
    val title: String,
    val creatorsJson: String,
    val url: String,
    val urlMatchKey: String,
    val publishedAt: String,
    val createdAt: String,
    val summary: String,
    val mergedIntoId: String?,
    val inboxState: String,
    val progress: Double,
    val interactionUpdatedAt: String?,
    val hasRichHtml: Boolean,
    val durationSecs: Int?,
)

private data class SeedCatalogItemSpec(
    val id: String,
    val kind: String,
    val title: String,
    val creatorsJson: String,
    val releaseYear: Int,
    val createdAt: String,
    val summary: String,
)

private fun formatUtcIso(secs: Long): String = ISO_MILLIS_FMT.format(Instant.ofEpochSecond(secs))

private fun makeSummary(rng: SplitMix64, idx: Int, label: String): String {
    val w1 = TOPIC_WORDS[rng.nextInt(TOPIC_WORDS.size)]
    val w2 = TOPIC_WORDS[rng.nextInt(TOPIC_WORDS.size)]
    val w3 = TOPIC_WORDS[rng.nextInt(TOPIC_WORDS.size)]
    val padded = idx.toString().padStart(6, '0')
    return "Synthetic $label #$padded examining $w1, $w2, and $w3 across realistic " +
        "production-scale workloads. Includes empirical benchmarks, archival notes, " +
        "cross-referenced citations, and reproducible indexing metrics for Roche."
}

private fun makeRichHtmlAndText(
    idx: Int,
    title: String,
    w1: String,
    w2: String,
): Pair<String, String> {
    val para =
        "In section $idx, we study how $w1 interacts with $w2 under realistic SQLite " +
            "WAL concurrency, examining B-tree page locality, index selectivity, and steady-state " +
            "latency distributions across tens of thousands of entries."
    val html =
        buildString(3_000) {
            append("<article><h1>").append(title).append("</h1>")
            for (section in 0..<8) {
                append("<p>").append(para).append(" Revision pass ").append(section)
                append(
                    " confirms deterministic query plans, zero transient temp sorts, and bounded " +
                        "memory footprint during paginated inbox rendering.</p>"
                )
            }
            append("</article>")
        }
    val plain =
        buildString(2_400) {
            append(title)
            for (section in 0..<8) {
                append(' ').append(para).append(" Revision pass ").append(section)
            }
        }
    return html to plain
}

private fun chooseFeedType(idx: Int, rng: SplitMix64): Pair<String, String> =
    when (idx) {
        0 -> "podcast" to "podcast"
        1 -> "rss" to "publication"
        2 -> "youtube" to "channel"
        3 -> "arxiv" to "collection"
        else -> chooseRandomFeedType(rng)
    }

private fun chooseRandomFeedType(rng: SplitMix64): Pair<String, String> {
    val bucket = rng.nextBps()
    return when {
        bucket < 7_200 -> "podcast" to "podcast"
        bucket < 8_800 -> "rss" to "publication"
        bucket < 9_800 -> "youtube" to "channel"
        else -> "arxiv" to "collection"
    }
}

private fun buildFeeds(scale: BenchScale, rng: SplitMix64): List<SeedFeedSpec> {
    val feedCount = (scale.entries / 260).coerceAtLeast(20)
    val hiddenTarget = (feedCount * 33 / 1000).coerceAtLeast(1)
    var hiddenAssigned = 0
    val out = ArrayList<SeedFeedSpec>(feedCount)
    for (idx in 0..<feedCount) {
        val (sourceType, entryKind) = chooseFeedType(idx, rng)
        val hideFeed = idx >= 4 && sourceType == "podcast" && hiddenAssigned < hiddenTarget
        val showInInbox =
            if (hideFeed) {
                hiddenAssigned += 1
                0
            } else {
                1
            }
        val padded = idx.toString().padStart(4, '0')
        val word = TOPIC_WORDS[idx % TOPIC_WORDS.size]
        out.add(
            SeedFeedSpec(
                id = "bench-feed-$padded",
                sourceType = sourceType,
                entryKind = entryKind,
                showInInbox = showInInbox,
                title = "Synthetic $word Feed $padded",
                url = "https://bench.invalid/feeds/$padded.xml",
            )
        )
    }
    return out
}

private fun chooseFeedItemKindAndFeed(
    idx: Int,
    buckets: FeedBucketIndex,
    rng: SplitMix64,
): Triple<String, String, Int> {
    val kindBps = rng.nextBps()
    return when {
        idx < 2 -> Triple("paper", "paper", buckets.arxivFeeds[idx % buckets.arxivFeeds.size])
        kindBps < 8_280 ->
            Triple("podcast_episode", "audio", pickPodcastFeed(buckets.podFeeds, rng))
        kindBps < 9_180 ->
            Triple("video", "video", buckets.ytFeeds[rng.nextInt(buckets.ytFeeds.size)])
        kindBps < 9_980 ->
            Triple("article", "article", buckets.rssFeeds[rng.nextInt(buckets.rssFeeds.size)])
        else -> Triple("paper", "paper", buckets.arxivFeeds[rng.nextInt(buckets.arxivFeeds.size)])
    }
}

private fun pickPodcastFeed(podFeeds: List<Int>, rng: SplitMix64): Int =
    if (rng.nextBps() < 800) {
        podFeeds[0]
    } else {
        podFeeds[rng.nextInt(podFeeds.size)]
    }

private fun shouldAssignInProgress(
    idx: Int,
    isLiveUnread: Boolean,
    assigned: Int,
    target: Int,
): Boolean = isLiveUnread && assigned < target && (idx % 17 == 0 || idx < target * 2)

private fun buildFeedItems(
    count: Int,
    feeds: List<SeedFeedSpec>,
    rng: SplitMix64,
): List<SeedFeedItemSpec> {
    val buckets =
        FeedBucketIndex(
            podFeeds = feeds.indices.filter { feeds[it].sourceType == "podcast" },
            rssFeeds = feeds.indices.filter { feeds[it].sourceType == "rss" },
            ytFeeds = feeds.indices.filter { feeds[it].sourceType == "youtube" },
            arxivFeeds = feeds.indices.filter { feeds[it].sourceType == "arxiv" },
        )
    val inProgressTarget = (count * 7 / 10_000).coerceAtLeast(6)
    var inProgressAssigned = 0
    val mergeHistory = MergeHistory()

    val out = ArrayList<SeedFeedItemSpec>(count)
    for (idx in 0..<count) {
        val (kind, contentType, feedIdx) = chooseFeedItemKindAndFeed(idx, buckets, rng)
        val padded = idx.toString().padStart(6, '0')
        val id = "bench-fi-$padded"
        val tsSecs = BASE_EPOCH_SECS + rng.nextInt(SPAN_SECS.toInt()).toLong()
        val mergedIntoId = mergeHistory.resolveMergeTarget(idx, kind, rng)
        if (mergedIntoId == null) {
            mergeHistory.recordLive(kind, id)
        }
        val isUnread = idx % 2 == 0
        val isLiveUnread = mergedIntoId == null && isUnread
        val isProgress =
            shouldAssignInProgress(idx, isLiveUnread, inProgressAssigned, inProgressTarget)
        val progress =
            if (isProgress) {
                inProgressAssigned += 1
                0.08 + (rng.nextBps() % 82).toDouble() / 100.0
            } else {
                0.0
            }
        val creator = CREATOR_NAMES[rng.nextInt(CREATOR_NAMES.size)]
        val w1 = TOPIC_WORDS[rng.nextInt(TOPIC_WORDS.size)]
        val w2 = TOPIC_WORDS[rng.nextInt(TOPIC_WORDS.size)]
        out.add(
            SeedFeedItemSpec(
                id = id,
                feedIdx = feedIdx,
                kind = kind,
                contentType = contentType,
                title = "Episode $padded: $w1 and $w2",
                creatorsJson = """["$creator"]""",
                url = "https://bench.invalid/items/$padded",
                urlMatchKey = "bench.invalid/items/$padded",
                publishedAt = formatUtcIso(tsSecs),
                createdAt = formatUtcIso(tsSecs + 60L),
                summary = makeSummary(rng, idx, kind),
                mergedIntoId = mergedIntoId,
                inboxState = if (isUnread) "unread" else "dismissed",
                progress = progress,
                interactionUpdatedAt = if (isProgress) formatUtcIso(tsSecs + 3_600L) else null,
                hasRichHtml =
                    kind == "article" ||
                        kind == "paper" ||
                        kind == "podcast_episode" && idx % 5 == 0,
                durationSecs = durationForKind(kind, rng),
            )
        )
    }
    return out
}

private fun durationForKind(kind: String, rng: SplitMix64): Int? =
    when (kind) {
        "podcast_episode" -> 1_200 + rng.nextBps() % 3_600
        "video" -> 300 + rng.nextBps() % 2_400
        else -> null
    }

private fun buildCatalogItems(count: Int, rng: SplitMix64): List<SeedCatalogItemSpec> {
    val out = ArrayList<SeedCatalogItemSpec>(count)
    for (idx in 0..<count) {
        val bucket = rng.nextBps()
        val kind =
            when {
                bucket < 4_800 -> "song"
                bucket < 6_800 -> "album"
                bucket < 7_800 -> "artist"
                bucket < 8_800 -> "movie"
                bucket < 9_400 -> "tv"
                else -> "book"
            }
        val creator = CREATOR_NAMES[rng.nextInt(CREATOR_NAMES.size)]
        val w1 = TOPIC_WORDS[rng.nextInt(TOPIC_WORDS.size)]
        val w2 = TOPIC_WORDS[rng.nextInt(TOPIC_WORDS.size)]
        val year = 1965 + rng.nextBps() % 61
        val tsSecs = BASE_EPOCH_SECS + rng.nextInt(SPAN_SECS.toInt()).toLong()
        val padded = idx.toString().padStart(6, '0')
        out.add(
            SeedCatalogItemSpec(
                id = "bench-cat-$padded",
                kind = kind,
                title = "Catalog $w1 $w2 #$padded",
                creatorsJson = """["$creator"]""",
                releaseYear = year,
                createdAt = formatUtcIso(tsSecs),
                summary = makeSummary(rng, idx, kind),
            )
        )
    }
    return out
}

private fun seedAndroidSqliteDirect(
    dbFile: File,
    scale: BenchScale,
    seed: Long,
    analyze: Boolean,
) {
    val rng = SplitMix64(seed)
    val totalN = scale.entries
    val feedItemCount = totalN * 56 / 100
    val catalogCount = (totalN - feedItemCount).coerceAtLeast(0)

    val feeds = buildFeeds(scale, rng)
    val feedItems = buildFeedItems(feedItemCount, feeds, rng)
    val catalogItems = buildCatalogItems(catalogCount, rng)

    BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
        conn.execSQL("PRAGMA foreign_keys = ON")
        conn.execSQL("PRAGMA synchronous = OFF")
        conn.execSQL("PRAGMA temp_store = MEMORY")
        conn.execSQL("PRAGMA cache_size = -32768")

        val savedTriggers = loadBulkBypassTriggers(conn)
        var committed = false
        conn.execSQL("BEGIN IMMEDIATE")
        try {
            for ((name, _) in savedTriggers) {
                conn.execSQL("DROP TRIGGER IF EXISTS `$name`")
            }

            insertAndroidFeedsAndTags(conn, feeds)
            insertAndroidFeedItems(conn, feeds, feedItems)
            insertAndroidCatalogItems(conn, catalogItems)
            insertAndroidTagAndSystemMemberships(conn, feedItems, catalogItems)
            insertAndroidConsumptionLogs(conn, totalN, feedItems, catalogItems, rng)
            insertAndroidLinks(conn, totalN, feeds, feedItems, rng)
            insertAndroidComparisons(conn, totalN, catalogItems, rng)

            for ((_, sql) in savedTriggers) {
                conn.execSQL(sql)
            }
            conn.execSQL("INSERT INTO `entries_fts`(`entries_fts`) VALUES('rebuild')")
            conn.execSQL("INSERT INTO `entry_content_fts`(`entry_content_fts`) VALUES('rebuild')")
            conn.execSQL("UPDATE `table_revisions` SET `revision` = `revision` + 1")
            conn.execSQL("COMMIT")
            committed = true
        } finally {
            if (!committed) {
                runCatchingIgnoring { conn.execSQL("ROLLBACK") }
            }
        }

        verifyForeignKeysAndFinalize(conn, analyze)
    }
}

private fun loadBulkBypassTriggers(conn: SQLiteConnection): List<Pair<String, String>> {
    val saved = ArrayList<Pair<String, String>>()
    conn
        .prepare(
            "SELECT name, sql FROM sqlite_master WHERE type = 'trigger' " +
                "AND sql IS NOT NULL AND (name LIKE 'room_fts_%' OR name LIKE 'tr_rev_%')"
        )
        .use { stmt ->
            while (stmt.step()) {
                saved.add(stmt.getText(0) to stmt.getText(1))
            }
        }
    return saved
}

private fun verifyForeignKeysAndFinalize(conn: SQLiteConnection, analyze: Boolean) {
    val fkViolations = ArrayList<String>()
    conn.prepare("PRAGMA foreign_key_check").use { stmt ->
        while (stmt.step()) {
            fkViolations.add("${stmt.getText(0)}:${stmt.getText(2)}")
        }
    }
    check(fkViolations.isEmpty()) {
        "Synthetic Android fixture failed foreign_key_check: ${fkViolations.take(5)}"
    }
    if (analyze) {
        conn.execSQL("ANALYZE")
    }
    conn.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
    conn.execSQL("PRAGMA journal_mode = DELETE")
}

private fun insertAndroidFeedsAndTags(conn: SQLiteConnection, feeds: List<SeedFeedSpec>) {
    val created = formatUtcIso(BASE_EPOCH_SECS)
    val entryStmt =
        conn.prepare(
            "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `publishedAt`, " +
                "`releaseYear`, `thumbnailUrl`, `mergedIntoId`, `createdAt`, `updatedAt`, `hlc`, " +
                "`isLocalDirty`, `urlMatchKey`, `hasDiscussions`, `summary`, `metadataJson`) " +
                "VALUES (?, ?, ?, '[]', NULL, NULL, NULL, NULL, NULL, ?, ?, ?, 0, NULL, 0, ?, '{}')"
        )
    val specStmt =
        conn.prepare(
            "INSERT INTO `collection_specs` (`collectionId`, `slug`, `role`, `ruleJson`, `color`) " +
                "VALUES (?, ?, ?, NULL, ?)"
        )
    val sourceStmt =
        conn.prepare(
            "INSERT INTO `feed_sources` (`collectionId`, `feedUrl`, `siteUrl`, `sourceType`, " +
                "`feedTitle`, `language`, `pollInterval`, `isActive`, `lastPolledAt`, " +
                "`lastPolledBy`, `lastError`, `lastErrorBy`, `consecutiveFailures`, " +
                "`autoDownloadEpisodes`, `customPlaybackSpeed`, `skipIntroSecs`, `skipEndingSecs`, " +
                "`skipSilence`, `newEpisodesAction`, `includeFilter`, `excludeFilter`, " +
                "`minDurationSecs`, `hlc`, `isLocalDirty`, `includeShorts`, `fetchFullContent`, " +
                "`showInInbox`, `volumeBoost`) " +
                "VALUES (?, ?, NULL, ?, ?, NULL, 30, 1, NULL, NULL, NULL, NULL, 0, 0, NULL, 0, 0, " +
                "NULL, 'inbox', '', '', NULL, ?, 0, 0, 0, ?, NULL)"
        )
    val identStmt =
        conn.prepare(
            "INSERT OR IGNORE INTO `entry_identifiers` (`scheme`, `value`, `entryId`) VALUES (?, ?, ?)"
        )

    try {
        for (feed in feeds) {
            entryStmt.bindText(1, feed.id)
            entryStmt.bindText(2, feed.entryKind)
            entryStmt.bindText(3, feed.title)
            entryStmt.bindText(4, created)
            entryStmt.bindText(5, created)
            entryStmt.bindText(6, SEED_HLC)
            entryStmt.bindText(7, "Synthetic subscription feed for ${feed.title}")
            stepAndReset(entryStmt)

            specStmt.bindText(1, feed.id)
            specStmt.bindNull(2)
            specStmt.bindText(3, "feed")
            specStmt.bindNull(4)
            stepAndReset(specStmt)

            sourceStmt.bindText(1, feed.id)
            sourceStmt.bindText(2, feed.url)
            sourceStmt.bindText(3, feed.sourceType)
            sourceStmt.bindText(4, feed.title)
            sourceStmt.bindText(5, SEED_HLC)
            sourceStmt.bindInt(6, feed.showInInbox)
            stepAndReset(sourceStmt)

            identStmt.bindText(1, "feed_url")
            identStmt.bindText(2, feed.url)
            identStmt.bindText(3, feed.id)
            stepAndReset(identStmt)
        }

        for ((idx, spec) in TAG_SPECS.withIndex()) {
            val (name, color) = spec
            val id = "bench-tag-$idx"
            val lower = name.lowercase(Locale.US)
            entryStmt.bindText(1, id)
            entryStmt.bindText(2, "collection")
            entryStmt.bindText(3, name)
            entryStmt.bindText(4, created)
            entryStmt.bindText(5, created)
            entryStmt.bindText(6, SEED_HLC)
            entryStmt.bindNull(7)
            stepAndReset(entryStmt)

            specStmt.bindText(1, id)
            specStmt.bindText(2, "tag:$lower")
            specStmt.bindText(3, "tag")
            specStmt.bindText(4, color)
            stepAndReset(specStmt)

            identStmt.bindText(1, "tag")
            identStmt.bindText(2, lower)
            identStmt.bindText(3, id)
            stepAndReset(identStmt)
        }
    } finally {
        entryStmt.close()
        specStmt.close()
        sourceStmt.close()
        identStmt.close()
    }
}

private fun insertAndroidFeedItems(
    conn: SQLiteConnection,
    feeds: List<SeedFeedSpec>,
    items: List<SeedFeedItemSpec>,
) {
    val entryStmt =
        conn.prepare(
            "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `publishedAt`, " +
                "`releaseYear`, `thumbnailUrl`, `mergedIntoId`, `createdAt`, `updatedAt`, `hlc`, " +
                "`isLocalDirty`, `urlMatchKey`, `hasDiscussions`, `summary`, `metadataJson`) " +
                "VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, ?, ?, ?, ?, 0, ?, 0, ?, '{}')"
        )
    val stateStmt =
        conn.prepare(
            "INSERT INTO `entry_state` (`entryId`, `inboxState`, `readAt`, `progress`, " +
                "`interactionUpdatedAt`, `updatedAt`, `isCachedOffline`, `hlc`, `isLocalDirty`, " +
                "`sortTs`) VALUES (?, ?, NULL, ?, ?, ?, 0, ?, 0, ?)"
        )
    val contentStmt =
        conn.prepare(
            "INSERT INTO `entry_content` (`entryId`, `contentType`, `audioUrl`, `videoUrl`, " +
                "`duration`, `thumbnailMediaId`, `fallbackFeedTitle`, `contentText`, `contentHtml`) " +
                "VALUES (?, ?, ?, ?, ?, NULL, NULL, ?, ?)"
        )
    val memberStmt =
        conn.prepare(
            "INSERT INTO `collection_entries` (`collectionId`, `entryId`, `position`, `addedAt`, " +
                "`hlc`, `isLocalDirty`) VALUES (?, ?, NULL, ?, ?, 0)"
        )

    try {
        for ((idx, item) in items.withIndex()) {
            entryStmt.bindText(1, item.id)
            entryStmt.bindText(2, item.kind)
            entryStmt.bindText(3, item.title)
            entryStmt.bindText(4, item.creatorsJson)
            entryStmt.bindText(5, item.url)
            entryStmt.bindText(6, item.publishedAt)
            bindNullableText(entryStmt, 7, item.mergedIntoId)
            entryStmt.bindText(8, item.createdAt)
            entryStmt.bindText(9, item.createdAt)
            entryStmt.bindText(10, SEED_HLC)
            entryStmt.bindText(11, item.urlMatchKey)
            entryStmt.bindText(12, item.summary)
            stepAndReset(entryStmt)

            stateStmt.bindText(1, item.id)
            stateStmt.bindText(2, item.inboxState)
            stateStmt.bindDouble(3, item.progress)
            bindNullableText(stateStmt, 4, item.interactionUpdatedAt)
            stateStmt.bindText(5, item.createdAt)
            stateStmt.bindText(6, SEED_HLC)
            stateStmt.bindText(7, item.publishedAt)
            stepAndReset(stateStmt)

            val audioUrl =
                if (item.kind == "podcast_episode") {
                    "https://cdn.bench.invalid/media/${item.id}.mp3"
                } else {
                    null
                }
            val videoUrl =
                if (item.kind == "video") "https://cdn.bench.invalid/media/${item.id}.mp4" else null
            val durationStr = item.durationSecs?.toString()
            val (html, plain) =
                if (item.hasRichHtml) {
                    val w1 = TOPIC_WORDS[idx % TOPIC_WORDS.size]
                    val w2 = TOPIC_WORDS[(idx + 5) % TOPIC_WORDS.size]
                    makeRichHtmlAndText(idx, item.title, w1, w2)
                } else {
                    null to null
                }

            contentStmt.bindText(1, item.id)
            contentStmt.bindText(2, item.contentType)
            bindNullableText(contentStmt, 3, audioUrl)
            bindNullableText(contentStmt, 4, videoUrl)
            bindNullableText(contentStmt, 5, durationStr)
            bindNullableText(contentStmt, 6, plain)
            bindNullableText(contentStmt, 7, html)
            stepAndReset(contentStmt)

            memberStmt.bindText(1, feeds[item.feedIdx].id)
            memberStmt.bindText(2, item.id)
            memberStmt.bindText(3, item.createdAt)
            memberStmt.bindText(4, SEED_HLC)
            stepAndReset(memberStmt)
        }
    } finally {
        entryStmt.close()
        stateStmt.close()
        contentStmt.close()
        memberStmt.close()
    }
}

private fun insertAndroidCatalogItems(conn: SQLiteConnection, items: List<SeedCatalogItemSpec>) {
    val stmt =
        conn.prepare(
            "INSERT INTO `entries` (`id`, `kind`, `title`, `creatorsJson`, `url`, `publishedAt`, " +
                "`releaseYear`, `thumbnailUrl`, `mergedIntoId`, `createdAt`, `updatedAt`, `hlc`, " +
                "`isLocalDirty`, `urlMatchKey`, `hasDiscussions`, `summary`, `metadataJson`) " +
                "VALUES (?, ?, ?, ?, NULL, NULL, ?, NULL, NULL, ?, ?, ?, 0, NULL, 0, ?, '{}')"
        )
    try {
        for (item in items) {
            stmt.bindText(1, item.id)
            stmt.bindText(2, item.kind)
            stmt.bindText(3, item.title)
            stmt.bindText(4, item.creatorsJson)
            stmt.bindInt(5, item.releaseYear)
            stmt.bindText(6, item.createdAt)
            stmt.bindText(7, item.createdAt)
            stmt.bindText(8, SEED_HLC)
            stmt.bindText(9, item.summary)
            stepAndReset(stmt)
        }
    } finally {
        stmt.close()
    }
}

private fun insertAndroidTagAndSystemMemberships(
    conn: SQLiteConnection,
    feedItems: List<SeedFeedItemSpec>,
    catalogItems: List<SeedCatalogItemSpec>,
) {
    val liveUnread = feedItems.filter { it.mergedIntoId == null && it.inboxState == "unread" }
    if (liveUnread.isEmpty()) return

    val stmt =
        conn.prepare(
            "INSERT OR IGNORE INTO `collection_entries` " +
                "(`collectionId`, `entryId`, `position`, `addedAt`, `hlc`, `isLocalDirty`) " +
                "VALUES (?, ?, ?, ?, ?, 0)"
        )
    try {
        val totalN = feedItems.size + catalogItems.size
        val tagAssignTarget = (totalN * 7 / 10_000).coerceAtLeast(28).coerceAtMost(liveUnread.size)
        val step = (liveUnread.size / tagAssignTarget.coerceAtLeast(1)).coerceAtLeast(1)
        for (idx in 0..<tagAssignTarget) {
            val item = liveUnread[idx * step % liveUnread.size]
            val tagIdx = if (idx % 3 == 0) 0 else idx % TAG_SPECS.size
            bindCollectionMember(stmt, "bench-tag-$tagIdx", item.id, null, item.createdAt)
        }
        for (item in liveUnread.take(16)) {
            bindCollectionMember(stmt, STARRED_COLLECTION_ID, item.id, null, item.createdAt)
        }
        var queuePos = 1.0
        for (item in liveUnread.asSequence().filter { it.kind == "podcast_episode" }.take(12)) {
            bindCollectionMember(stmt, UP_NEXT_COLLECTION_ID, item.id, queuePos, item.createdAt)
            queuePos += 1.0
        }
        var wtrAdded = 0
        for (item in catalogItems.asSequence().filter { it.kind == "book" }.take(20)) {
            bindCollectionMember(stmt, WANT_TO_READ_COLLECTION_ID, item.id, null, item.createdAt)
            wtrAdded += 1
        }
        if (wtrAdded < 10) {
            for (item in liveUnread.asSequence().filter { it.kind == "article" }.take(10)) {
                bindCollectionMember(
                    stmt,
                    WANT_TO_READ_COLLECTION_ID,
                    item.id,
                    null,
                    item.createdAt,
                )
            }
        }
    } finally {
        stmt.close()
    }
}

private fun bindCollectionMember(
    stmt: SQLiteStatement,
    collectionId: String,
    entryId: String,
    position: Double?,
    addedAt: String,
) {
    stmt.bindText(1, collectionId)
    stmt.bindText(2, entryId)
    if (position == null) stmt.bindNull(3) else stmt.bindDouble(3, position)
    stmt.bindText(4, addedAt)
    stmt.bindText(5, SEED_HLC)
    stepAndReset(stmt)
}

private fun isStartableCatalogKind(kind: String): Boolean =
    kind == "book" || kind == "movie" || kind == "album"

private fun isDismissedLiveFeedItem(item: SeedFeedItemSpec): Boolean =
    item.mergedIntoId == null && item.inboxState == "dismissed"

private fun insertAndroidConsumptionLogs(
    conn: SQLiteConnection,
    totalN: Int,
    feedItems: List<SeedFeedItemSpec>,
    catalogItems: List<SeedCatalogItemSpec>,
    rng: SplitMix64,
) {
    val targetLogs = totalN * 108 / 100
    var logSeq = 0
    val stmt =
        conn.prepare(
            "INSERT INTO `consumption_log` (`id`, `entryId`, `ts`, `status`, `notes`, `createdAt`, " +
                "`hlc`, `isLocalDirty`) VALUES (?, ?, ?, ?, NULL, ?, ?, 0)"
        )
    try {
        for (item in feedItems) {
            if (isDismissedLiveFeedItem(item) && rng.nextBps() < 4_800 && logSeq < targetLogs) {
                insertSingleLog(stmt, logSeq, item.id, item.createdAt, "consumed")
                logSeq += 1
            }
        }
        if (catalogItems.isNotEmpty()) {
            while (logSeq < targetLogs) {
                val item = catalogItems[rng.nextInt(catalogItems.size)]
                val status =
                    if (isStartableCatalogKind(item.kind) && rng.nextBps() < 40) {
                        "started"
                    } else {
                        "consumed"
                    }
                val ts = formatUtcIso(BASE_EPOCH_SECS + rng.nextInt(SPAN_SECS.toInt()).toLong())
                insertSingleLog(stmt, logSeq, item.id, ts, status)
                logSeq += 1
            }
        }
    } finally {
        stmt.close()
    }
}

private fun insertSingleLog(
    stmt: SQLiteStatement,
    seq: Int,
    entryId: String,
    ts: String,
    status: String,
) {
    stmt.bindText(1, "bench-log-${seq.toString().padStart(7, '0')}")
    stmt.bindText(2, entryId)
    stmt.bindText(3, ts)
    stmt.bindText(4, status)
    stmt.bindText(5, ts)
    stmt.bindText(6, SEED_HLC)
    stepAndReset(stmt)
}

private fun insertAndroidLinks(
    conn: SQLiteConnection,
    totalN: Int,
    feeds: List<SeedFeedSpec>,
    feedItems: List<SeedFeedItemSpec>,
    rng: SplitMix64,
) {
    val podsByFeed = Array(feeds.size) { ArrayList<SeedFeedItemSpec>() }
    val liveVideos = ArrayList<SeedFeedItemSpec>()
    val hiddenPods = ArrayList<SeedFeedItemSpec>()
    val visiblePods = ArrayList<SeedFeedItemSpec>()

    for (item in feedItems) {
        if (item.mergedIntoId != null) continue
        if (item.kind == "podcast_episode") {
            podsByFeed[item.feedIdx].add(item)
            if (feeds[item.feedIdx].showInInbox == 1) {
                visiblePods.add(item)
            } else {
                hiddenPods.add(item)
            }
        } else if (item.kind == "video") {
            liveVideos.add(item)
        }
    }

    val usedRebEntries = insertAndroidRebroadcastLinks(conn, totalN, podsByFeed, rng)
    insertAndroidRebroadcastCues(conn, totalN, visiblePods, usedRebEntries, rng)
    insertAndroidSimulcastLinks(conn, totalN, liveVideos, hiddenPods, visiblePods)
}

private fun insertAndroidRebroadcastLinks(
    conn: SQLiteConnection,
    totalN: Int,
    podsByFeed: Array<ArrayList<SeedFeedItemSpec>>,
    rng: SplitMix64,
): Set<String> {
    val rebTarget = totalN * 29 / 1_000
    var rebInserted = 0
    val used = HashSet<String>()
    val stmt =
        conn.prepare(
            "INSERT OR IGNORE INTO `rebroadcast_links` " +
                "(`original_entry_id`, `rebroadcast_entry_id`, `status`, `origin`, `confidence`, " +
                "`match_tier`, `reasons_json`, `has_updates`, `update_reasons_json`, `created_at`, " +
                "`updated_at`, `hlc`, `is_local_dirty`) " +
                "VALUES (?, ?, 'linked', 'auto_match', 0.92, 'title_and_structure', '[]', ?, '[]', " +
                "?, ?, ?, 0)"
        )
    try {
        for (eps in podsByFeed) {
            if (rebInserted >= rebTarget) break
            if (eps.size >= 2) {
                eps.sortWith(compareBy(SeedFeedItemSpec::publishedAt, SeedFeedItemSpec::id))
                var idx = 0
                while (idx + 1 < eps.size && rebInserted < rebTarget) {
                    val orig = eps[idx]
                    val reb = eps[idx + 1]
                    stmt.bindText(1, orig.id)
                    stmt.bindText(2, reb.id)
                    stmt.bindInt(3, if (rng.nextBps() < 700) 1 else 0)
                    stmt.bindText(4, reb.createdAt)
                    stmt.bindText(5, reb.createdAt)
                    stmt.bindText(6, SEED_HLC)
                    stepAndReset(stmt)
                    used.add(orig.id)
                    used.add(reb.id)
                    rebInserted += 1
                    idx += 7
                }
            }
        }
    } finally {
        stmt.close()
    }
    return used
}

private fun insertAndroidRebroadcastCues(
    conn: SQLiteConnection,
    totalN: Int,
    visiblePods: List<SeedFeedItemSpec>,
    usedRebEntries: Set<String>,
    rng: SplitMix64,
) {
    val cueTarget = (totalN * 4 / 1_000).coerceAtLeast(4)
    var cueInserted = 0
    val stmt =
        conn.prepare(
            "INSERT OR IGNORE INTO `rebroadcast_cues` " +
                "(`entry_id`, `status`, `cues_json`, `has_updates`, `update_reasons_json`, " +
                "`original_air_hint`, `created_at`, `updated_at`, `hlc`, `is_local_dirty`) " +
                "VALUES (?, 'detected', '[\"classic_replay\"]', ?, '[]', NULL, ?, ?, ?, 0)"
        )
    try {
        for (ep in visiblePods) {
            if (cueInserted >= cueTarget) break
            if (ep.id !in usedRebEntries) {
                stmt.bindText(1, ep.id)
                stmt.bindInt(2, if (rng.nextBps() < 2_500) 1 else 0)
                stmt.bindText(3, ep.createdAt)
                stmt.bindText(4, ep.createdAt)
                stmt.bindText(5, SEED_HLC)
                stepAndReset(stmt)
                cueInserted += 1
            }
        }
    } finally {
        stmt.close()
    }
}

private fun insertAndroidSimulcastLinks(
    conn: SQLiteConnection,
    totalN: Int,
    liveVideos: List<SeedFeedItemSpec>,
    hiddenPods: List<SeedFeedItemSpec>,
    visiblePods: List<SeedFeedItemSpec>,
) {
    val simTarget = (totalN / 1_000).coerceAtLeast(6).coerceAtMost(liveVideos.size)
    val stmt =
        conn.prepare(
            "INSERT OR IGNORE INTO `entry_links` " +
                "(`entry_a_id`, `entry_b_id`, `status`, `origin`, `confidence`, `created_at`, " +
                "`updated_at`, `hlc`, `is_local_dirty`) " +
                "VALUES (?, ?, 'linked', 'auto_match', 0.95, ?, ?, ?, 0)"
        )
    try {
        for (idx in 0..<simTarget) {
            val vid = liveVideos[idx]
            val pod = selectSimulcastPod(idx, simTarget, hiddenPods, visiblePods)
            if (pod != null && pod.id != vid.id) {
                val (a, b) = if (pod.id < vid.id) pod.id to vid.id else vid.id to pod.id
                stmt.bindText(1, a)
                stmt.bindText(2, b)
                stmt.bindText(3, vid.createdAt)
                stmt.bindText(4, vid.createdAt)
                stmt.bindText(5, SEED_HLC)
                stepAndReset(stmt)
            }
        }
    } finally {
        stmt.close()
    }
}

private fun selectSimulcastPod(
    idx: Int,
    simTarget: Int,
    hiddenPods: List<SeedFeedItemSpec>,
    visiblePods: List<SeedFeedItemSpec>,
): SeedFeedItemSpec? =
    when {
        idx < hiddenPods.size.coerceAtMost(simTarget / 3 + 1) -> hiddenPods[idx]
        visiblePods.isNotEmpty() -> visiblePods[idx * 13 % visiblePods.size]
        else -> null
    }

private fun insertAndroidComparisons(
    conn: SQLiteConnection,
    totalN: Int,
    catalogItems: List<SeedCatalogItemSpec>,
    rng: SplitMix64,
) {
    val compTarget = (totalN * 125 / 10_000).coerceAtLeast(25)
    val rankable = catalogItems.filter { isStartableCatalogKind(it.kind) }.map { it.id }
    if (rankable.size < 8) return

    val numComponents = 6
    val itemsPerComp = (rankable.size / numComponents).coerceIn(6, 80)
    val stmt =
        conn.prepare(
            "INSERT INTO `comparisons` (`id`, `ts`, `scopeCollectionId`, `orderingJson`, " +
                "`createdAt`, `hlc`, `isLocalDirty`) VALUES (?, ?, NULL, ?, ?, ?, 0)"
        )
    try {
        for (idx in 0..<compTarget) {
            val base = idx % numComponents * itemsPerComp
            if (base + 2 <= rankable.size) {
                val compLen = (rankable.size - base).coerceAtMost(itemsPerComp)
                val chosen = pickComparisonIndices(compLen, rng)
                val orderingJson = formatComparisonOrderingJson(rankable, base, chosen, rng)
                val ts = formatUtcIso(BASE_EPOCH_SECS + idx.toLong() * 900L)
                stmt.bindText(1, "bench-cmp-${idx.toString().padStart(6, '0')}")
                stmt.bindText(2, ts)
                stmt.bindText(3, orderingJson)
                stmt.bindText(4, ts)
                stmt.bindText(5, SEED_HLC)
                stepAndReset(stmt)
            }
        }
    } finally {
        stmt.close()
    }
}

private fun pickComparisonIndices(compLen: Int, rng: SplitMix64): List<Int> {
    val k = 2 + rng.nextInt((compLen - 1).coerceAtMost(4).coerceAtLeast(1))
    val chosen = ArrayList<Int>(k)
    while (chosen.size < k) {
        val pick = rng.nextInt(compLen)
        if (pick !in chosen) chosen.add(pick)
    }
    chosen.sort()
    if (chosen.size >= 2 && rng.nextBps() < 1_200) {
        val swapI = rng.nextInt(chosen.size - 1)
        val tmp = chosen[swapI]
        chosen[swapI] = chosen[swapI + 1]
        chosen[swapI + 1] = tmp
    }
    return chosen
}

private fun formatComparisonOrderingJson(
    rankable: List<String>,
    base: Int,
    chosen: List<Int>,
    rng: SplitMix64,
): String {
    val tieLast = chosen.size >= 3 && rng.nextBps() < 800
    val groups =
        if (tieLast) {
            val head = chosen.dropLast(2).map { listOf(rankable[base + it]) }
            val tail =
                listOf(
                    listOf(rankable[base + chosen[chosen.size - 2]], rankable[base + chosen.last()])
                )
            head + tail
        } else {
            chosen.map { listOf(rankable[base + it]) }
        }
    return groups.joinToString(prefix = "[", postfix = "]", separator = ",") { group ->
        group.joinToString(prefix = "[", postfix = "]", separator = ",") { id -> "\"$id\"" }
    }
}

private fun bindNullableText(stmt: SQLiteStatement, index: Int, value: String?) {
    if (value == null) stmt.bindNull(index) else stmt.bindText(index, value)
}

private fun stepAndReset(stmt: SQLiteStatement) {
    stmt.step()
    stmt.reset()
}

internal suspend fun inspectAndroidFixtureHandles(
    dbFile: File,
    db: RocheDatabase,
    scaleEntries: Int,
    analyzed: Boolean,
): AndroidFixtureHandles {
    val dao = db.dao()
    val sampleHydrateIds = dao.getVisibleUnreadInboxIds(formatMode = "all", limit = 150)
    val schemaVersion = COMPILED_ROOM_SCHEMA_VERSION
    var totalEntries = 0
    var feedCount = 0
    var tagCount = 0
    var logCount = 0
    var rebCount = 0
    var simCount = 0
    var compCount = 0
    var primaryFeedId = "bench-feed-0000"
    var primaryTagName = TAG_SPECS[0].first
    val orderings = ArrayList<List<List<String>>>()
    val itemSet = sortedSetOf<String>()

    BundledSQLiteDriver().open(dbFile.absolutePath).use { conn ->
        totalEntries = querySingleInt(conn, "SELECT COUNT(*) FROM entries")
        feedCount = querySingleInt(conn, "SELECT COUNT(*) FROM feed_sources")
        tagCount = querySingleInt(conn, "SELECT COUNT(*) FROM collection_specs WHERE role = 'tag'")
        logCount = querySingleInt(conn, "SELECT COUNT(*) FROM consumption_log")
        rebCount = querySingleInt(conn, "SELECT COUNT(*) FROM rebroadcast_links")
        simCount = querySingleInt(conn, "SELECT COUNT(*) FROM entry_links")
        compCount = querySingleInt(conn, "SELECT COUNT(*) FROM comparisons")

        querySingleTextOrNull(
                conn,
                "SELECT fs.collectionId FROM feed_sources fs " +
                    "LEFT JOIN collection_entries ce ON ce.collectionId = fs.collectionId " +
                    "GROUP BY fs.collectionId ORDER BY COUNT(ce.entryId) DESC, fs.collectionId ASC LIMIT 1",
            )
            ?.let { primaryFeedId = it }

        querySingleTextOrNull(
                conn,
                "SELECT e.title FROM collection_specs cs " +
                    "INNER JOIN entries e ON e.id = cs.collectionId " +
                    "LEFT JOIN collection_entries ce ON ce.collectionId = cs.collectionId " +
                    "WHERE cs.role = 'tag' " +
                    "GROUP BY cs.collectionId ORDER BY COUNT(ce.entryId) DESC, e.title ASC LIMIT 1",
            )
            ?.let { primaryTagName = it }

        conn
            .prepare(
                "SELECT orderingJson FROM comparisons WHERE scopeCollectionId IS NULL " +
                    "ORDER BY ts ASC, id ASC"
            )
            .use { stmt ->
                while (stmt.step()) {
                    val raw = stmt.getText(0)
                    val parsed =
                        Json.parseToJsonElement(raw).jsonArray.map { group ->
                            group.jsonArray.map { elem -> elem.jsonPrimitive.content }
                        }
                    for (group in parsed) {
                        itemSet.addAll(group)
                    }
                    orderings.add(parsed)
                }
            }
    }

    return AndroidFixtureHandles(
        dbFile = dbFile,
        schemaVersion = schemaVersion,
        scaleEntries = scaleEntries,
        analyzed = analyzed,
        totalEntries = totalEntries,
        feedCount = feedCount,
        tagCount = tagCount,
        consumptionLogCount = logCount,
        rebroadcastCount = rebCount,
        simulcastCount = simCount,
        comparisonCount = compCount,
        primaryFeedId = primaryFeedId,
        primaryTagName = primaryTagName,
        sampleHydrateIds = sampleHydrateIds,
        rankingItemIds = itemSet.toList(),
        rankingOrderings = orderings,
    )
}

private fun querySingleInt(conn: SQLiteConnection, sql: String): Int =
    conn.prepare(sql).use { stmt -> if (stmt.step()) stmt.getInt(0) else 0 }

private fun querySingleTextOrNull(conn: SQLiteConnection, sql: String): String? =
    conn.prepare(sql).use { stmt -> if (stmt.step() && !stmt.isNull(0)) stmt.getText(0) else null }
