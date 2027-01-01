use std::{
    collections::{HashMap, HashSet},
    path::Path,
    time::{Duration, Instant},
};

use futures_util::TryStreamExt as _;
use roche_core::feeds::{
    MAX_ANTENNAPOD_CHAPTERS, MAX_ANTENNAPOD_CHAPTERS_PER_ITEM, MAX_ANTENNAPOD_FEED_DESC_CHARS,
    MAX_ANTENNAPOD_FEEDS, MAX_ANTENNAPOD_ITEM_DESC_CHARS, MAX_ANTENNAPOD_ITEMS,
    MAX_ANTENNAPOD_QUEUE_ITEMS, MAX_ANTENNAPOD_SCHEMA_SQL_CHARS, MAX_ANTENNAPOD_SHORT_TEXT_CHARS,
    MAX_ANTENNAPOD_TINY_TEXT_CHARS, MAX_ANTENNAPOD_TOTAL_TEXT_BYTES, MAX_ANTENNAPOD_URL_CHARS,
    PodcastChapter, RawAntennaPodEpisode, RawAntennaPodFeed, is_plain_sqlite_table_ddl,
    validate_antennapod_db_header,
};
use sqlx::{
    Row,
    sqlite::{SqliteConnectOptions, SqlitePoolOptions},
};
use tokio::io::AsyncReadExt;

use super::ImportAntennaPodError;

const ANTENNAPOD_READ_TIMEOUT: Duration = Duration::from_secs(60);
const MAX_SCHEMA_OBJECTS: usize = 1_024;
const DEADLINE_CHECK_ROW_MASK: usize = 0x3ff;
const TARGET_TABLES: [&str; 6] =
    ["feeds", "feeditems", "feedmedia", "simplechapters", "favorites", "queue"];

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

struct TableSchema {
    cols: HashSet<String>,
    has_rowid_primary_key_id: bool,
}

impl TableSchema {
    fn is_empty(&self) -> bool {
        self.cols.is_empty()
    }

    fn contains(&self, col: &str) -> bool {
        self.cols.contains(col)
    }

    fn order_by_id_clause(&self, table: &str) -> String {
        if self.has_rowid_primary_key_id {
            format!("ORDER BY {table}.id ASC")
        } else {
            String::new()
        }
    }
}

struct IndexedChapter {
    chapter_id: i64,
    chapter: PodcastChapter,
}

struct ReadBudget {
    remaining_text_bytes: usize,
    deadline: Instant,
    rows_scanned: usize,
}

impl ReadBudget {
    fn new(max_text_bytes: usize, timeout: Duration) -> Self {
        Self {
            remaining_text_bytes: max_text_bytes,
            deadline: Instant::now() + timeout,
            rows_scanned: 0,
        }
    }

    fn check_row(&mut self) -> Result<(), ImportAntennaPodError> {
        self.rows_scanned = self.rows_scanned.saturating_add(1);
        if (self.rows_scanned & DEADLINE_CHECK_ROW_MASK) == 0 && Instant::now() > self.deadline {
            return Err(ImportAntennaPodError::InvalidBackup(
                "AntennaPod backup read exceeded maximum allowed time".to_owned(),
            ));
        }
        Ok(())
    }

    fn account_bytes(&mut self, byte_len: usize) -> Result<(), ImportAntennaPodError> {
        if byte_len > self.remaining_text_bytes {
            return Err(ImportAntennaPodError::InvalidBackup(
                "AntennaPod backup exceeded maximum allowed text payload size".to_owned(),
            ));
        }
        self.remaining_text_bytes -= byte_len;
        Ok(())
    }

    fn account_text(
        &mut self,
        value: Option<String>,
    ) -> Result<Option<String>, ImportAntennaPodError> {
        if let Some(ref s) = value {
            self.account_bytes(s.len())?;
        }
        Ok(value)
    }
}

fn opt_text_col(cols: &HashSet<String>, col: &str, max_chars: usize) -> String {
    if cols.contains(col) {
        format!(
            "CASE WHEN typeof({col}) = 'text' THEN substr({col}, 1, {max_chars}) \
             WHEN typeof({col}) IN ('integer', 'real') THEN CAST({col} AS TEXT) \
             ELSE NULL END AS {col}"
        )
    } else {
        format!("NULL AS {col}")
    }
}

fn opt_int_col(cols: &HashSet<String>, col: &str) -> String {
    if cols.contains(col) {
        format!("CASE WHEN typeof({col}) = 'integer' THEN {col} ELSE NULL END AS {col}")
    } else {
        format!("NULL AS {col}")
    }
}

fn default_int_col(cols: &HashSet<String>, col: &str, default_val: i64) -> String {
    if cols.contains(col) {
        format!("CASE WHEN typeof({col}) = 'integer' THEN {col} ELSE {default_val} END AS {col}")
    } else {
        format!("{default_val} AS {col}")
    }
}

