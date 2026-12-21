use std::{
    collections::{HashMap, HashSet},
    path::Path,
};

use roche_core::feeds::{
    MAX_ANTENNAPOD_CHAPTERS, MAX_ANTENNAPOD_CHAPTERS_PER_ITEM, MAX_ANTENNAPOD_FEEDS,
    MAX_ANTENNAPOD_ITEMS, MAX_ANTENNAPOD_QUEUE_ITEMS, PodcastChapter, RawAntennaPodEpisode,
    RawAntennaPodFeed, validate_antennapod_db_header,
};
use sqlx::{
    Row,
    sqlite::{SqliteConnectOptions, SqlitePoolOptions},
};
use tokio::io::AsyncReadExt;

use super::ImportAntennaPodError;

#[derive(Debug, Clone)]
pub(super) struct ParsedAntennaPodFeedRow {
    pub id: i64,
    pub raw: RawAntennaPodFeed,
}

#[derive(Debug, Clone)]
pub(super) struct ParsedAntennaPodItemRow {
    pub id: i64,
    pub feed_id: i64,
    pub raw: RawAntennaPodEpisode,
}

#[derive(Debug, Default)]
pub(super) struct ParsedAntennaPodBackup {
    pub feeds: Vec<ParsedAntennaPodFeedRow>,
    pub items: Vec<ParsedAntennaPodItemRow>,
    pub favorite_item_ids: Vec<i64>,
    pub queue_item_ids: Vec<i64>,
    pub warnings: Vec<String>,
}

#[derive(Debug, Default, Clone)]
struct RawFeedMediaRow {
    id: i64,
    feeditem: Option<i64>,
    download_url: Option<String>,
    duration: Option<i64>,
    position: Option<i64>,
    filesize: Option<i64>,
    mime_type: Option<String>,
    playback_completion_date: Option<i64>,
    last_played_time: Option<i64>,
    played_duration: Option<i64>,
}

async fn table_columns(
    pool: &sqlx::SqlitePool,
    table: &str,
) -> Result<HashSet<String>, sqlx::Error> {
    // Table names are compile-time constants from this module.
    let sql = format!("PRAGMA table_info(\"{table}\")");
    let rows = sqlx::query(sqlx::AssertSqlSafe(sql)).fetch_all(pool).await?;
    let mut cols = HashSet::with_capacity(rows.len());
    for row in rows {
        if let Ok(name) = row.try_get::<String, _>("name") {
            cols.insert(name.to_ascii_lowercase());
        }
    }
    Ok(cols)
}

fn opt_col(cols: &HashSet<String>, col: &str) -> String {
    if cols.contains(col) { format!("{col} AS {col}") } else { format!("NULL AS {col}") }
}

fn default_int_col(cols: &HashSet<String>, col: &str, default_val: i64) -> String {
    if cols.contains(col) {
        format!("COALESCE({col}, {default_val}) AS {col}")
    } else {
        format!("{default_val} AS {col}")
    }
}

fn get_opt_string(row: &sqlx::sqlite::SqliteRow, col: &str) -> Option<String> {
    row.try_get::<Option<String>, _>(col).ok().flatten()
}

fn get_opt_i64(row: &sqlx::sqlite::SqliteRow, col: &str) -> Option<i64> {
    row.try_get::<Option<i64>, _>(col).ok().flatten()
}

fn get_opt_f64(row: &sqlx::sqlite::SqliteRow, col: &str) -> Option<f64> {
    row.try_get::<Option<f64>, _>(col).ok().flatten()
}

#[allow(clippy::too_many_lines)]
pub(super) async fn read_antennapod_backup(
    path: &Path,
    import_now_ms: i64,
) -> Result<ParsedAntennaPodBackup, ImportAntennaPodError> {
    let meta = tokio::fs::metadata(path).await.map_err(|e| {
        ImportAntennaPodError::InvalidBackup(format!("Cannot read backup file: {e}"))
    })?;
    let total_bytes = meta.len();
    let mut header = [0_u8; 64];
    let mut file = tokio::fs::File::open(path).await.map_err(|e| {
        ImportAntennaPodError::InvalidBackup(format!("Cannot open backup file: {e}"))
    })?;
    let read_n = file.read(&mut header).await.map_err(|e| {
        ImportAntennaPodError::InvalidBackup(format!("Cannot read backup header: {e}"))
    })?;
    validate_antennapod_db_header(&header[..read_n], total_bytes)
        .map_err(|e| ImportAntennaPodError::InvalidBackup(e.to_string()))?;

    let opts = SqliteConnectOptions::new().filename(path).read_only(true).immutable(true);
    let pool =
        SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.map_err(|e| {
            ImportAntennaPodError::InvalidBackup(format!("Invalid SQLite backup: {e}"))
        })?;

    let result = read_backup_tables(&pool, import_now_ms).await;
    pool.close().await;
    result
}

