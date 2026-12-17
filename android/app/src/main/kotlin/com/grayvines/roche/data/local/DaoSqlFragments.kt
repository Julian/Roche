@file:Suppress("StringLiteralDuplication")

package com.grayvines.roche.data.local

import com.grayvines.roche.core.STARRED_COLLECTION_ID
import com.grayvines.roche.core.UP_NEXT_COLLECTION_ID
import com.grayvines.roche.core.WANT_TO_READ_COLLECTION_ID

internal const val DEFAULT_FTS_SEARCH_LIMIT = 150
internal const val DEFAULT_FTS_TOKEN_ID_LIMIT = 600
internal const val DEFAULT_EXTRA_SEARCH_LIMIT = 50

internal const val ACTIVE_ENTRY_WHERE = "COALESCE(e.mergedIntoId, '') = ''"

internal const val CONSUMED_LOG_EXISTS_EXPR =
    "EXISTS (SELECT 1 FROM consumption_log cl " +
        "WHERE cl.entryId = e.id AND cl.status = 'consumed')"

private const val ACTIVE_STARTED_PREDICATE_ON_CL_E =
    "(cl_e.status = 'consumed' OR (cl_e.status = 'started' AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_ab " +
        "WHERE cl_ab.entryId = cl_e.entryId AND cl_ab.status = 'abandoned' " +
        "AND strftime('%Y-%m-%dT%H:%M:%fZ', cl_ab.ts) >= " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', cl_e.ts))))"

private const val ACTIVE_STARTED_PREDICATE_ON_CL_TR =
    "(cl_tr.status = 'consumed' OR (cl_tr.status = 'started' AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_tab " +
        "WHERE cl_tab.entryId = cl_tr.entryId AND cl_tab.status = 'abandoned' " +
        "AND strftime('%Y-%m-%dT%H:%M:%fZ', cl_tab.ts) >= " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', cl_tr.ts))))"

internal const val ALBUM_ENGAGED_TRACK_EXISTS_EXPR =
    "(e.kind = 'album' AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_aab " +
        "WHERE cl_aab.entryId = e.id AND cl_aab.status = 'abandoned'" +
        ") AND EXISTS (" +
        "SELECT 1 FROM collection_entries ce_tr " +
        "INNER JOIN entries e_tr ON e_tr.id = ce_tr.entryId " +
        "INNER JOIN consumption_log cl_tr ON cl_tr.entryId = e_tr.id " +
        "WHERE ce_tr.collectionId = e.id " +
        "AND e_tr.kind = 'song' " +
        "AND COALESCE(e_tr.mergedIntoId, '') = '' " +
        "AND $ACTIVE_STARTED_PREDICATE_ON_CL_TR" +
        "))"

internal const val ENGAGED_ENTRY_EXISTS_EXPR =
    "(EXISTS (SELECT 1 FROM consumption_log cl_e " +
        "WHERE cl_e.entryId = e.id AND $ACTIVE_STARTED_PREDICATE_ON_CL_E) " +
        "OR $ALBUM_ENGAGED_TRACK_EXISTS_EXPR)"

internal const val STARTED_ONLY_ENTRY_EXISTS_EXPR =
    "(NOT $CONSUMED_LOG_EXISTS_EXPR AND (" +
        "EXISTS (SELECT 1 FROM consumption_log cl_s " +
        "WHERE cl_s.entryId = e.id AND cl_s.status = 'started' AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_ab " +
        "WHERE cl_ab.entryId = cl_s.entryId AND cl_ab.status = 'abandoned' " +
        "AND strftime('%Y-%m-%dT%H:%M:%fZ', cl_ab.ts) >= " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', cl_s.ts))) " +
        "OR $ALBUM_ENGAGED_TRACK_EXISTS_EXPR))"

private const val ENGAGED_CORE_IDS_UNION =
    "SELECT DISTINCT entryId FROM consumption_log WHERE status = 'consumed' " +
        "UNION " +
        "SELECT cl_e.entryId FROM consumption_log cl_e " +
        "WHERE cl_e.status = 'started' AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_ab " +
        "WHERE cl_ab.entryId = cl_e.entryId AND cl_ab.status = 'abandoned' " +
        "AND strftime('%Y-%m-%dT%H:%M:%fZ', cl_ab.ts) >= " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', cl_e.ts)) " +
        "UNION " +
        "SELECT e.id FROM entries e " +
        "WHERE e.kind = 'album' AND $ACTIVE_ENTRY_WHERE AND $ALBUM_ENGAGED_TRACK_EXISTS_EXPR "