fn opt_real_col(cols: &HashSet<String>, col: &str) -> String {
    if cols.contains(col) {
        format!(
            "CASE WHEN typeof({col}) IN ('real', 'integer') THEN CAST({col} AS REAL) \
             ELSE NULL END AS {col}"
        )
    } else {
        format!("NULL AS {col}")
    }
}

fn get_opt_string(
    row: &sqlx::sqlite::SqliteRow,
    col: &str,
    budget: &mut ReadBudget,
) -> Result<Option<String>, ImportAntennaPodError> {
    budget.account_text(row.try_get::<Option<String>, _>(col).ok().flatten())
}

fn get_opt_i64(row: &sqlx::sqlite::SqliteRow, col: &str) -> Option<i64> {
    row.try_get::<Option<i64>, _>(col).ok().flatten()
}

fn get_opt_f64(row: &sqlx::sqlite::SqliteRow, col: &str) -> Option<f64> {
    row.try_get::<Option<f64>, _>(col).ok().flatten()
}

async fn validate_sqlite_geometry_and_schema(
    pool: &sqlx::SqlitePool,
    total_bytes: u64,
    budget: &mut ReadBudget,
) -> Result<HashSet<String>, ImportAntennaPodError> {
    let page_size: i64 =
        sqlx::query_scalar("PRAGMA page_size").fetch_one(pool).await.map_err(map_read_err)?;
    let page_count: i64 =
        sqlx::query_scalar("PRAGMA page_count").fetch_one(pool).await.map_err(map_read_err)?;
    let (Ok(ps), Ok(pc)) = (u64::try_from(page_size), u64::try_from(page_count)) else {
        return Err(ImportAntennaPodError::InvalidBackup(
            "Invalid SQLite backup: malformed page geometry".to_owned(),
        ));
    };
    if ps == 0 || pc == 0 || u128::from(ps) * u128::from(pc) > u128::from(total_bytes) {
        return Err(ImportAntennaPodError::InvalidBackup(
            "Invalid SQLite backup: page geometry exceeds file size".to_owned(),
        ));
    }

    let schema_sql = format!(
        "SELECT \
            CASE WHEN typeof(type) = 'text' THEN substr(type, 1, 64) ELSE '' END AS type, \
            CASE WHEN typeof(name) = 'text' THEN substr(name, 1, 256) ELSE '' END AS name, \
            typeof(sql) AS sql_type, \
            CASE WHEN typeof(sql) = 'text' THEN length(sql) ELSE 0 END AS sql_len, \
            CASE WHEN typeof(sql) = 'text' AND length(sql) <= {MAX_ANTENNAPOD_SCHEMA_SQL_CHARS} \
                 THEN sql ELSE NULL END AS sql \
         FROM sqlite_master LIMIT {}",
        MAX_SCHEMA_OBJECTS + 1
    );
    let mut present_tables = HashSet::new();
    let mut seen = 0usize;
    {
        let mut rows = sqlx::query(sqlx::AssertSqlSafe(schema_sql)).fetch(pool);
        while let Some(row) = rows.try_next().await.map_err(map_read_err)? {
            budget.check_row()?;
            seen += 1;
            if seen > MAX_SCHEMA_OBJECTS {
                return Err(ImportAntennaPodError::InvalidBackup(
                    "Invalid AntennaPod backup: schema exceeds maximum allowed object count"
                        .to_owned(),
                ));
            }
            let sql_type: String = row.try_get("sql_type").unwrap_or_default();
            if sql_type != "text" && sql_type != "null" {
                return Err(ImportAntennaPodError::InvalidBackup(
                    "Invalid AntennaPod backup: malformed sqlite_master SQL entry".to_owned(),
                ));
            }
            let sql_len = row.try_get::<Option<i64>, _>("sql_len").ok().flatten().unwrap_or(0);
            if sql_len < 0
                || usize::try_from(sql_len)
                    .ok()
                    .is_none_or(|len| len > MAX_ANTENNAPOD_SCHEMA_SQL_CHARS)
            {
                return Err(ImportAntennaPodError::InvalidBackup(
                    "Invalid AntennaPod backup: schema DDL exceeds maximum allowed length"
                        .to_owned(),
                ));
            }

            let obj_type = get_opt_string(&row, "type", budget)?.unwrap_or_default();
            let obj_name = get_opt_string(&row, "name", budget)?.unwrap_or_default();
            let obj_sql = get_opt_string(&row, "sql", budget)?;
            let lower_type = obj_type.to_ascii_lowercase();
            let lower_name = obj_name.to_ascii_lowercase();

            if TARGET_TABLES.contains(&lower_name.as_str()) {
                if lower_type != "table" {
                    return Err(ImportAntennaPodError::InvalidBackup(format!(
                        "Invalid AntennaPod backup: '{obj_name}' must be a plain table, not '{obj_type}'"
                    )));
                }
                if !obj_sql.as_deref().is_some_and(is_plain_sqlite_table_ddl) {
                    return Err(ImportAntennaPodError::InvalidBackup(format!(
                        "Invalid AntennaPod backup: '{obj_name}' must be a plain SQLite table"
                    )));
                }
                present_tables.insert(lower_name);
            } else if lower_type == "table"
                && !obj_sql.as_deref().is_some_and(is_plain_sqlite_table_ddl)
            {
                return Err(ImportAntennaPodError::InvalidBackup(format!(
                    "Invalid AntennaPod backup: unsupported virtual table '{obj_name}'"
                )));
            }
        }
    }

    if !present_tables.contains("feeds") || !present_tables.contains("feeditems") {
        return Err(ImportAntennaPodError::InvalidBackup(
            "Not a valid AntennaPod backup: missing required Feeds or FeedItems table".to_owned(),
        ));
    }

    Ok(present_tables)
}

