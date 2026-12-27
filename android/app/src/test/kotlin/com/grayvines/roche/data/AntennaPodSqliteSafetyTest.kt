package com.grayvines.roche.data

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.grayvines.roche.data.feeds.AntennaPodReadBudget
import com.grayvines.roche.data.feeds.InvalidAntennaPodBackupException
import com.grayvines.roche.data.feeds.MAX_ANTENNAPOD_CHAPTERS_PER_ITEM
import com.grayvines.roche.data.feeds.MAX_ANTENNAPOD_SCHEMA_SQL_CHARS
import com.grayvines.roche.data.feeds.isPlainSqliteTableDdl
import com.grayvines.roche.data.feeds.readAndPrepareAntennaPodBackup
import com.grayvines.roche.data.feeds.readAndPrepareAntennaPodBackupWithLimits
import com.grayvines.roche.playback.parseMetadataJsonChapters
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AntennaPodSqliteSafetyTest {
    @TempDir lateinit var tempDir: File

    @Test
    fun `plain table ddl validator matches exact sqlite whitespace and rejects virtual tables`() {
        assertTrue(isPlainSqliteTableDdl("CREATE TABLE Feeds (id INTEGER PRIMARY KEY)"))
        assertTrue(isPlainSqliteTableDdl("  create\n\t" + """TABLE "Feeds" (id INT)"""))
        assertTrue(isPlainSqliteTableDdl("CREATE\u000BTABLE\u000CFeeds (id INT)"))
        assertTrue(isPlainSqliteTableDdl("CREATE TABLE[Feeds](id INT)"))
        assertTrue(isPlainSqliteTableDdl("/* comment */ CREATE -- line\n TABLE Feeds (id INT)"))

        assertFalse(isPlainSqliteTableDdl("CREATE\u00A0TABLE Feeds (id INT)"))
        assertFalse(isPlainSqliteTableDdl("CREATE VIRTUAL TABLE Feeds USING fts5(title)"))
        assertFalse(isPlainSqliteTableDdl("CREATE /* x */ VIRTUAL TABLE Feeds USING rtree(id,a,b)"))
        assertFalse(isPlainSqliteTableDdl("CREATE VIEW Feeds AS SELECT 1"))
        assertFalse(isPlainSqliteTableDdl("CREATE TEMP TABLE Feeds (id INT)"))
        assertFalse(isPlainSqliteTableDdl("CREATE TABLE_EVIL (id INT)"))
        assertFalse(isPlainSqliteTableDdl("/* unterminated CREATE TABLE Feeds (id INT)"))
        assertFalse(isPlainSqliteTableDdl(""))
    }

    @Test
    fun `read budget handles signed nanoTime wraparound across Long MAX_VALUE`() {
        var fakeNow = Long.MAX_VALUE - 5_000_000L
        val budget = AntennaPodReadBudget(timeoutMs = 10L, nowNanos = { fakeNow })

        // 8 ms elapsed across Long.MAX_VALUE wraparound -> still within 10 ms budget
        fakeNow += 8_000_000L
        repeat(1_024) { budget.checkRow() }

        // 15 ms total elapsed -> exceeds 10 ms budget
        fakeNow += 7_000_000L
        assertThrows(InvalidAntennaPodBackupException::class.java) {
            repeat(1_024) { budget.checkRow() }
        }
    }

    @Test
    fun `rejects recursive cte views virtual tables and sqlite_ prefixed virtual tables`() {
        val viewFeeds =
            createSqliteFixture("view-feeds.db") { exec ->
                exec(
                    "CREATE VIEW Feeds AS " +
                        "WITH RECURSIVE bomb(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM bomb) " +
                        "SELECT n AS id, 'Evil' AS title, 'https://evil.example/rss.xml' AS download_url " +
                        "FROM bomb WHERE n = -1"
                )
                exec(
                    "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)"
                )
            }
        assertThrows(InvalidAntennaPodBackupException::class.java) {
            readAndPrepareAntennaPodBackup(viewFeeds)
        }

        val viewQueue =
            createSqliteFixture("view-queue.db") { exec ->
                exec("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
                exec(
                    "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)"
                )
                exec("CREATE VIEW Queue AS SELECT 1 AS id, 1 AS feeditem, 1 AS feed")
            }
        assertThrows(InvalidAntennaPodBackupException::class.java) {
            readAndPrepareAntennaPodBackup(viewQueue)
        }

        val sqliteVtab =
            createSqliteFixture("sqlite-vtab.db") { exec ->
                exec("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
                exec(
                    "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)"
                )
                exec("PRAGMA writable_schema = ON")
                exec(
                    "INSERT INTO sqlite_master (type, name, tbl_name, rootpage, sql) " +
                        "VALUES ('table', 'sqlite_fts', 'sqlite_fts', 0, " +
                        "'CREATE VIRTUAL TABLE sqlite_fts USING fts5(x)')"
                )
                exec("PRAGMA writable_schema = RESET")
            }
        val err =
            assertThrows(InvalidAntennaPodBackupException::class.java) {
                readAndPrepareAntennaPodBackup(sqliteVtab)
            }
        assertTrue(err.message.orEmpty().contains("unsupported virtual table"))
    }

    @Test
    fun `rejects target generated columns before quick_check and rejects oversized schema ddl`() {
        val generatedCol =
            createSqliteFixture("generated-col.db") { exec ->
                exec("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
                exec(
                    "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)"
                )
                exec(
                    "INSERT INTO Feeds (id, title, download_url) " +
                        "VALUES (1, 'Safe Pod', 'https://safe.example.com/rss.xml')"
                )
                exec(
                    "INSERT INTO FeedItems (id, title, link, feed) " +
                        "VALUES (1, 'Ep 1', 'https://safe.example.com/ep1', 1)"
                )
                exec("PRAGMA writable_schema = ON")
                exec(
                    "UPDATE sqlite_master SET sql = " +
                        "'CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER, " +
                        "boom INTEGER GENERATED ALWAYS AS (abs(-9223372036854775808)) VIRTUAL)' " +
                        "WHERE name = 'FeedItems'"
                )
                exec("PRAGMA writable_schema = RESET")
            }
        val genErr =
            assertThrows(InvalidAntennaPodBackupException::class.java) {
                readAndPrepareAntennaPodBackup(generatedCol)
            }
        assertTrue(genErr.message.orEmpty().contains("generated or hidden columns"))

        val hugeComment = "A".repeat(MAX_ANTENNAPOD_SCHEMA_SQL_CHARS + 64)
        val hugeDdl =
            createSqliteFixture("huge-ddl.db") { exec ->
                exec(
                    "CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT /* $hugeComment */)"
                )
                exec(
                    "CREATE TABLE FeedItems (id INTEGER PRIMARY KEY, title TEXT, link TEXT, feed INTEGER)"
                )
            }
        val ddlErr =
            assertThrows(InvalidAntennaPodBackupException::class.java) {
                readAndPrepareAntennaPodBackup(hugeDdl)
            }
        assertTrue(ddlErr.message.orEmpty().contains("schema DDL exceeds maximum allowed length"))
    }

    @Test
    fun `tolerates violated check constraints unrelated evil tables blobs and rejects forged pages`() {
        val payload = "A".repeat(4_000)
        val safeDb =
            createSqliteFixture("blob-and-budget.db") { exec ->
                exec("PRAGMA ignore_check_constraints = ON")
                exec(
                    "CREATE TABLE Feeds (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "title TEXT CHECK(length(title) > 0), download_url TEXT)"
                )
                exec(
                    "CREATE TABLE FeedItems (" +
                        "id INTEGER PRIMARY KEY, title TEXT, pubDate INTEGER, read INTEGER, " +
                        "link TEXT, description TEXT, feed INTEGER)"
                )
                exec("CREATE TABLE EvilUnrelated (id INTEGER PRIMARY KEY)")
                exec("INSERT INTO EvilUnrelated (id) VALUES (1)")
                exec("PRAGMA writable_schema = ON")
                exec(
                    "UPDATE sqlite_master SET sql = " +
                        "'CREATE TABLE EvilUnrelated (id INTEGER PRIMARY KEY, " +
                        "boom INTEGER GENERATED ALWAYS AS (abs(-9223372036854775808)) VIRTUAL)' " +
                        "WHERE name = 'EvilUnrelated'"
                )
                exec("PRAGMA writable_schema = RESET")
                // Empty title genuinely violates CHECK(length(title) > 0)
                exec(
                    "INSERT INTO Feeds (id, title, download_url) " +
                        "VALUES (1, '', 'https://safe.example.com/rss.xml')"
                )
                exec(
                    "INSERT INTO FeedItems (id, title, pubDate, read, link, description, feed) " +
                        "VALUES (10, 'Blob Ep', zeroblob(4096), 0, 'https://safe.example.com/ep10', zeroblob(65536), 1), " +
                        "(11, 'Long Ep', 1700000000000, 0, 'https://safe.example.com/ep11', '$payload', 1)"
                )
                exec("ANALYZE Feeds")
            }

        val prepared = readAndPrepareAntennaPodBackup(safeDb)
        assertEquals(1, prepared.feeds.size)
        assertEquals(2, prepared.episodes.size)

        assertThrows(InvalidAntennaPodBackupException::class.java) {
            readAndPrepareAntennaPodBackupWithLimits(safeDb, maxTextBytes = 1_024L)
        }

        val forgedBytes = safeDb.readBytes()
        forgedBytes[28] = 0x00
        forgedBytes[29] = 0xFF.toByte()
        forgedBytes[30] = 0xFF.toByte()
        forgedBytes[31] = 0xFF.toByte()
        val forgedFile = File(tempDir, "forged-pages.db").apply { writeBytes(forgedBytes) }
        assertThrows(InvalidAntennaPodBackupException::class.java) {
            readAndPrepareAntennaPodBackup(forgedFile)
        }
    }

    @Test
    fun `enforces feed media fanout budget sorts out-of-order chapters and avoids temp b-tree`() {
        val longMediaUrl = "https://cdn.example.com/" + "a".repeat(600) + ".mp3"
        val totalChapters = MAX_ANTENNAPOD_CHAPTERS_PER_ITEM + 12
        val fanoutDb =
            createSqliteFixture("fanout-and-chapters.db") { exec ->
                exec("CREATE TABLE Feeds (id INTEGER PRIMARY KEY, title TEXT, download_url TEXT)")
                exec(
                    "CREATE TABLE FeedItems (" +
                        "id INTEGER PRIMARY KEY, feed INTEGER, title TEXT, link TEXT, media INTEGER)"
                )
                exec(
                    "CREATE TABLE FeedMedia (" +
                        "id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, mime_type TEXT)"
                )
                exec(
                    "CREATE TABLE SimpleChapters (" +
                        "id INTEGER PRIMARY KEY, feeditem INTEGER, title TEXT, start INTEGER)"
                )
                exec("CREATE TABLE Queue (id INT, feeditem INTEGER, feed INTEGER)")
                exec(
                    "INSERT INTO Feeds (id, title, download_url) " +
                        "VALUES (1, 'Fanout Pod', 'https://fanout.example.com/rss.xml')"
                )
                exec(
                    "INSERT INTO FeedMedia (id, feeditem, download_url, mime_type) " +
                        "VALUES (1, NULL, '$longMediaUrl', 'audio/mpeg')"
                )
                for (i in 1..20) {
                    exec(
                        "INSERT INTO FeedItems (id, feed, title, link, media) " +
                            "VALUES ($i, 1, 'E$i', 'https://f.example/$i', 1)"
                    )
                }
                exec(
                    "INSERT INTO Queue (id, feeditem, feed) VALUES (30, 3, 1), (10, 1, 1), (20, 2, 1)"
                )
                for (i in 1..totalChapters) {
                    val reverseStart = (totalChapters + 1 - i) * 1_000L
                    exec(
                        "INSERT INTO SimpleChapters (id, feeditem, title, start) " +
                            "VALUES ($i, 1, 'Ch-$reverseStart', $reverseStart)"
                    )
                }
            }

        assertNoTempBTreeForFeedsQuery(fanoutDb)

        assertThrows(InvalidAntennaPodBackupException::class.java) {
            readAndPrepareAntennaPodBackupWithLimits(fanoutDb, maxTextBytes = 8_192L)
        }

        val prepared = readAndPrepareAntennaPodBackup(fanoutDb)
        assertEquals(listOf(1L, 2L, 3L), prepared.queueItemIds)
        val item1 = prepared.episodes.first { it.apItemId == 1L }
        assertEquals(MAX_ANTENNAPOD_CHAPTERS_PER_ITEM, item1.mapped.podcastMeta.chapters.size)
        val chapters = parseMetadataJsonChapters(item1.mapped.metadataJson)
        assertEquals(MAX_ANTENNAPOD_CHAPTERS_PER_ITEM, chapters.size)
        assertEquals(1_000L, chapters.first().startMs)
        assertEquals("Ch-1000", chapters.first().title)
        assertEquals(
            MAX_ANTENNAPOD_CHAPTERS_PER_ITEM * 1_000L,
            chapters.last().startMs,
        )
    }

    private fun assertNoTempBTreeForFeedsQuery(dbFile: File) {
        val conn = BundledSQLiteDriver().open(dbFile.absolutePath)
        try {
            val details = ArrayList<String>()
            conn
                .prepare(
                    "EXPLAIN QUERY PLAN " +
                        "SELECT CASE WHEN typeof(id) = 'integer' THEN id ELSE 0 END AS id, title " +
                        "FROM Feeds NOT INDEXED ORDER BY Feeds.id ASC LIMIT 5001"
                )
                .use { stmt ->
                    while (stmt.step()) {
                        details.add(stmt.getText(3))
                    }
                }
            assertTrue(details.isNotEmpty(), "Expected EXPLAIN QUERY PLAN rows")
            assertTrue(
                details.none { it.contains("TEMP B-TREE", ignoreCase = true) },
                "Unexpected TEMP B-TREE in query plan: $details",
            )
        } finally {
            conn.close()
        }
    }

    private fun createSqliteFixture(name: String, populate: ((String) -> Unit) -> Unit): File {
        val file = File(tempDir, name)
        val conn = BundledSQLiteDriver().open(file.absolutePath)
        try {
            populate { sql -> conn.execSQL(sql) }
        } finally {
            conn.close()
        }
        return file
    }
}