internal const val ENGAGED_NO_COMPARED_IDS_CTE =
    "WITH engaged_ids(id) AS ($ENGAGED_CORE_IDS_UNION) "

internal const val ENGAGED_ENTRY_IDS_CTE =
    "WITH engaged_ids(id) AS (" +
        "$ENGAGED_CORE_IDS_UNION" +
        "UNION " +
        "SELECT value FROM json_each(COALESCE(:comparedJson, '[]'))" +
        ") "

internal const val ENGAGED_OR_COMPARED_EXPR =
    "($ENGAGED_ENTRY_EXISTS_EXPR OR " +
        "(:comparedJson IS NOT NULL AND e.id IN (SELECT value FROM json_each(:comparedJson))))"

internal const val LIST_STATUS_FILTER_PREDICATE =
    "(:statusMode = 'all' " +
        "OR (:statusMode = 'engaged' AND $ENGAGED_OR_COMPARED_EXPR) " +
        "OR (:statusMode = 'consumed' AND $CONSUMED_LOG_EXISTS_EXPR) " +
        "OR (:statusMode = 'started' AND $STARTED_ONLY_ENTRY_EXISTS_EXPR))"

internal const val UNENGAGED_ENTRY_PREDICATE =
    "(NOT $ENGAGED_ENTRY_EXISTS_EXPR AND " +
        "(:comparedJson IS NULL OR e.id NOT IN (SELECT value FROM json_each(:comparedJson))))"

internal const val CATALOG_SEARCH_KINDS_IN =
    "('album', 'artist', 'movie', 'tv', 'book', 'game', 'song')"

internal const val TITLE_ID_BEFORE_PREDICATE =
    "(LOWER(e.title) < LOWER(:title) OR (LOWER(e.title) = LOWER(:title) AND e.id < :id))"

internal const val TITLE_ID_AFTER_PREDICATE =
    "(LOWER(e.title) > LOWER(:title) OR (LOWER(e.title) = LOWER(:title) AND e.id > :id))"

internal const val EXCLUDED_ENTRY_IDS_PREDICATE =
    "(:excludedJson IS NULL OR e.id NOT IN (SELECT value FROM json_each(:excludedJson)))"

internal const val COLLECTION_EXCLUDED_ENTRY_IDS_PREDICATE =
    "(:excludedJson IS NULL OR ce.entryId NOT IN (SELECT value FROM json_each(:excludedJson)))"

internal const val FEED_ID_SUBQUERY =
    "(SELECT ce_f.collectionId FROM collection_entries ce_f " +
        "LEFT JOIN collection_specs cs_f ON cs_f.collectionId = ce_f.collectionId " +
        "WHERE ce_f.entryId = e.id " +
        "AND ce_f.collectionId NOT IN (" +
        "'$STARRED_COLLECTION_ID', " +
        "'$UP_NEXT_COLLECTION_ID', " +
        "'$WANT_TO_READ_COLLECTION_ID'" +
        ") " +
        "AND (EXISTS (SELECT 1 FROM feed_sources fs_x WHERE fs_x.collectionId = ce_f.collectionId) " +
        "OR cs_f.role = 'feed' " +
        "OR (cs_f.collectionId IS NULL AND NOT EXISTS (" +
        "SELECT 1 FROM entries e_f WHERE e_f.id = ce_f.collectionId " +
        "AND e_f.kind NOT IN ('publication', 'podcast', 'channel', 'collection')" +
        "))) " +
        "ORDER BY ce_f.addedAt ASC, ce_f.collectionId ASC LIMIT 1)"

internal const val FEED_URL_SUBQUERY =
    "(SELECT fs_f.feedUrl FROM collection_entries ce_f " +
        "INNER JOIN feed_sources fs_f ON fs_f.collectionId = ce_f.collectionId " +
        "WHERE ce_f.entryId = e.id " +
        "ORDER BY ce_f.addedAt ASC, ce_f.collectionId ASC LIMIT 1)"