async fn inspect_and_verify_target_table(
    pool: &sqlx::SqlitePool,
    present_tables: &HashSet<String>,
    table: &str,
) -> Result<TableSchema, ImportAntennaPodError> {
    if !present_tables.contains(&table.to_ascii_lowercase()) {
        return Ok(TableSchema { cols: HashSet::new(), has_rowid_primary_key_id: false });
    }
    // Table names are compile-time constants verified as plain base tables in `sqlite_master`.
    let sql = format!("PRAGMA table_xinfo(\"{table}\")");
    let rows = sqlx::query(sqlx::AssertSqlSafe(sql)).fetch_all(pool).await.map_err(map_read_err)?;
    let mut cols = HashSet::with_capacity(rows.len());
    let mut pk_count = 0usize;
    let mut pk_is_integer_id = false;
    for row in rows {
        let hidden = row.try_get::<Option<i64>, _>("hidden").ok().flatten().unwrap_or(1);
        if hidden != 0 {
            return Err(ImportAntennaPodError::InvalidBackup(format!(
                "Invalid AntennaPod backup: table '{table}' contains unsupported generated or hidden columns"
            )));
        }
        let Ok(name) = row.try_get::<String, _>("name") else {
            continue;
        };
        let lower_name = name.to_ascii_lowercase();
        let pk = row.try_get::<Option<i64>, _>("pk").ok().flatten().unwrap_or(0);
        if pk > 0 {
            pk_count += 1;
            let col_type =
                row.try_get::<Option<String>, _>("type").ok().flatten().unwrap_or_default();
            pk_is_integer_id =
                pk == 1 && lower_name == "id" && col_type.trim().eq_ignore_ascii_case("integer");
        }
        cols.insert(lower_name);
    }

    let mut has_rowid_primary_key_id = pk_count == 1 && pk_is_integer_id;
    if has_rowid_primary_key_id {
        let idx_sql = format!("PRAGMA index_list(\"{table}\")");
        let idx_rows = sqlx::query(sqlx::AssertSqlSafe(idx_sql))
            .fetch_all(pool)
            .await
            .map_err(map_read_err)?;
        for idx_row in idx_rows {
            let origin =
                idx_row.try_get::<Option<String>, _>("origin").ok().flatten().unwrap_or_default();
            if origin.eq_ignore_ascii_case("pk") {
                has_rowid_primary_key_id = false;
                break;
            }
        }
    }

    // Run per-table quick_check ONLY after table_xinfo confirms no generated/hidden columns,
    // streaming at most 2 rows so corrupted tables fail immediately with O(1) memory.
    let check_sql = format!("PRAGMA quick_check(\"{table}\")");
    let is_ok = {
        let mut check_rows =
            sqlx::query_scalar::<_, String>(sqlx::AssertSqlSafe(check_sql)).fetch(pool);
        match check_rows.try_next().await.map_err(map_read_err)? {
            Some(ref msg) if msg == "ok" => {
                check_rows.try_next().await.map_err(map_read_err)?.is_none()
            }
            _ => false,
        }
    };
    if !is_ok {
        return Err(ImportAntennaPodError::InvalidBackup(format!(
            "Invalid AntennaPod backup: SQLite integrity check failed for table '{table}'"
        )));
    }

    Ok(TableSchema { cols, has_rowid_primary_key_id })
}

pub(super) async fn read_antennapod_backup(
    path: &Path,
    import_now_ms: i64,
) -> Result<ParsedAntennaPodBackup, ImportAntennaPodError> {
    read_antennapod_backup_with_limits(
        path,
        import_now_ms,
        MAX_ANTENNAPOD_TOTAL_TEXT_BYTES,
        ANTENNAPOD_READ_TIMEOUT,
    )
    .await
}

pub(super) async fn read_antennapod_backup_with_limits(
    path: &Path,
    import_now_ms: i64,
    max_text_bytes: usize,
    read_timeout: Duration,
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

    let opts = SqliteConnectOptions::new()
        .filename(path)
        .read_only(true)
        .immutable(true)
        .pragma("trusted_schema", "OFF")
        .pragma("query_only", "ON")
        .pragma("cell_size_check", "ON")
        .pragma("ignore_check_constraints", "ON");
    let pool =
        SqlitePoolOptions::new().max_connections(1).connect_with(opts).await.map_err(|e| {
            ImportAntennaPodError::InvalidBackup(format!("Invalid SQLite backup: {e}"))
        })?;

    let mut budget = ReadBudget::new(max_text_bytes, read_timeout);
    let result = read_backup_tables(&pool, total_bytes, import_now_ms, &mut budget).await;
    pool.close().await;
    result
}

