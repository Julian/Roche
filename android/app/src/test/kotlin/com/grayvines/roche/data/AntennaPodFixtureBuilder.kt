package com.grayvines.roche.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File

internal fun buildFullRichAntennaPodFixture(file: File): File {
    val conn = BundledSQLiteDriver().open(file.absolutePath)
    try {
        createFullAntennaPodSchema(conn)
        seedRichAntennaPodFeeds(conn)
        seedRichAntennaPodEpisodes(conn)
        seedRichAntennaPodExtras(conn)
    } finally {
        conn.close()
    }
    return file
}

internal fun buildLegacyMinimalAntennaPodFixture(file: File): File {
    val conn = BundledSQLiteDriver().open(file.absolutePath)
    try {
        conn.execSQL(
            "CREATE TABLE Feeds (" +
                "id INTEGER PRIMARY KEY, title TEXT, download_url TEXT, link TEXT, description TEXT)"
        )
        conn.execSQL(
            "CREATE TABLE FeedItems (" +
                "id INTEGER PRIMARY KEY, feed INTEGER, title TEXT, pubDate INTEGER, read INTEGER, " +
                "link TEXT, description TEXT, item_identifier TEXT)"
        )
        conn.execSQL(
            "CREATE TABLE FeedMedia (" +
                "id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, duration INTEGER, " +
                "position INTEGER, mime_type TEXT)"
        )
        conn.execSQL(
            "INSERT INTO Feeds (id, title, download_url, link, description) VALUES (" +
                "1, 'Legacy Cast', 'https://legacy.example.com/rss.xml', " +
                "'https://legacy.example.com', 'Old backup')"
        )
        conn.execSQL(
            "INSERT INTO FeedItems " +
                "(id, feed, title, pubDate, read, link, description, item_identifier) VALUES (" +
                "10, 1, 'Legacy Episode 1', 1740000000000, -1, 'https://legacy.example.com/ep1', " +
                "'Show notes', 'legacy-guid-1')"
        )
        conn.execSQL(
            "INSERT INTO FeedMedia (id, feeditem, download_url, duration, position, mime_type) " +
                "VALUES (100, 10, 'https://cdn.legacy.example.com/ep1.mp3', 900000, 0, 'audio/mpeg')"
        )
    } finally {
        conn.close()
    }
    return file
}

internal fun buildEmptyTablesSqliteFile(file: File): File {
    val conn = BundledSQLiteDriver().open(file.absolutePath)
    try {
        conn.execSQL("CREATE TABLE SomethingElse (id INTEGER PRIMARY KEY)")
    } finally {
        conn.close()
    }
    return file
}

private fun createFullAntennaPodSchema(conn: SQLiteConnection) {
    conn.execSQL(
        "CREATE TABLE Feeds (" +
            "id INTEGER PRIMARY KEY, title TEXT, custom_title TEXT, download_url TEXT, " +
            "link TEXT, description TEXT, language TEXT, author TEXT, image_url TEXT, " +
            "username TEXT, password TEXT, auto_download INTEGER, include_filter TEXT, " +
            "exclude_filter TEXT, minimal_duration_filter INTEGER, keep_updated INTEGER, " +
            "feed_playback_speed REAL, feed_skip_intro INTEGER, feed_skip_ending INTEGER, " +
            "new_episodes_action INTEGER, feed_skip_silence INTEGER, tags TEXT, state INTEGER)"
    )
    conn.execSQL(
        "CREATE TABLE FeedItems (" +
            "id INTEGER PRIMARY KEY, feed INTEGER, title TEXT, pubDate INTEGER, read INTEGER, " +
            "link TEXT, description TEXT, media INTEGER, item_identifier TEXT, image_url TEXT, " +
            "podcastindex_chapter_url TEXT, podcastindex_transcript_url TEXT, " +
            "podcastindex_transcript_type TEXT)"
    )
    conn.execSQL(
        "CREATE TABLE FeedMedia (" +
            "id INTEGER PRIMARY KEY, feeditem INTEGER, download_url TEXT, duration INTEGER, " +
            "position INTEGER, filesize INTEGER, mime_type TEXT, " +
            "playback_completion_date INTEGER, last_played_time INTEGER, played_duration INTEGER)"
    )
    conn.execSQL(
        "CREATE TABLE SimpleChapters (" +
            "id INTEGER PRIMARY KEY, feeditem INTEGER, title TEXT, start INTEGER, " +
            "link TEXT, image_url TEXT)"
    )
    conn.execSQL("CREATE TABLE Favorites (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)")
    conn.execSQL("CREATE TABLE Queue (id INTEGER PRIMARY KEY, feeditem INTEGER, feed INTEGER)")
}