internal const val FEED_TITLE_EXPR =
    "COALESCE((" +
        "SELECT COALESCE(NULLIF(fs_f.feedTitle, ''), NULLIF(fe.title, ''), fs_f.feedUrl) " +
        "FROM collection_entries ce_f " +
        "INNER JOIN feed_sources fs_f ON fs_f.collectionId = ce_f.collectionId " +
        "INNER JOIN entries fe ON fe.id = fs_f.collectionId " +
        "WHERE ce_f.entryId = e.id " +
        "ORDER BY ce_f.addedAt ASC, ce_f.collectionId ASC LIMIT 1" +
        "), NULLIF(ec.fallbackFeedTitle, ''), 'Saved Link')"

internal const val FEED_THUMBNAIL_SUBQUERY =
    "(SELECT NULLIF(fe.thumbnailUrl, '') " +
        "FROM collection_entries ce_f " +
        "INNER JOIN feed_sources fs_f ON fs_f.collectionId = ce_f.collectionId " +
        "INNER JOIN entries fe ON fe.id = fs_f.collectionId " +
        "WHERE ce_f.entryId = e.id " +
        "ORDER BY ce_f.addedAt ASC, ce_f.collectionId ASC LIMIT 1)"

internal const val FEED_SITE_URL_SUBQUERY =
    "(SELECT NULLIF(fs_f.siteUrl, '') " +
        "FROM collection_entries ce_f " +
        "INNER JOIN feed_sources fs_f ON fs_f.collectionId = ce_f.collectionId " +
        "WHERE ce_f.entryId = e.id " +
        "ORDER BY ce_f.addedAt ASC, ce_f.collectionId ASC LIMIT 1)"

internal const val FEED_SHOWS_IN_INBOX_EXPR =
    "EXISTS (SELECT 1 FROM collection_entries ce_fi " +
        "INNER JOIN feed_sources fs_fi ON fs_fi.collectionId = ce_fi.collectionId " +
        "WHERE ce_fi.entryId = e.id AND fs_fi.showInInbox = 1)"

internal const val AUTHOR_SUBQUERY =
    "(SELECT GROUP_CONCAT(value, ', ') FROM json_each(" +
        "CASE WHEN json_valid(e.creatorsJson) THEN e.creatorsJson ELSE '[]' END))"

internal const val IS_FAVORITE_EXPR =
    "EXISTS (SELECT 1 FROM collection_entries ce_fav " +
        "WHERE ce_fav.collectionId = '$STARRED_COLLECTION_ID' " +
        "AND ce_fav.entryId = e.id)"

internal const val IS_FINISHED_EXPR =
    "EXISTS (SELECT 1 FROM consumption_log cl_fin " +
        "WHERE cl_fin.entryId = e.id AND cl_fin.status = 'consumed')"

internal const val HACKER_NEWS_ID_SUBQUERY =
    "(SELECT ei_hn.value FROM entry_identifiers ei_hn " +
        "WHERE ei_hn.entryId = e.id AND ei_hn.scheme = 'hacker_news' " +
        "ORDER BY ei_hn.value ASC LIMIT 1)"

internal const val STATUS_EXPR =
    "CASE WHEN es.inboxState = 'dismissed' " +
        "OR (COALESCE(es.inboxState, 'none') = 'none' AND es.readAt IS NOT NULL AND NOT EXISTS (" +
        "SELECT 1 FROM collection_entries ce_wtr " +
        "LEFT JOIN collection_specs cs_wtr ON cs_wtr.collectionId = ce_wtr.collectionId " +
        "WHERE ce_wtr.entryId = e.id " +
        "AND (ce_wtr.collectionId = '$WANT_TO_READ_COLLECTION_ID' " +
        "OR LOWER(COALESCE(cs_wtr.role, '')) = 'want'))) " +
        "THEN 'archived' ELSE 'unread' END"

internal const val CONTENT_TYPE_EXPR =
    "COALESCE(ec.contentType, CASE e.kind " +
        "WHEN 'video' THEN 'video' " +
        "WHEN 'paper' THEN 'paper' " +
        "WHEN 'podcast_episode' THEN 'audio' " +
        "ELSE 'article' END)"