async fn read_backup_tables(
    pool: &sqlx::SqlitePool,
    total_bytes: u64,
    import_now_ms: i64,
    budget: &mut ReadBudget,
) -> Result<ParsedAntennaPodBackup, ImportAntennaPodError> {
    let present_tables = validate_sqlite_geometry_and_schema(pool, total_bytes, budget).await?;

    let feed_schema = inspect_and_verify_target_table(pool, &present_tables, "Feeds").await?;
    let item_schema = inspect_and_verify_target_table(pool, &present_tables, "FeedItems").await?;
    if feed_schema.is_empty() || item_schema.is_empty() {
        return Err(ImportAntennaPodError::InvalidBackup(
            "Not a valid AntennaPod backup: missing required Feeds or FeedItems table".to_owned(),
        ));
    }
    let media_schema = inspect_and_verify_target_table(pool, &present_tables, "FeedMedia").await?;
    let chapter_schema =
        inspect_and_verify_target_table(pool, &present_tables, "SimpleChapters").await?;
    let fav_schema = inspect_and_verify_target_table(pool, &present_tables, "Favorites").await?;
    let queue_schema = inspect_and_verify_target_table(pool, &present_tables, "Queue").await?;

    let mut warnings = Vec::new();
    let mut touched_feed_ids: HashSet<i64> = HashSet::new();

    let favorite_item_ids =
        read_favorites(pool, &fav_schema.cols, &mut touched_feed_ids, &mut warnings, budget)
            .await?;
    let queue_item_ids =
        read_queue(pool, &queue_schema, &mut touched_feed_ids, &mut warnings, budget).await?;
    let (media_by_item, media_by_id) =
        read_feed_media(pool, &media_schema, &mut warnings, budget).await?;
    let mut chapters_by_item =
        read_simple_chapters(pool, &chapter_schema, &mut warnings, budget).await?;
    let items = read_feed_items(
        pool,
        &item_schema,
        &favorite_item_ids,
        &queue_item_ids,
        &media_by_item,
        &media_by_id,
        &mut chapters_by_item,
        &mut touched_feed_ids,
        &mut warnings,
        import_now_ms,
        budget,
    )
    .await?;
    let feeds = read_feeds(pool, &feed_schema, &touched_feed_ids, &mut warnings, budget).await?;

    // Account for feed-level fallback author/thumbnail strings that `prepare_backup_sync`
    // clones onto each episode belonging to a feed.
    let feed_fallback_bytes: HashMap<i64, usize> = feeds
        .iter()
        .map(|f| {
            let bytes = f
                .raw
                .author
                .as_deref()
                .map_or(0, str::len)
                .saturating_add(f.raw.image_url.as_deref().map_or(0, str::len));
            (f.id, bytes)
        })
        .collect();
    for item in &items {
        if let Some(&bytes) = feed_fallback_bytes.get(&item.feed_id) {
            budget.account_bytes(bytes)?;
        }
    }

    Ok(ParsedAntennaPodBackup { feeds, items, favorite_item_ids, queue_item_ids, warnings })
}

async fn read_favorites(
    pool: &sqlx::SqlitePool,
    fav_cols: &HashSet<String>,
    touched_feed_ids: &mut HashSet<i64>,
    warnings: &mut Vec<String>,
    budget: &mut ReadBudget,
) -> Result<Vec<i64>, ImportAntennaPodError> {
    if !fav_cols.contains("feeditem") {
        return Ok(Vec::new());
    }
    let fav_sql = format!(
        "SELECT {}, {} FROM Favorites NOT INDEXED LIMIT {}",
        opt_int_col(fav_cols, "feeditem"),
        opt_int_col(fav_cols, "feed"),
        MAX_ANTENNAPOD_ITEMS + 1
    );
    let mut favorite_item_ids = Vec::new();
    let mut rows = sqlx::query(sqlx::AssertSqlSafe(fav_sql)).fetch(pool);
    let mut seen = 0usize;
    while let Some(row) = rows.try_next().await.map_err(map_read_err)? {
        budget.check_row()?;
        seen += 1;
        if seen > MAX_ANTENNAPOD_ITEMS {
            warnings.push(format!(
                "Favorites exceeded maximum of {MAX_ANTENNAPOD_ITEMS} rows and were truncated"
            ));
            break;
        }
        if let Some(fi) = get_opt_i64(&row, "feeditem") {
            favorite_item_ids.push(fi);
        }
        if let Some(fid) = get_opt_i64(&row, "feed") {
            touched_feed_ids.insert(fid);
        }
    }
    Ok(favorite_item_ids)
}