private fun seedRichAntennaPodFeeds(conn: SQLiteConnection) {
    // Feed 1: subscribed with all 9 settings
    conn.execSQL(
        "INSERT INTO Feeds VALUES (" +
            "1, 'Tech Pod Raw', 'Custom Tech Pod', 'https://tech.example.com/feed.xml', " +
            "'https://tech.example.com', 'Deep tech podcast', 'en', 'Host A', " +
            "'https://tech.example.com/art.jpg', NULL, NULL, " +
            "1, 'interview', 'bonus', 300, 1, 1.5, 30, 45, 3, 2, 'tech,dev', 0)"
    )
    // Feed 2: archived (state=2)
    conn.execSQL(
        "INSERT INTO Feeds VALUES (" +
            "2, 'Archived Show', NULL, 'https://archived.example.com/rss.xml', " +
            "'https://archived.example.com', 'Old show', 'en', 'Host B', NULL, NULL, NULL, " +
            "0, '', '', NULL, 0, -1.0, 0, 0, 0, NULL, NULL, 2)"
    )
    // Feed 3: unsubscribed (state=1) WITH user-touched episode -> imported inactive
    conn.execSQL(
        "INSERT INTO Feeds VALUES (" +
            "3, 'Touched Unsub', NULL, 'https://touched.example.com/rss.xml', " +
            "NULL, NULL, NULL, NULL, NULL, NULL, NULL, " +
            "0, '', '', NULL, 1, NULL, 0, 0, 0, NULL, NULL, 1)"
    )
    // Feed 4: unsubscribed (state=1) WITHOUT touched episodes -> skipped
    conn.execSQL(
        "INSERT INTO Feeds VALUES (" +
            "4, 'Preview Only', NULL, 'https://preview.example.com/rss.xml', " +
            "NULL, NULL, NULL, NULL, NULL, NULL, NULL, " +
            "0, '', '', NULL, 1, NULL, 0, 0, 0, NULL, NULL, 1)"
    )
    // Feed 5: password-protected -> skipped
    conn.execSQL(
        "INSERT INTO Feeds VALUES (" +
            "5, 'Private Patreon', NULL, 'https://private.example.com/rss.xml', " +
            "NULL, NULL, NULL, NULL, NULL, 'user', 'secret', " +
            "0, '', '', NULL, 1, NULL, 0, 0, 0, NULL, NULL, 0)"
    )
    // Feed 6: SSRF private IP -> skipped
    conn.execSQL(
        "INSERT INTO Feeds VALUES (" +
            "6, 'Local SSRF', NULL, 'http://127.0.0.1:8080/feed.xml', " +
            "NULL, NULL, NULL, NULL, NULL, NULL, NULL, " +
            "0, '', '', NULL, 1, NULL, 0, 0, 0, NULL, NULL, 0)"
    )
    // Feed 7: video podcast
    conn.execSQL(
        "INSERT INTO Feeds VALUES (" +
            "7, 'Video Cast', NULL, 'https://video.example.com/feed.xml', " +
            "'https://video.example.com', 'Video podcast', 'en', 'Host V', " +
            "'https://video.example.com/cover.png', NULL, NULL, " +
            "0, '', '', NULL, 1, NULL, 0, 0, 0, NULL, NULL, 0)"
    )
}