internal const val IS_LIVE_ITEM_WHERE =
    "e.mergedIntoId IS NULL " +
        "AND COALESCE(es.inboxState, 'none') != 'deleted' " +
        "AND (es.inboxState IN ('unread', 'dismissed') " +
        "OR ec.entryId IS NOT NULL " +
        "OR (e.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_li " +
        "INNER JOIN collection_specs cs_li ON cs_li.collectionId = ce_li.collectionId " +
        "WHERE ce_li.entryId = e.id AND cs_li.role IN ('want', 'list'))))"

internal const val INBOX_FROM_WHERE =
    "FROM entries e " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE $IS_LIVE_ITEM_WHERE"

internal const val LIVE_INBOX_IDS_CTE =
    "WITH live_inbox_ids(id) AS (" +
        "SELECT entryId FROM entry_state WHERE inboxState IN ('unread', 'dismissed') " +
        "UNION " +
        "SELECT entryId FROM entry_content " +
        "UNION " +
        "SELECT e_r.id FROM entries e_r " +
        "WHERE e_r.kind IN ('article', 'paper', 'video', 'podcast_episode') " +
        "AND e_r.mergedIntoId IS NULL " +
        "AND EXISTS (SELECT 1 FROM collection_entries ce_li " +
        "INNER JOIN collection_specs cs_li ON cs_li.collectionId = ce_li.collectionId " +
        "WHERE ce_li.entryId = e_r.id AND cs_li.role IN ('want', 'list'))" +
        ") "

internal const val INBOX_CTE_FROM_WHERE =
    "FROM live_inbox_ids l " +
        "CROSS JOIN entries e ON e.id = l.id " +
        "LEFT JOIN entry_state es ON es.entryId = e.id " +
        "LEFT JOIN entry_content ec ON ec.entryId = e.id " +
        "WHERE e.mergedIntoId IS NULL AND COALESCE(es.inboxState, 'none') != 'deleted'"

private const val INBOX_COMMON_LEAD_COLUMNS =
    "SELECT e.id AS id, " +
        "$FEED_ID_SUBQUERY AS feedId, " +
        "$FEED_TITLE_EXPR AS feedTitle, " +
        "e.title AS title, " +
        "COALESCE(e.url, '') AS url, " +
        "$AUTHOR_SUBQUERY AS author, "

private const val INBOX_COMMON_TAIL_COLUMNS =
    "$CONTENT_TYPE_EXPR AS contentType, " +
        "$STATUS_EXPR AS status, " +
        "$IS_FAVORITE_EXPR AS isFavorite, " +
        "COALESCE(es.isCachedOffline, 0) AS isCachedOffline, " +
        "e.publishedAt AS publishedAt, " +
        "e.createdAt AS createdAt, " +
        "COALESCE(es.progress, 0.0) AS readProgress, " +
        "ec.thumbnailMediaId AS thumbnailMediaId, " +
        "ec.duration AS duration, " +
        "es.readAt AS readAt, " +
        "e.thumbnailUrl AS thumbnailUrl, " +
        "$FEED_URL_SUBQUERY AS feedUrl, " +
        "es.interactionUpdatedAt AS interactionUpdatedAt, " +
        "ec.audioUrl AS audioUrl, " +
        "ec.videoUrl AS videoUrl, " +
        "COALESCE(es.inboxState, 'none') AS inboxState, " +
        "e.kind AS entryKind, " +
        "$IS_FINISHED_EXPR AS isFinished, " +
        "e.metadataJson AS metadataJson, " +
        "$HACKER_NEWS_ID_SUBQUERY AS hackerNewsId, " +
        "e.releaseYear AS releaseYear, " +
        "$FEED_THUMBNAIL_SUBQUERY AS feedThumbnailUrl, " +
        "$FEED_SITE_URL_SUBQUERY AS feedSiteUrl, " +
        "$FEED_SHOWS_IN_INBOX_EXPR AS feedShowsInInbox "