async fn read_queue(
    pool: &sqlx::SqlitePool,
    queue_schema: &TableSchema,
    touched_feed_ids: &mut HashSet<i64>,
    warnings: &mut Vec<String>,
    budget: &mut ReadBudget,
) -> Result<Vec<i64>, ImportAntennaPodError> {
    if !queue_schema.contains("feeditem") {
        return Ok(Vec::new());
    }
    let order_col = queue_schema.order_by_id_clause("Queue");
    let sort_in_memory = !queue_schema.has_rowid_primary_key_id && queue_schema.contains("id");
    let q_sql = format!(
        "SELECT {}, {}, {} FROM Queue NOT INDEXED {order_col} LIMIT {}",
        opt_int_col(&queue_schema.cols, "id"),
        opt_int_col(&queue_schema.cols, "feeditem"),
        opt_int_col(&queue_schema.cols, "feed"),
        MAX_ANTENNAPOD_QUEUE_ITEMS + 1
    );
    let mut queue_rows: Vec<(Option<i64>, usize, i64)> = Vec::new();
    let mut rows = sqlx::query(sqlx::AssertSqlSafe(q_sql)).fetch(pool);
    let mut seen = 0usize;
    while let Some(row) = rows.try_next().await.map_err(map_read_err)? {
        budget.check_row()?;
        seen += 1;
        if seen > MAX_ANTENNAPOD_QUEUE_ITEMS {
            warnings.push(format!(
                "Queue exceeded maximum of {MAX_ANTENNAPOD_QUEUE_ITEMS} items and was truncated"
            ));
            break;
        }
        if let Some(fi) = get_opt_i64(&row, "feeditem") {
            queue_rows.push((get_opt_i64(&row, "id"), seen, fi));
        }
        if let Some(fid) = get_opt_i64(&row, "feed") {
            touched_feed_ids.insert(fid);
        }
    }
    drop(rows);
    if sort_in_memory {
        queue_rows.sort_by_key(|&(id, seq, _)| (id, seq));
    }
    Ok(queue_rows.into_iter().map(|(_, _, fi)| fi).collect())
}