#[allow(clippy::too_many_lines)]
async fn read_backup_tables(
    pool: &sqlx::SqlitePool,
    import_now_ms: i64,
) -> Result<ParsedAntennaPodBackup, ImportAntennaPodError> {
    let feed_cols = table_columns(pool, "Feeds").await.map_err(map_read_err)?;
    let item_cols = table_columns(pool, "FeedItems").await.map_err(map_read_err)?;
    if feed_cols.is_empty() || item_cols.is_empty() {
        return Err(ImportAntennaPodError::InvalidBackup(
            "Not a valid AntennaPod backup: missing required Feeds or FeedItems table".to_owned(),
        ));
    }

    let media_cols = table_columns(pool, "FeedMedia").await.map_err(map_read_err)?;
    let chapter_cols = table_columns(pool, "SimpleChapters").await.map_err(map_read_err)?;
    let fav_cols = table_columns(pool, "Favorites").await.map_err(map_read_err)?;
    let queue_cols = table_columns(pool, "Queue").await.map_err(map_read_err)?;

    let mut warnings = Vec::new();

    // 1. Read Favorites & Queue first so we know user-touched feeds before mapping STATE_NOT_SUBSCRIBED
    let mut favorite_item_ids = Vec::new();
    let mut touched_feed_ids: HashSet<i64> = HashSet::new();
    if fav_cols.contains("feeditem") {
        let fav_sql = format!(
            "SELECT feeditem, {} FROM Favorites LIMIT {}",
            opt_col(&fav_cols, "feed"),
            MAX_ANTENNAPOD_ITEMS + 1
        );
        let fav_rows = sqlx::query(sqlx::AssertSqlSafe(fav_sql))
            .fetch_all(pool)
            .await
            .map_err(map_read_err)?;
        for row in fav_rows.into_iter().take(MAX_ANTENNAPOD_ITEMS) {
            if let Some(fi) = get_opt_i64(&row, "feeditem") {
                favorite_item_ids.push(fi);
            }
            if let Some(fid) = get_opt_i64(&row, "feed") {
                touched_feed_ids.insert(fid);
            }
        }
    }

    let mut queue_item_ids = Vec::new();
    if queue_cols.contains("feeditem") {
        let order_col = if queue_cols.contains("id") { "ORDER BY id ASC" } else { "" };
        let q_sql = format!(
            "SELECT feeditem, {} FROM Queue {order_col} LIMIT {}",
            opt_col(&queue_cols, "feed"),
            MAX_ANTENNAPOD_QUEUE_ITEMS + 1
        );
        let q_rows =
            sqlx::query(sqlx::AssertSqlSafe(q_sql)).fetch_all(pool).await.map_err(map_read_err)?;
        if q_rows.len() > MAX_ANTENNAPOD_QUEUE_ITEMS {
            warnings.push(format!(
                "Queue exceeded maximum of {MAX_ANTENNAPOD_QUEUE_ITEMS} items and was truncated"
            ));
        }
        for row in q_rows.into_iter().take(MAX_ANTENNAPOD_QUEUE_ITEMS) {
            if let Some(fi) = get_opt_i64(&row, "feeditem") {
                queue_item_ids.push(fi);
            }
            if let Some(fid) = get_opt_i64(&row, "feed") {
                touched_feed_ids.insert(fid);
            }
        }
    }

    // 2. Read FeedMedia
    let mut media_by_item: HashMap<i64, RawFeedMediaRow> = HashMap::new();
    let mut media_by_id: HashMap<i64, RawFeedMediaRow> = HashMap::new();
    if !media_cols.is_empty() {
        let media_sql = format!(
            "SELECT {id}, {feeditem}, {download_url}, {duration}, {position}, {filesize},
                    {mime_type}, {completion}, {last_played}, {played_dur}
             FROM FeedMedia
             LIMIT {limit}",
            id = default_int_col(&media_cols, "id", 0),
            feeditem = opt_col(&media_cols, "feeditem"),
            download_url = opt_col(&media_cols, "download_url"),
            duration = opt_col(&media_cols, "duration"),
            position = opt_col(&media_cols, "position"),
            filesize = opt_col(&media_cols, "filesize"),
            mime_type = opt_col(&media_cols, "mime_type"),
            completion = opt_col(&media_cols, "playback_completion_date"),
            last_played = opt_col(&media_cols, "last_played_time"),
            played_dur = opt_col(&media_cols, "played_duration"),
            limit = MAX_ANTENNAPOD_ITEMS + 1,
        );
        let media_rows = sqlx::query(sqlx::AssertSqlSafe(media_sql))
            .fetch_all(pool)
            .await
            .map_err(map_read_err)?;
        for row in media_rows.into_iter().take(MAX_ANTENNAPOD_ITEMS) {
            let m = RawFeedMediaRow {
                id: get_opt_i64(&row, "id").unwrap_or(0),
                feeditem: get_opt_i64(&row, "feeditem"),
                download_url: get_opt_string(&row, "download_url"),
                duration: get_opt_i64(&row, "duration"),
                position: get_opt_i64(&row, "position"),
                filesize: get_opt_i64(&row, "filesize"),
                mime_type: get_opt_string(&row, "mime_type"),
                playback_completion_date: get_opt_i64(&row, "playback_completion_date"),
                last_played_time: get_opt_i64(&row, "last_played_time"),
                played_duration: get_opt_i64(&row, "played_duration"),
            };
            if m.id > 0 {
                media_by_id.insert(m.id, m.clone());
            }
            if let Some(fi) = m.feeditem {
                media_by_item.entry(fi).or_insert(m);
            }
        }
    }

    // 3. Read SimpleChapters grouped by feeditem (bounded globally and per episode)
    let mut chapters_by_item: HashMap<i64, Vec<PodcastChapter>> = HashMap::new();
    if chapter_cols.contains("feeditem") && chapter_cols.contains("start") {
        let ch_order = if chapter_cols.contains("id") {
            "ORDER BY start ASC, id ASC"
        } else {
            "ORDER BY start ASC"
        };
        let ch_sql = format!(
            "SELECT feeditem, {title}, start, {link}, {image_url}
             FROM SimpleChapters
             {ch_order}
             LIMIT {limit}",
            title = opt_col(&chapter_cols, "title"),
            link = opt_col(&chapter_cols, "link"),
            image_url = opt_col(&chapter_cols, "image_url"),
            limit = MAX_ANTENNAPOD_CHAPTERS + 1,
        );
        let ch_rows =
            sqlx::query(sqlx::AssertSqlSafe(ch_sql)).fetch_all(pool).await.map_err(map_read_err)?;
        if ch_rows.len() > MAX_ANTENNAPOD_CHAPTERS {
            warnings.push(format!(
                "Backup exceeded maximum of {MAX_ANTENNAPOD_CHAPTERS} chapters and was truncated"
            ));
        }
        for row in ch_rows.into_iter().take(MAX_ANTENNAPOD_CHAPTERS) {
            let Some(fi) = get_opt_i64(&row, "feeditem") else {
                continue;
            };
            let Some(start_ms) = get_opt_i64(&row, "start") else {
                continue;
            };
            let list = chapters_by_item.entry(fi).or_default();
            if list.len() >= MAX_ANTENNAPOD_CHAPTERS_PER_ITEM {
                continue;
            }
            let title = get_opt_string(&row, "title").unwrap_or_default();
            list.push(PodcastChapter {
                title,
                start_ms,
                link: get_opt_string(&row, "link"),
                image_url: get_opt_string(&row, "image_url"),
            });
        }
    }

    // 4. Read FeedItems and detect user-touched feeds (played or position > 0)
    let item_order = if item_cols.contains("id") { "ORDER BY id ASC" } else { "" };
    let item_sql = format!(
        "SELECT {id}, {feed}, {title}, {pubdate}, {read}, {link}, {description}, {media},
                {item_identifier}, {image_url}, {chapter_url}, {transcript_url}, {transcript_type}
         FROM FeedItems
         {item_order}
         LIMIT {limit}",
        id = default_int_col(&item_cols, "id", 0),
        feed = default_int_col(&item_cols, "feed", 0),
        title = opt_col(&item_cols, "title"),
        pubdate = opt_col(&item_cols, "pubdate"),
        read = default_int_col(&item_cols, "read", 0),
        link = opt_col(&item_cols, "link"),
        description = opt_col(&item_cols, "description"),
        media = opt_col(&item_cols, "media"),
        item_identifier = opt_col(&item_cols, "item_identifier"),
        image_url = opt_col(&item_cols, "image_url"),
        chapter_url = opt_col(&item_cols, "podcastindex_chapter_url"),
        transcript_url = opt_col(&item_cols, "podcastindex_transcript_url"),
        transcript_type = opt_col(&item_cols, "podcastindex_transcript_type"),
        limit = MAX_ANTENNAPOD_ITEMS + 1,
    );
    let item_rows =
        sqlx::query(sqlx::AssertSqlSafe(item_sql)).fetch_all(pool).await.map_err(map_read_err)?;
    if item_rows.len() > MAX_ANTENNAPOD_ITEMS {
        warnings.push(format!(
            "Backup exceeded maximum of {MAX_ANTENNAPOD_ITEMS} episodes and was truncated"
        ));
    }

    let fav_set: HashSet<i64> = favorite_item_ids.iter().copied().collect();
    let queue_set: HashSet<i64> = queue_item_ids.iter().copied().collect();

    let mut items = Vec::with_capacity(item_rows.len().min(MAX_ANTENNAPOD_ITEMS));
    for row in item_rows.into_iter().take(MAX_ANTENNAPOD_ITEMS) {
        let item_id = get_opt_i64(&row, "id").unwrap_or(0);
        let feed_id = get_opt_i64(&row, "feed").unwrap_or(0);
        let read = get_opt_i64(&row, "read").unwrap_or(0);
        let media_fk = get_opt_i64(&row, "media");
        let media =
            media_by_item.get(&item_id).or_else(|| media_fk.and_then(|mid| media_by_id.get(&mid)));

        let has_progress = media.and_then(|m| m.position).is_some_and(|p| p > 0);
        if read == 1 || has_progress || fav_set.contains(&item_id) || queue_set.contains(&item_id) {
            touched_feed_ids.insert(feed_id);
        }

        let chapters = chapters_by_item.remove(&item_id).unwrap_or_default();
        items.push(ParsedAntennaPodItemRow {
            id: item_id,
            feed_id,
            raw: RawAntennaPodEpisode {
                title: get_opt_string(&row, "title"),
                pub_date_ms: get_opt_i64(&row, "pubdate"),
                read,
                in_queue: queue_set.contains(&item_id),
                is_shared_link: false,
                link: get_opt_string(&row, "link"),
                description: get_opt_string(&row, "description"),
                item_identifier: get_opt_string(&row, "item_identifier"),
                image_url: get_opt_string(&row, "image_url"),
                podcastindex_chapter_url: get_opt_string(&row, "podcastindex_chapter_url"),
                podcastindex_transcript_url: get_opt_string(&row, "podcastindex_transcript_url"),
                podcastindex_transcript_type: get_opt_string(&row, "podcastindex_transcript_type"),
                media_download_url: media.and_then(|m| m.download_url.clone()),
                media_duration_ms: media.and_then(|m| m.duration),
                media_position_ms: media.and_then(|m| m.position),
                media_filesize: media.and_then(|m| m.filesize),
                media_mime_type: media.and_then(|m| m.mime_type.clone()),
                media_playback_completion_ms: media.and_then(|m| m.playback_completion_date),
                media_last_played_ms: media.and_then(|m| m.last_played_time),
                media_played_duration_ms: media.and_then(|m| m.played_duration),
                chapters,
                fallback_author: None,
                fallback_thumbnail_url: None,
                import_now_ms,
            },
        });
    }

    // 5. Read Feeds
    let feed_order = if feed_cols.contains("id") { "ORDER BY id ASC" } else { "" };
    let feed_sql = format!(
        "SELECT {id}, {title}, {custom_title}, {download_url}, {link}, {description},
                {language}, {author}, {image_url}, {username}, {password},
                {auto_download}, {include_filter}, {exclude_filter}, {min_dur},
                {keep_updated}, {speed}, {skip_intro}, {skip_ending},
                {new_ep_action}, {skip_silence}, {volume_adaption}, {tags}, {state}
         FROM Feeds
         {feed_order}
         LIMIT {limit}",
        id = default_int_col(&feed_cols, "id", 0),
        title = opt_col(&feed_cols, "title"),
        custom_title = opt_col(&feed_cols, "custom_title"),
        download_url = opt_col(&feed_cols, "download_url"),
        link = opt_col(&feed_cols, "link"),
        description = opt_col(&feed_cols, "description"),
        language = opt_col(&feed_cols, "language"),
        author = opt_col(&feed_cols, "author"),
        image_url = opt_col(&feed_cols, "image_url"),
        username = opt_col(&feed_cols, "username"),
        password = opt_col(&feed_cols, "password"),
        auto_download = default_int_col(&feed_cols, "auto_download", 0),
        include_filter = opt_col(&feed_cols, "include_filter"),
        exclude_filter = opt_col(&feed_cols, "exclude_filter"),
        min_dur = opt_col(&feed_cols, "minimal_duration_filter"),
        keep_updated = default_int_col(&feed_cols, "keep_updated", 1),
        speed = opt_col(&feed_cols, "feed_playback_speed"),
        skip_intro = default_int_col(&feed_cols, "feed_skip_intro", 0),
        skip_ending = default_int_col(&feed_cols, "feed_skip_ending", 0),
        new_ep_action = default_int_col(&feed_cols, "new_episodes_action", 0),
        skip_silence = opt_col(&feed_cols, "feed_skip_silence"),
        volume_adaption = opt_col(&feed_cols, "feed_volume_adaption"),
        tags = opt_col(&feed_cols, "tags"),
        state = default_int_col(&feed_cols, "state", 0),
        limit = MAX_ANTENNAPOD_FEEDS + 1,
    );
    let feed_rows =
        sqlx::query(sqlx::AssertSqlSafe(feed_sql)).fetch_all(pool).await.map_err(map_read_err)?;
    if feed_rows.len() > MAX_ANTENNAPOD_FEEDS {
        warnings.push(format!(
            "Backup exceeded maximum of {MAX_ANTENNAPOD_FEEDS} feeds and was truncated"
        ));
    }

    let mut feeds = Vec::with_capacity(feed_rows.len().min(MAX_ANTENNAPOD_FEEDS));
    for row in feed_rows.into_iter().take(MAX_ANTENNAPOD_FEEDS) {
        let feed_id = get_opt_i64(&row, "id").unwrap_or(0);
        feeds.push(ParsedAntennaPodFeedRow {
            id: feed_id,
            raw: RawAntennaPodFeed {
                title: get_opt_string(&row, "title"),
                custom_title: get_opt_string(&row, "custom_title"),
                download_url: get_opt_string(&row, "download_url"),
                link: get_opt_string(&row, "link"),
                description: get_opt_string(&row, "description"),
                language: get_opt_string(&row, "language"),
                author: get_opt_string(&row, "author"),
                image_url: get_opt_string(&row, "image_url"),
                username: get_opt_string(&row, "username"),
                password: get_opt_string(&row, "password"),
                auto_download: get_opt_i64(&row, "auto_download").unwrap_or(0),
                include_filter: get_opt_string(&row, "include_filter"),
                exclude_filter: get_opt_string(&row, "exclude_filter"),
                minimal_duration_filter: get_opt_i64(&row, "minimal_duration_filter"),
                keep_updated: get_opt_i64(&row, "keep_updated").unwrap_or(1),
                feed_playback_speed: get_opt_f64(&row, "feed_playback_speed"),
                feed_skip_intro: get_opt_i64(&row, "feed_skip_intro").unwrap_or(0),
                feed_skip_ending: get_opt_i64(&row, "feed_skip_ending").unwrap_or(0),
                new_episodes_action: get_opt_i64(&row, "new_episodes_action").unwrap_or(0),
                feed_skip_silence: get_opt_i64(&row, "feed_skip_silence"),
                feed_volume_adaption: get_opt_i64(&row, "feed_volume_adaption"),
                tags: get_opt_string(&row, "tags"),
                state: get_opt_i64(&row, "state").unwrap_or(0),
                has_user_touched_episodes: touched_feed_ids.contains(&feed_id),
            },
        });
    }

    Ok(ParsedAntennaPodBackup { feeds, items, favorite_item_ids, queue_item_ids, warnings })
}

#[allow(clippy::needless_pass_by_value)]
fn map_read_err(err: sqlx::Error) -> ImportAntennaPodError {
    ImportAntennaPodError::InvalidBackup(format!(
        "Failed reading AntennaPod SQLite database: {err}"
    ))
}