internal const val INBOX_LIST_COLUMNS =
    INBOX_COMMON_LEAD_COLUMNS +
        "SUBSTR(e.summary, 1, 1024) AS summary, " +
        "SUBSTR(ec.contentText, 1, 2048) AS contentText, " +
        "SUBSTR(ec.contentHtml, 1, 2048) AS contentHtml, " +
        INBOX_COMMON_TAIL_COLUMNS

internal const val INBOX_FULL_COLUMNS =
    INBOX_COMMON_LEAD_COLUMNS +
        "SUBSTR(e.summary, 1, 16384) AS summary, " +
        "SUBSTR(ec.contentText, 1, 262144) AS contentText, " +
        "SUBSTR(ec.contentHtml, 1, 512000) AS contentHtml, " +
        INBOX_COMMON_TAIL_COLUMNS

internal const val INBOX_SEARCH_COLUMNS =
    INBOX_COMMON_LEAD_COLUMNS +
        "SUBSTR(e.summary, 1, 16384) AS summary, " +
        "SUBSTR(ec.contentText, 1, 65536) AS contentText, " +
        "SUBSTR(ec.contentHtml, 1, 65536) AS contentHtml, " +
        INBOX_COMMON_TAIL_COLUMNS

internal const val INBOX_SELECT_LIST_PREFIX = "$INBOX_LIST_COLUMNS$INBOX_FROM_WHERE"

internal const val INBOX_SELECT_FULL_PREFIX = "$INBOX_FULL_COLUMNS$INBOX_FROM_WHERE"

internal const val INBOX_SELECT_LIST_CTE =
    "$LIVE_INBOX_IDS_CTE$INBOX_LIST_COLUMNS$INBOX_CTE_FROM_WHERE"

internal const val LIVE_INBOX_RAW_PREVIEW_SQL =
    "$LIVE_INBOX_IDS_CTE" +
        "SELECT e.id AS id, " +
        "e.title AS title, " +
        "COALESCE(e.url, '') AS url, " +
        "e.creatorsJson AS creatorsJson, " +
        "SUBSTR(e.summary, 1, 1024) AS summary, " +
        "CASE WHEN e.kind = 'podcast_episode' THEN NULL " +
        "ELSE SUBSTR(ec.contentText, 1, 2048) END AS contentText, " +
        "CASE WHEN e.kind = 'podcast_episode' THEN NULL " +
        "ELSE SUBSTR(ec.contentHtml, 1, 2048) END AS contentHtml, " +
        "$CONTENT_TYPE_EXPR AS contentType, " +
        "COALESCE(es.isCachedOffline, 0) AS isCachedOffline, " +
        "e.publishedAt AS publishedAt, " +
        "e.createdAt AS createdAt, " +
        "COALESCE(es.progress, 0.0) AS readProgress, " +
        "ec.thumbnailMediaId AS thumbnailMediaId, " +
        "ec.duration AS duration, " +
        "es.readAt AS readAt, " +
        "e.thumbnailUrl AS thumbnailUrl, " +
        "es.interactionUpdatedAt AS interactionUpdatedAt, " +
        "ec.audioUrl AS audioUrl, " +
        "ec.videoUrl AS videoUrl, " +
        "COALESCE(es.inboxState, 'none') AS inboxState, " +
        "e.kind AS entryKind, " +
        "e.metadataJson AS metadataJson, " +
        "e.releaseYear AS releaseYear, " +
        "ec.fallbackFeedTitle AS fallbackFeedTitle " +
        INBOX_CTE_FROM_WHERE

internal const val LEGACY_FEED_LINKS_SQL =
    "SELECT ce.entryId AS entryId, ce.collectionId AS collectionId, ce.addedAt AS addedAt " +
        "FROM (" +
        "SELECT cs.collectionId AS collectionId " +
        "FROM collection_specs cs " +
        "WHERE cs.role = 'feed' " +
        "AND cs.collectionId NOT IN (" +
        "'$STARRED_COLLECTION_ID', '$UP_NEXT_COLLECTION_ID', '$WANT_TO_READ_COLLECTION_ID'" +
        ") " +
        "AND NOT EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collectionId = cs.collectionId) " +
        "UNION " +
        "SELECT e_f.id AS collectionId " +
        "FROM entries e_f " +
        "LEFT JOIN collection_specs cs ON cs.collectionId = e_f.id " +
        "WHERE e_f.kind IN ('publication', 'podcast', 'channel', 'collection') " +
        "AND cs.collectionId IS NULL " +
        "AND e_f.id NOT IN (" +
        "'$STARRED_COLLECTION_ID', '$UP_NEXT_COLLECTION_ID', '$WANT_TO_READ_COLLECTION_ID'" +
        ") " +
        "AND NOT EXISTS (SELECT 1 FROM feed_sources fs WHERE fs.collectionId = e_f.id)" +
        ") legacy_feeds " +
        "INNER JOIN collection_entries ce ON ce.collectionId = legacy_feeds.collectionId"