async fn read_feed_media(
    pool: &sqlx::SqlitePool,
    media_schema: &TableSchema,
    warnings: &mut Vec<String>,
    budget: &mut ReadBudget,
) -> Result<(HashMap<i64, RawFeedMediaRow>, HashMap<i64, RawFeedMediaRow>), ImportAntennaPodError> {
    let mut media_by_item = HashMap::new();
    let mut media_by_id = HashMap::new();
    let media_cols = &media_schema.cols;
    if media_cols.is_empty() {
        return Ok((media_by_item, media_by_id));
    }
    let media_order = media_schema.order_by_id_clause("FeedMedia");
    let media_sql = format!(
        "SELECT {id}, {feeditem}, {download_url}, {duration}, {position}, {filesize},
                {mime_type}, {completion}, {last_played}, {played_dur}
         FROM FeedMedia NOT INDEXED
         {media_order}
         LIMIT {limit}",
        id = default_int_col(media_cols, "id", 0),
        feeditem = opt_int_col(media_cols, "feeditem"),
        download_url = opt_text_col(media_cols, "download_url", MAX_ANTENNAPOD_URL_CHARS),
        duration = opt_int_col(media_cols, "duration"),
        position = opt_int_col(media_cols, "position"),
        filesize = opt_int_col(media_cols, "filesize"),
        mime_type = opt_text_col(media_cols, "mime_type", MAX_ANTENNAPOD_TINY_TEXT_CHARS),
        completion = opt_int_col(media_cols, "playback_completion_date"),
        last_played = opt_int_col(media_cols, "last_played_time"),
        played_dur = opt_int_col(media_cols, "played_duration"),
        limit = MAX_ANTENNAPOD_ITEMS + 1,
    );
    let mut rows = sqlx::query(sqlx::AssertSqlSafe(media_sql)).fetch(pool);
    let mut seen = 0usize;
    while let Some(row) = rows.try_next().await.map_err(map_read_err)? {
        budget.check_row()?;
        seen += 1;
        if seen > MAX_ANTENNAPOD_ITEMS {
            warnings.push(format!(
                "FeedMedia exceeded maximum of {MAX_ANTENNAPOD_ITEMS} rows and was truncated"
            ));
            break;
        }
        let m = RawFeedMediaRow {
            id: get_opt_i64(&row, "id").unwrap_or(0),
            feeditem: get_opt_i64(&row, "feeditem"),
            download_url: get_opt_string(&row, "download_url", budget)?,
            duration: get_opt_i64(&row, "duration"),
            position: get_opt_i64(&row, "position"),
            filesize: get_opt_i64(&row, "filesize"),
            mime_type: get_opt_string(&row, "mime_type", budget)?,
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
    Ok((media_by_item, media_by_id))
}

fn compact_item_chapters(chapters: &mut Vec<IndexedChapter>) {
    chapters.retain(|c| {
        (0..=roche_core::feeds::MAX_CHAPTER_START_MS).contains(&c.chapter.start_ms)
            && c.chapter.title.chars().any(|ch| !ch.is_control() && !ch.is_whitespace())
    });
    chapters.sort_by_key(|c| (c.chapter.start_ms, c.chapter_id));
    chapters.dedup_by_key(|c| c.chapter.start_ms);
    chapters.truncate(MAX_ANTENNAPOD_CHAPTERS_PER_ITEM);
}

async fn read_simple_chapters(
    pool: &sqlx::SqlitePool,
    chapter_schema: &TableSchema,
    warnings: &mut Vec<String>,
    budget: &mut ReadBudget,
) -> Result<HashMap<i64, Vec<PodcastChapter>>, ImportAntennaPodError> {
    let mut raw_by_item: HashMap<i64, Vec<IndexedChapter>> = HashMap::new();
    if !chapter_schema.contains("feeditem") || !chapter_schema.contains("start") {
        return Ok(HashMap::new());
    }
    let ch_order = chapter_schema.order_by_id_clause("SimpleChapters");
    let ch_sql = format!(
        "SELECT {id}, {feeditem}, {title}, {start}, {link}, {image_url}
         FROM SimpleChapters NOT INDEXED
         {ch_order}
         LIMIT {limit}",
        id = opt_int_col(&chapter_schema.cols, "id"),
        feeditem = opt_int_col(&chapter_schema.cols, "feeditem"),
        title = opt_text_col(&chapter_schema.cols, "title", MAX_ANTENNAPOD_SHORT_TEXT_CHARS),
        start = opt_int_col(&chapter_schema.cols, "start"),
        link = opt_text_col(&chapter_schema.cols, "link", MAX_ANTENNAPOD_URL_CHARS),
        image_url = opt_text_col(&chapter_schema.cols, "image_url", MAX_ANTENNAPOD_URL_CHARS),
        limit = MAX_ANTENNAPOD_CHAPTERS + 1,
    );
    let mut rows = sqlx::query(sqlx::AssertSqlSafe(ch_sql)).fetch(pool);
    let mut seen = 0usize;
    while let Some(row) = rows.try_next().await.map_err(map_read_err)? {
        budget.check_row()?;
        seen += 1;
        if seen > MAX_ANTENNAPOD_CHAPTERS {
            warnings.push(format!(
                "Backup exceeded maximum of {MAX_ANTENNAPOD_CHAPTERS} chapters and was truncated"
            ));
            break;
        }
        let Some(fi) = get_opt_i64(&row, "feeditem") else {
            continue;
        };
        let Some(start_ms) = get_opt_i64(&row, "start") else {
            continue;
        };
        let chapter_id =
            get_opt_i64(&row, "id").unwrap_or_else(|| i64::try_from(seen).unwrap_or(i64::MAX));
        let title = get_opt_string(&row, "title", budget)?.unwrap_or_default();
        let link = get_opt_string(&row, "link", budget)?;
        let image_url = get_opt_string(&row, "image_url", budget)?;
        let list = raw_by_item.entry(fi).or_default();
        list.push(IndexedChapter {
            chapter_id,
            chapter: PodcastChapter { title, start_ms, link, image_url },
        });
        if list.len() >= MAX_ANTENNAPOD_CHAPTERS_PER_ITEM * 2 {
            compact_item_chapters(list);
        }
    }
    drop(rows);

    let mut chapters_by_item = HashMap::with_capacity(raw_by_item.len());
    for (fi, mut list) in raw_by_item {
        compact_item_chapters(&mut list);
        chapters_by_item.insert(fi, list.into_iter().map(|c| c.chapter).collect());
    }
    Ok(chapters_by_item)
}

#[expect(clippy::too_many_arguments)]
async fn read_feed_items(
    pool: &sqlx::SqlitePool,
    item_schema: &TableSchema,
    favorite_item_ids: &[i64],
    queue_item_ids: &[i64],
    media_by_item: &HashMap<i64, RawFeedMediaRow>,
    media_by_id: &HashMap<i64, RawFeedMediaRow>,
    chapters_by_item: &mut HashMap<i64, Vec<PodcastChapter>>,
    touched_feed_ids: &mut HashSet<i64>,
    warnings: &mut Vec<String>,
    import_now_ms: i64,
    budget: &mut ReadBudget,
) -> Result<Vec<ParsedAntennaPodItemRow>, ImportAntennaPodError> {
    let item_cols = &item_schema.cols;
    let item_order = item_schema.order_by_id_clause("FeedItems");
    let item_sql = format!(
        "SELECT {id}, {feed}, {title}, {pubdate}, {read}, {link}, {description}, {media},
                {item_identifier}, {image_url}, {chapter_url}, {transcript_url}, {transcript_type}
         FROM FeedItems NOT INDEXED
         {item_order}
         LIMIT {limit}",
        id = default_int_col(item_cols, "id", 0),
        feed = default_int_col(item_cols, "feed", 0),
        title = opt_text_col(item_cols, "title", MAX_ANTENNAPOD_SHORT_TEXT_CHARS),
        pubdate = opt_int_col(item_cols, "pubdate"),
        read = default_int_col(item_cols, "read", 0),
        link = opt_text_col(item_cols, "link", MAX_ANTENNAPOD_URL_CHARS),
        description = opt_text_col(item_cols, "description", MAX_ANTENNAPOD_ITEM_DESC_CHARS),
        media = opt_int_col(item_cols, "media"),
        item_identifier =
            opt_text_col(item_cols, "item_identifier", MAX_ANTENNAPOD_SHORT_TEXT_CHARS),
        image_url = opt_text_col(item_cols, "image_url", MAX_ANTENNAPOD_URL_CHARS),
        chapter_url = opt_text_col(item_cols, "podcastindex_chapter_url", MAX_ANTENNAPOD_URL_CHARS),
        transcript_url =
            opt_text_col(item_cols, "podcastindex_transcript_url", MAX_ANTENNAPOD_URL_CHARS),
        transcript_type =
            opt_text_col(item_cols, "podcastindex_transcript_type", MAX_ANTENNAPOD_TINY_TEXT_CHARS),
        limit = MAX_ANTENNAPOD_ITEMS + 1,
    );

    let fav_set: HashSet<i64> = favorite_item_ids.iter().copied().collect();
    let queue_set: HashSet<i64> = queue_item_ids.iter().copied().collect();
    let mut items = Vec::new();
    let mut rows = sqlx::query(sqlx::AssertSqlSafe(item_sql)).fetch(pool);
    let mut seen = 0usize;

    while let Some(row) = rows.try_next().await.map_err(map_read_err)? {
        budget.check_row()?;
        seen += 1;
        if seen > MAX_ANTENNAPOD_ITEMS {
            warnings.push(format!(
                "Backup exceeded maximum of {MAX_ANTENNAPOD_ITEMS} episodes and was truncated"
            ));
            break;
        }
        let item_id = get_opt_i64(&row, "id").unwrap_or(0);
        let feed_id = get_opt_i64(&row, "feed").unwrap_or(0);
        let read = get_opt_i64(&row, "read").unwrap_or(0);
        let media_fk = get_opt_i64(&row, "media");
        let media =
            media_fk.and_then(|mid| media_by_id.get(&mid)).or_else(|| media_by_item.get(&item_id));

        let has_progress = media.and_then(|m| m.position).is_some_and(|p| p > 0);
        if read == 1 || has_progress || fav_set.contains(&item_id) || queue_set.contains(&item_id) {
            touched_feed_ids.insert(feed_id);
        }

        let media_download_url = budget.account_text(media.and_then(|m| m.download_url.clone()))?;
        let media_mime_type = budget.account_text(media.and_then(|m| m.mime_type.clone()))?;
        let chapters = chapters_by_item.remove(&item_id).unwrap_or_default();
        items.push(ParsedAntennaPodItemRow {
            id: item_id,
            feed_id,
            raw: RawAntennaPodEpisode {
                title: get_opt_string(&row, "title", budget)?,
                pub_date_ms: get_opt_i64(&row, "pubdate"),
                read,
                in_queue: queue_set.contains(&item_id),
                is_shared_link: false,
                link: get_opt_string(&row, "link", budget)?,
                description: get_opt_string(&row, "description", budget)?,
                item_identifier: get_opt_string(&row, "item_identifier", budget)?,
                image_url: get_opt_string(&row, "image_url", budget)?,
                podcastindex_chapter_url: get_opt_string(&row, "podcastindex_chapter_url", budget)?,
                podcastindex_transcript_url: get_opt_string(
                    &row,
                    "podcastindex_transcript_url",
                    budget,
                )?,
                podcastindex_transcript_type: get_opt_string(
                    &row,
                    "podcastindex_transcript_type",
                    budget,
                )?,
                media_download_url,
                media_duration_ms: media.and_then(|m| m.duration),
                media_position_ms: media.and_then(|m| m.position),
                media_filesize: media.and_then(|m| m.filesize),
                media_mime_type,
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
    Ok(items)
}

async fn read_feeds(
    pool: &sqlx::SqlitePool,
    feed_schema: &TableSchema,
    touched_feed_ids: &HashSet<i64>,
    warnings: &mut Vec<String>,
    budget: &mut ReadBudget,
) -> Result<Vec<ParsedAntennaPodFeedRow>, ImportAntennaPodError> {
    let feed_cols = &feed_schema.cols;
    let feed_order = feed_schema.order_by_id_clause("Feeds");
    let feed_sql = format!(
        "SELECT {id}, {title}, {custom_title}, {download_url}, {link}, {description},
                {language}, {author}, {image_url}, {username}, {password},
                {auto_download}, {include_filter}, {exclude_filter}, {min_dur},
                {keep_updated}, {speed}, {skip_intro}, {skip_ending},
                {new_ep_action}, {skip_silence}, {volume_adaption}, {tags}, {state}
         FROM Feeds NOT INDEXED
         {feed_order}
         LIMIT {limit}",
        id = default_int_col(feed_cols, "id", 0),
        title = opt_text_col(feed_cols, "title", MAX_ANTENNAPOD_SHORT_TEXT_CHARS),
        custom_title = opt_text_col(feed_cols, "custom_title", MAX_ANTENNAPOD_SHORT_TEXT_CHARS),
        download_url = opt_text_col(feed_cols, "download_url", MAX_ANTENNAPOD_URL_CHARS),
        link = opt_text_col(feed_cols, "link", MAX_ANTENNAPOD_URL_CHARS),
        description = opt_text_col(feed_cols, "description", MAX_ANTENNAPOD_FEED_DESC_CHARS),
        language = opt_text_col(feed_cols, "language", MAX_ANTENNAPOD_TINY_TEXT_CHARS),
        author = opt_text_col(feed_cols, "author", MAX_ANTENNAPOD_SHORT_TEXT_CHARS),
        image_url = opt_text_col(feed_cols, "image_url", MAX_ANTENNAPOD_URL_CHARS),
        username = opt_text_col(feed_cols, "username", MAX_ANTENNAPOD_TINY_TEXT_CHARS),
        password = opt_text_col(feed_cols, "password", MAX_ANTENNAPOD_TINY_TEXT_CHARS),
        auto_download = default_int_col(feed_cols, "auto_download", 0),
        include_filter = opt_text_col(feed_cols, "include_filter", MAX_ANTENNAPOD_SHORT_TEXT_CHARS),
        exclude_filter = opt_text_col(feed_cols, "exclude_filter", MAX_ANTENNAPOD_SHORT_TEXT_CHARS),
        min_dur = opt_int_col(feed_cols, "minimal_duration_filter"),
        keep_updated = default_int_col(feed_cols, "keep_updated", 1),
        speed = opt_real_col(feed_cols, "feed_playback_speed"),
        skip_intro = default_int_col(feed_cols, "feed_skip_intro", 0),
        skip_ending = default_int_col(feed_cols, "feed_skip_ending", 0),
        new_ep_action = default_int_col(feed_cols, "new_episodes_action", 0),
        skip_silence = opt_int_col(feed_cols, "feed_skip_silence"),
        volume_adaption = opt_int_col(feed_cols, "feed_volume_adaption"),
        tags = opt_text_col(feed_cols, "tags", MAX_ANTENNAPOD_SHORT_TEXT_CHARS),
        state = default_int_col(feed_cols, "state", 0),
        limit = MAX_ANTENNAPOD_FEEDS + 1,
    );

    let mut feeds = Vec::new();
    let mut rows = sqlx::query(sqlx::AssertSqlSafe(feed_sql)).fetch(pool);
    let mut seen = 0usize;
    while let Some(row) = rows.try_next().await.map_err(map_read_err)? {
        budget.check_row()?;
        seen += 1;
        if seen > MAX_ANTENNAPOD_FEEDS {
            warnings.push(format!(
                "Backup exceeded maximum of {MAX_ANTENNAPOD_FEEDS} feeds and was truncated"
            ));
            break;
        }
        let feed_id = get_opt_i64(&row, "id").unwrap_or(0);
        feeds.push(ParsedAntennaPodFeedRow {
            id: feed_id,
            raw: RawAntennaPodFeed {
                title: get_opt_string(&row, "title", budget)?,
                custom_title: get_opt_string(&row, "custom_title", budget)?,
                download_url: get_opt_string(&row, "download_url", budget)?,
                link: get_opt_string(&row, "link", budget)?,
                description: get_opt_string(&row, "description", budget)?,
                language: get_opt_string(&row, "language", budget)?,
                author: get_opt_string(&row, "author", budget)?,
                image_url: get_opt_string(&row, "image_url", budget)?,
                username: get_opt_string(&row, "username", budget)?,
                password: get_opt_string(&row, "password", budget)?,
                auto_download: get_opt_i64(&row, "auto_download").unwrap_or(0),
                include_filter: get_opt_string(&row, "include_filter", budget)?,
                exclude_filter: get_opt_string(&row, "exclude_filter", budget)?,
                minimal_duration_filter: get_opt_i64(&row, "minimal_duration_filter"),
                keep_updated: get_opt_i64(&row, "keep_updated").unwrap_or(1),
                feed_playback_speed: get_opt_f64(&row, "feed_playback_speed"),
                feed_skip_intro: get_opt_i64(&row, "feed_skip_intro").unwrap_or(0),
                feed_skip_ending: get_opt_i64(&row, "feed_skip_ending").unwrap_or(0),
                new_episodes_action: get_opt_i64(&row, "new_episodes_action").unwrap_or(0),
                feed_skip_silence: get_opt_i64(&row, "feed_skip_silence"),
                feed_volume_adaption: get_opt_i64(&row, "feed_volume_adaption"),
                tags: get_opt_string(&row, "tags", budget)?,
                state: get_opt_i64(&row, "state").unwrap_or(0),
                has_user_touched_episodes: touched_feed_ids.contains(&feed_id),
            },
        });
    }
    Ok(feeds)
}

#[expect(clippy::needless_pass_by_value)]
fn map_read_err(err: sqlx::Error) -> ImportAntennaPodError {
    ImportAntennaPodError::InvalidBackup(format!(
        "Failed reading AntennaPod SQLite database: {err}"
    ))
}