private fun seedRichAntennaPodEpisodes(conn: SQLiteConnection) {
    // Ep 101: read=-1 (new -> unread), chapters + podcastindex links + mixed-case pubDate
    conn.execSQL(
        "INSERT INTO FeedItems VALUES (" +
            "101, 1, 'Ep 101 New With Chapters', 1750000000000, -1, " +
            "'https://tech.example.com/ep101', '<p>Notes 101</p>', 1001, 'guid-101', " +
            "'https://tech.example.com/ep101.jpg', " +
            "'https://tech.example.com/ep101.chapters.json', " +
            "'https://tech.example.com/ep101.vtt', 'text/vtt')"
    )
    conn.execSQL(
        "INSERT INTO FeedMedia VALUES (" +
            "1001, 101, 'https://cdn.tech.example.com/ep101.mp3', 1800000, 0, 12345678, " +
            "'audio/mpeg', 0, 0, 0)"
    )
    // Ep 102: read=0, inQueue=true, progress=0.3 (180s / 600s), favorited
    conn.execSQL(
        "INSERT INTO FeedItems VALUES (" +
            "102, 1, 'Ep 102 In Progress Queued', 1750010000000, 0, " +
            "'https://tech.example.com/ep102', '<p>Notes 102</p>', 1002, 'guid-102', " +
            "NULL, NULL, NULL, NULL)"
    )
    conn.execSQL(
        "INSERT INTO FeedMedia VALUES (" +
            "1002, 102, 'https://cdn.tech.example.com/ep102.mp3', 600000, 180000, 6000000, " +
            "'audio/mpeg', 0, 1750050000000, 180000)"
    )
    // Ep 103: read=0, NOT in queue -> dismissed
    conn.execSQL(
        "INSERT INTO FeedItems VALUES (" +
            "103, 1, 'Ep 103 Dismissed Unqueued', 1750020000000, 0, " +
            "'https://tech.example.com/ep103', NULL, 1003, 'guid-103', NULL, NULL, NULL, NULL)"
    )
    conn.execSQL(
        "INSERT INTO FeedMedia VALUES (" +
            "1003, 103, 'https://cdn.tech.example.com/ep103.mp3', 600000, 0, 5000000, " +
            "'audio/mpeg', 0, 0, 0)"
    )
    // Ep 104: read=1 played -> dismissed + finished consumption log (and ignored from Queue!)
    conn.execSQL(
        "INSERT INTO FeedItems VALUES (" +
            "104, 1, 'Ep 104 Finished', 1750030000000, 1, " +
            "'https://tech.example.com/ep104', NULL, 1004, 'guid-104', NULL, NULL, NULL, NULL)"
    )
    conn.execSQL(
        "INSERT INTO FeedMedia VALUES (" +
            "1004, 104, 'https://cdn.tech.example.com/ep104.mp3', 600000, 600000, 5500000, " +
            "'audio/mpeg', 1750100000000, 1750100000000, 600000)"
    )
    // Ep 105: read=-1, inQueue=true (queue slot 2)
    conn.execSQL(
        "INSERT INTO FeedItems VALUES (" +
            "105, 1, 'Ep 105 Queued Second', 1750040000000, -1, " +
            "'https://tech.example.com/ep105', NULL, 1005, 'guid-105', NULL, NULL, NULL, NULL)"
    )
    conn.execSQL(
        "INSERT INTO FeedMedia VALUES (" +
            "1005, 105, 'https://cdn.tech.example.com/ep105.mp3', 900000, 0, 7000000, " +
            "'audio/mpeg', 0, 0, 0)"
    )
    // Ep 201 (archived feed)
    conn.execSQL(
        "INSERT INTO FeedItems VALUES (" +
            "201, 2, 'Ep 201 Archived Played', 1749000000000, 1, " +
            "'https://archived.example.com/ep201', NULL, 2001, 'guid-201', NULL, NULL, NULL, NULL)"
    )
    conn.execSQL(
        "INSERT INTO FeedMedia VALUES (" +
            "2001, 201, 'https://cdn.archived.example.com/ep201.mp3', 500000, 500000, 4000000, " +
            "'audio/mpeg', 1749050000000, 1749050000000, 500000)"
    )
    // Ep 301 (touched unsubscribed feed)
    conn.execSQL(
        "INSERT INTO FeedItems VALUES (" +
            "301, 3, 'Ep 301 Touched Played', 1748000000000, 1, " +
            "'https://touched.example.com/ep301', NULL, 3001, 'guid-301', NULL, NULL, NULL, NULL)"
    )
    conn.execSQL(
        "INSERT INTO FeedMedia VALUES (" +
            "3001, 301, 'https://cdn.touched.example.com/ep301.mp3', 400000, 400000, 3000000, " +
            "'audio/mpeg', 1748050000000, 1748050000000, 400000)"
    )
    // Ep 401 (untouched unsubscribed feed -> skipped)
    conn.execSQL(
        "INSERT INTO FeedItems VALUES (" +
            "401, 4, 'Ep 401 Skipped Preview', 1747000000000, 0, " +
            "'https://preview.example.com/ep401', NULL, 4001, 'guid-401', NULL, NULL, NULL, NULL)"
    )
    conn.execSQL(
        "INSERT INTO FeedMedia VALUES (" +
            "4001, 401, 'https://cdn.preview.example.com/ep401.mp3', 400000, 0, 3000000, " +
            "'audio/mpeg', 0, 0, 0)"
    )
    // Ep 701 (video podcast episode, queued third)
    conn.execSQL(
        "INSERT INTO FeedItems VALUES (" +
            "701, 7, 'Ep 701 Video Episode', 1750050000000, -1, " +
            "'https://video.example.com/ep701', '<p>Video notes</p>', 7001, 'guid-701', " +
            "NULL, NULL, NULL, NULL)"
    )
    conn.execSQL(
        "INSERT INTO FeedMedia VALUES (" +
            "7001, 701, 'https://cdn.video.example.com/ep701.mp4', 1200000, 0, 45000000, " +
            "'video/mp4', 0, 0, 0)"
    )
}

private fun seedRichAntennaPodExtras(conn: SQLiteConnection) {
    conn.execSQL(
        "INSERT INTO SimpleChapters VALUES (" +
            "1, 101, 'Intro', 0, 'https://tech.example.com/intro', " +
            "'https://tech.example.com/ch1.png')"
    )
    conn.execSQL(
        "INSERT INTO SimpleChapters VALUES (" +
            "2, 101, 'Secret SSRF Chapter', 120000, 'http://127.0.0.1/admin', " +
            "'http://10.0.0.1/img.png')"
    )
    conn.execSQL("INSERT INTO Favorites VALUES (1, 102, 1)")
    conn.execSQL("INSERT INTO Favorites VALUES (2, 104, 1)")
    conn.execSQL("INSERT INTO Queue VALUES (1, 102, 1)")
    conn.execSQL("INSERT INTO Queue VALUES (2, 104, 1)")
    conn.execSQL("INSERT INTO Queue VALUES (3, 105, 1)")
    conn.execSQL("INSERT INTO Queue VALUES (4, 701, 7)")
}