internal const val INBOX_SELECT_SEARCH_PREFIX = "$INBOX_SEARCH_COLUMNS$INBOX_FROM_WHERE"

internal const val CATALOG_STAMP_SELECT =
    "SELECT " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entries'), 0) AS entriesStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entry_identifiers'), 0) AS identsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'collection_specs'), 0) AS specsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'collection_entries'), 0) AS membersStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'collection_generators'), 0) AS generatorsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'consumption_log'), 0) AS logsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'comparisons'), 0) AS comparisonsStamp"

internal const val REPOSITORY_STAMP_SELECT =
    "$CATALOG_STAMP_SELECT, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entry_state'), 0) AS statesStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'entry_content'), 0) AS contentsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'feed_sources'), 0) AS feedsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'boards'), 0) AS boardsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'board_items'), 0) AS boardItemsStamp, " +
        "COALESCE((SELECT revision FROM table_revisions WHERE tableName = 'board_item_states'), 0) AS boardItemStatesStamp"

internal const val DIARY_ACTIVE_ENTRY_WHERE = "(e.mergedIntoId IS NULL OR e.mergedIntoId = '')"

internal const val DIARY_NON_SONG_KIND_IN =
    "('article', 'paper', 'video', 'podcast_episode', " +
        "'movie', 'book', 'game', 'album', 'tv', 'collection')"

internal const val DIARY_VISIBLE_ENTRY_WHERE =
    "$DIARY_ACTIVE_ENTRY_WHERE " +
        "AND e.kind NOT IN ('artist', 'podcast', 'publication', 'channel')"

internal const val DIARY_LOG_ROW_COLUMNS =
    "cl.id AS id, " +
        "cl.entryId AS entryId, " +
        "e.kind AS kind, " +
        "e.title AS title, " +
        "e.creatorsJson AS creatorsJson, " +
        "e.releaseYear AS releaseYear, " +
        "e.url AS url, " +
        "e.thumbnailUrl AS thumbnailUrl, " +
        "cl.ts AS ts, " +
        "cl.status AS status, " +
        "cl.notes AS notes"

internal const val DIARY_LOG_ROW_SELECT =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "FROM consumption_log cl " +
        "INNER JOIN entries e ON e.id = cl.entryId " +
        "WHERE $DIARY_VISIBLE_ENTRY_WHERE"

internal const val DIARY_LOG_ROW_CROSS_SELECT =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "FROM consumption_log cl " +
        "CROSS JOIN entries e ON e.id = cl.entryId " +
        "WHERE $DIARY_VISIBLE_ENTRY_WHERE"

internal const val DIARY_LOG_ROW_ENTRIES_CROSS_SELECT =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "FROM entries e " +
        "CROSS JOIN consumption_log cl ON cl.entryId = e.id " +
        "WHERE $DIARY_ACTIVE_ENTRY_WHERE"

internal const val DIARY_DISTINCT_LOGGED_ALL_FROM =
    "FROM (SELECT DISTINCT entryId FROM consumption_log " +
        "WHERE ts >= :minTs AND ts < :maxTs) d " +
        "CROSS JOIN entries e ON e.id = d.entryId " +
        "CROSS JOIN consumption_log cl ON cl.entryId = e.id "

internal const val DIARY_DISTINCT_LOGGED_BY_STATUS_FROM =
    "FROM (SELECT DISTINCT entryId FROM consumption_log " +
        "WHERE status = :status AND ts >= :minTs AND ts < :maxTs) d " +
        "CROSS JOIN entries e ON e.id = d.entryId " +
        "CROSS JOIN consumption_log cl ON cl.entryId = e.id "

internal const val DIARY_MONTH_NON_SONG_ALL_SQL =
    "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
        "$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "WHERE e.kind IN $DIARY_NON_SONG_KIND_IN AND $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "GROUP BY monthKey ORDER BY monthKey DESC"

internal const val DIARY_MONTH_NON_SONG_BY_STATUS_SQL =
    "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
        "$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "WHERE e.kind IN $DIARY_NON_SONG_KIND_IN AND $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND +cl.status = :status " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "GROUP BY monthKey ORDER BY monthKey DESC"

internal const val DIARY_MONTH_LOGGED_KIND_ALL_SQL =
    "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
        "$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "WHERE e.kind = :kind AND $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "GROUP BY monthKey ORDER BY monthKey DESC"

internal const val DIARY_MONTH_LOGGED_KIND_BY_STATUS_SQL =
    "SELECT SUBSTR(cl.ts, 1, 7) AS monthKey, COUNT(*) AS count " +
        "$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "WHERE e.kind = :kind AND $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND +cl.status = :status " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "GROUP BY monthKey ORDER BY monthKey DESC"

internal const val DIARY_NON_SONG_KIND_COUNTS_ALL_SQL =
    "SELECT e.kind AS kind, COUNT(*) AS count " +
        "$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "WHERE e.kind IN $DIARY_NON_SONG_KIND_IN AND $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "GROUP BY e.kind ORDER BY count DESC, e.kind ASC"

internal const val DIARY_NON_SONG_KIND_COUNTS_BY_STATUS_SQL =
    "SELECT e.kind AS kind, COUNT(*) AS count " +
        "$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "WHERE e.kind IN $DIARY_NON_SONG_KIND_IN AND $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND +cl.status = :status " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "GROUP BY e.kind ORDER BY count DESC, e.kind ASC"

internal const val DIARY_LOG_PAGE_NON_SONG_ALL_SQL =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "WHERE $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND e.kind IN $DIARY_NON_SONG_KIND_IN " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"

internal const val DIARY_LOG_PAGE_NON_SONG_BY_STATUS_SQL =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "WHERE $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND e.kind IN $DIARY_NON_SONG_KIND_IN " +
        "AND +cl.status = :status " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"

internal const val DIARY_LOG_PAGE_LOGGED_KIND_ALL_SQL =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "$DIARY_DISTINCT_LOGGED_ALL_FROM" +
        "WHERE $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND e.kind = :kind " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"

internal const val DIARY_LOG_PAGE_LOGGED_KIND_BY_STATUS_SQL =
    "SELECT $DIARY_LOG_ROW_COLUMNS " +
        "$DIARY_DISTINCT_LOGGED_BY_STATUS_FROM" +
        "WHERE $DIARY_ACTIVE_ENTRY_WHERE " +
        "AND e.kind = :kind " +
        "AND +cl.status = :status " +
        "AND cl.ts >= :minTs AND cl.ts < :maxTs " +
        "ORDER BY cl.ts DESC, cl.id DESC LIMIT :limit OFFSET :offset"

internal const val DIARY_ACTIVE_STARTED_ENTRIES_SQL =
    "WITH started_candidates AS (" +
        "SELECT cl.id, cl.entryId, cl.ts, cl.status, cl.notes, cl.createdAt, " +
        "ROW_NUMBER() OVER (" +
        "PARTITION BY cl.entryId " +
        "ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', cl.ts) DESC, " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', cl.createdAt) DESC, " +
        "cl.id DESC" +
        ") AS rn " +
        "FROM consumption_log cl " +
        "INNER JOIN entries e ON e.id = cl.entryId " +
        "WHERE cl.status = 'started' " +
        "AND $DIARY_VISIBLE_ENTRY_WHERE " +
        ") " +
        "SELECT sc.id AS id, " +
        "sc.entryId AS entryId, " +
        "e.kind AS kind, " +
        "e.title AS title, " +
        "e.creatorsJson AS creatorsJson, " +
        "e.releaseYear AS releaseYear, " +
        "e.url AS url, " +
        "e.thumbnailUrl AS thumbnailUrl, " +
        "sc.ts AS ts, " +
        "sc.status AS status, " +
        "sc.notes AS notes " +
        "FROM started_candidates sc " +
        "INNER JOIN entries e ON e.id = sc.entryId " +
        "WHERE sc.rn = 1 " +
        "AND NOT EXISTS (" +
        "SELECT 1 FROM consumption_log cl_later " +
        "WHERE cl_later.entryId = sc.entryId " +
        "AND cl_later.status IN ('consumed', 'abandoned') " +
        "AND strftime('%Y-%m-%dT%H:%M:%fZ', cl_later.ts) >= " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', sc.ts)" +
        ") " +
        "AND NOT EXISTS (" +
        "SELECT 1 FROM entry_state es " +
        "WHERE es.entryId = sc.entryId " +
        "AND (" +
        "es.inboxState = 'deleted' " +
        "OR (" +
        "(" +
        "es.inboxState = 'dismissed' " +
        "OR (" +
        "COALESCE(es.inboxState, 'none') = 'none' " +
        "AND es.readAt IS NOT NULL " +
        "AND NOT EXISTS (" +
        "SELECT 1 FROM collection_entries ce_w " +
        "LEFT JOIN collection_specs cs_w ON cs_w.collectionId = ce_w.collectionId " +
        "WHERE ce_w.entryId = sc.entryId " +
        "AND (ce_w.collectionId = '$WANT_TO_READ_COLLECTION_ID' " +
        "OR LOWER(COALESCE(cs_w.role, '')) = 'want')" +
        ")" +
        ")" +
        ") " +
        "AND COALESCE(" +
        "strftime('%Y-%m-%dT%H:%M:%fZ', es.interactionUpdatedAt), " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', es.readAt), " +
        "strftime('%Y-%m-%dT%H:%M:%fZ', es.updatedAt)" +
        ") >= strftime('%Y-%m-%dT%H:%M:%fZ', sc.ts)" +
        ")" +
        ")" +
        ") " +
        "ORDER BY strftime('%Y-%m-%dT%H:%M:%fZ', sc.ts) DESC, sc.id DESC " +
        "LIMIT :limit"

internal const val FEED_ROW_SELECT =
    "SELECT fs.collectionId AS id, " +
        "COALESCE(NULLIF(fs.feedTitle, ''), NULLIF(e.title, ''), fs.feedUrl) AS title, " +
        "fs.feedUrl AS url, " +
        "fs.siteUrl AS siteUrl, " +
        "fs.sourceType AS feedType, " +
        "e.summary AS description, " +
        "fs.language AS language, " +
        "fs.pollInterval AS pollInterval, " +
        "fs.lastPolledAt AS lastPolled, " +
        "fs.lastPolledBy AS lastPolledBy, " +
        "fs.lastError AS lastError, " +
        "fs.lastErrorBy AS lastErrorBy, " +
        "fs.consecutiveFailures AS consecutiveFailures, " +
        "fs.isActive AS isActive, " +
        "fs.autoDownloadEpisodes AS autoDownloadEpisodes, " +
        "fs.customPlaybackSpeed AS customPlaybackSpeed, " +
        "fs.skipIntroSecs AS skipIntroSecs, " +
        "fs.skipEndingSecs AS skipEndingSecs, " +
        "fs.skipSilence AS skipSilence, " +
        "fs.newEpisodesAction AS newEpisodesAction, " +
        "fs.includeFilter AS includeFilter, " +
        "fs.excludeFilter AS excludeFilter, " +
        "fs.minDurationSecs AS minDurationSecs, " +
        "fs.hlc AS hlc, " +
        "(fs.isLocalDirty OR e.isLocalDirty) AS isLocalDirty, " +
        "fs.includeShorts AS includeShorts, " +
        "fs.fetchFullContent AS fetchFullContent, " +
        "fs.showInInbox AS showInInbox, " +
        "e.thumbnailUrl AS thumbnailUrl " +
        "FROM feed_sources fs " +
        "INNER JOIN entries e ON e.id = fs.collectionId " +
        "WHERE e.mergedIntoId IS NULL"
