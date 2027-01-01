//! Tier 0 deterministic production-scale synthetic SQLite fixture generator for `roche-bench`.

use std::{
    fs,
    path::{Path, PathBuf},
    str::FromStr,
    time::Duration,
};

use anyhow::{Context, Result};
use roche_core::{
    UtcDateTime,
    identity::{STARRED_COLLECTION_ID, UP_NEXT_COLLECTION_ID, WANT_TO_READ_COLLECTION_ID},
};
use sqlx::{
    Connection as _, QueryBuilder, Sqlite, SqliteConnection,
    sqlite::{SqliteConnectOptions, SqlitePoolOptions},
};

use crate::db::{
    ContentType, Db, EntryKind, FeedType, content_codec::encode_content_html,
    verify_foreign_key_integrity,
};

/// Default deterministic PRNG seed (`"ROCHE_BE"` in ASCII).
pub const DEFAULT_SEED: u64 = 0x524F_4348_455F_4245;

/// Schema + fixture-layout cache key tag (bumped whenever migrations or distribution change).
pub const SERVER_FIXTURE_SCHEMA_TAG: &str = "m045_f1";

const BATCH_SIZE: usize = 400;
const BASE_EPOCH_SECS: i64 = 1_640_995_200; // 2022-01-01T00:00:00Z
const SPAN_SECS: i64 = 134_000_000; // ~4.25 years -> early 2026
const SEED_HLC: &str = "1743465600000-0000-bench";

const TAG_SPECS: [(&str, &str); 7] = [
    ("Essays", "#4A90D9"),
    ("Systems", "#3E8E6E"),
    ("Audio", "#B86B2B"),
    ("Papers", "#7A5CC7"),
    ("Cinema", "#C24B5B"),
    ("Science", "#2E86AB"),
    ("Longform", "#6B7B8C"),
];

const TOPIC_WORDS: [&str; 24] = [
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
];

const CREATOR_NAMES: [&str; 16] = [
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
];

/// Supported named scales or explicit numeric entry counts (`>= 100`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct BenchScale {
    entries: usize,
}

impl BenchScale {
    pub const SMALL: Self = Self { entries: 2_000 };
    pub const MEDIUM: Self = Self { entries: 25_000 };
    pub const PROD: Self = Self { entries: 110_000 };
    pub const XL: Self = Self { entries: 250_000 };

    #[must_use]
    pub const fn entries(self) -> usize {
        self.entries
    }

    #[must_use]
    pub fn label(self) -> String {
        match self.entries {
            2_000 => "small".to_owned(),
            25_000 => "medium".to_owned(),
            110_000 => "prod".to_owned(),
            250_000 => "xl".to_owned(),
            n => n.to_string(),
        }
    }
}

impl FromStr for BenchScale {
    type Err = String;

    fn from_str(raw: &str) -> std::result::Result<Self, Self::Err> {
        let trimmed = raw.trim().to_ascii_lowercase();
        match trimmed.as_str() {
            "small" => Ok(Self::SMALL),
            "medium" => Ok(Self::MEDIUM),
            "prod" => Ok(Self::PROD),
            "xl" => Ok(Self::XL),
            _ => {
                let n = trimmed.parse::<usize>().map_err(|_| {
                    format!(
                        "Invalid scale '{raw}': expected small, medium, prod, xl, or integer >= 100"
                    )
                })?;
                if n < 100 {
                    return Err(format!("Scale must be >= 100 entries (got {n})"));
                }
                Ok(Self { entries: n })
            }
        }
    }
}

/// Deterministic `SplitMix64` PRNG (identical algorithm in Rust and Kotlin).
#[derive(Debug, Clone, Copy)]
pub struct SplitMix64(u64);

impl SplitMix64 {
    #[must_use]
    pub const fn new(seed: u64) -> Self {
        Self(seed)
    }

    #[must_use]
    pub const fn next_u64(&mut self) -> u64 {
        self.0 = self.0.wrapping_add(0x9e37_79b9_7f4a_7c15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xbf58_476d_1ce4_e5b9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94d0_49bb_1331_11eb);
        z ^ (z >> 31)
    }

    #[must_use]
    pub const fn next_usize(&mut self, bound: usize) -> usize {
        if bound <= 1 {
            return 0;
        }
        #[expect(clippy::cast_possible_truncation)]
        let idx = (self.next_u64() % (bound as u64)) as usize;
        idx
    }

    #[must_use]
    pub const fn next_bps(&mut self) -> u32 {
        (self.next_u64() % 10_000) as u32
    }
}

/// Deterministic fixture metadata discovered from an opened benchmark database.
#[derive(Debug, Clone)]
pub struct FixtureHandles {
    pub scale_entries: usize,
    pub total_entries: i64,
    pub feed_count: i64,
    pub tag_count: i64,
    pub consumption_log_count: i64,
    pub rebroadcast_count: i64,
    pub simulcast_count: i64,
    pub comparison_count: i64,
    pub primary_feed_id: String,
    pub primary_tag_id: String,
    pub ranking_item_ids: Vec<String>,
    pub ranking_orderings: Vec<Vec<Vec<String>>>,
}

/// Returns the canonical cache path for a `(schema_tag, scale, seed)` server fixture DB.
#[must_use]
pub fn cached_fixture_path(cache_dir: &Path, scale: BenchScale, seed: u64) -> PathBuf {
    cache_dir
        .join(format!("server_{SERVER_FIXTURE_SCHEMA_TAG}_n{}_s{seed:016x}.db", scale.entries()))
}

/// Ensures a cached server fixture exists at `cached_fixture_path`, building atomically if absent
/// or `rebuild` is `true`.
pub async fn ensure_cached_fixture(
    cache_dir: &Path,
    scale: BenchScale,
    seed: u64,
    rebuild: bool,
) -> Result<PathBuf> {
    let target = cached_fixture_path(cache_dir, scale, seed);
    if !rebuild && target.exists() {
        return Ok(target);
    }
    generate_fixture_at(&target, scale, seed, rebuild).await?;
    Ok(target)
}

/// Generates a real migrated, analyzed, WAL-checkpointed Server SQLite database at `out_path`
/// using an atomic sibling temp file + rename.
pub async fn generate_fixture_at(
    out_path: &Path,
    scale: BenchScale,
    seed: u64,
    rebuild: bool,
) -> Result<FixtureHandles> {
    if !rebuild && out_path.exists() {
        return inspect_fixture_handles(out_path, scale.entries()).await;
    }

    if let Some(parent) = out_path.parent()
        && !parent.as_os_str().is_empty()
    {
        fs::create_dir_all(parent)
            .with_context(|| format!("Failed to create fixture directory {}", parent.display()))?;
    }

    let file_name =
        out_path.file_name().and_then(std::ffi::OsStr::to_str).unwrap_or("roche_bench.db");
    let nonce = UtcDateTime::now().timestamp_millis();
    let tmp_path =
        out_path.with_file_name(format!(".tmp_{file_name}_{}_{nonce}.db", std::process::id()));
    cleanup_sqlite_files(&tmp_path);

    let build_res = async {
        let db = Db::connect(&tmp_path).await?;
        seed_server_database(&db, scale, seed).await?;
        close_db_for_finalize(db).await;
        finalize_sqlite_file(&tmp_path).await?;
        inspect_fixture_handles(&tmp_path, scale.entries()).await
    }
    .await;

    let handles = match build_res {
        Ok(h) => h,
        Err(err) => {
            cleanup_sqlite_files(&tmp_path);
            return Err(err);
        }
    };

    if rebuild {
        cleanup_sqlite_files(out_path);
    }
    if out_path.exists() && !rebuild {
        cleanup_sqlite_files(&tmp_path);
    } else if let Err(err) = fs::rename(&tmp_path, out_path) {
        cleanup_sqlite_files(&tmp_path);
        if !out_path.exists() {
            return Err(err).with_context(|| {
                format!(
                    "Failed to atomically move fixture {} -> {}",
                    tmp_path.display(),
                    out_path.display()
                )
            });
        }
    }
    Ok(handles)
}

fn cleanup_sqlite_files(path: &Path) {
    let _ = fs::remove_file(path);
    let mut wal = path.as_os_str().to_os_string();
    wal.push("-wal");
    let _ = fs::remove_file(PathBuf::from(wal));
    let mut shm = path.as_os_str().to_os_string();
    shm.push("-shm");
    let _ = fs::remove_file(PathBuf::from(shm));
}

async fn close_db_for_finalize(db: Db) {
    db.close().await;
}

async fn finalize_sqlite_file(path: &Path) -> Result<()> {
    let opts = SqliteConnectOptions::new()
        .filename(path)
        .create_if_missing(false)
        .foreign_keys(true)
        .busy_timeout(Duration::from_secs(30));
    let pool = SqlitePoolOptions::new().max_connections(1).connect_with(opts).await?;
    let res = async {
        sqlx::query("ANALYZE").execute(&pool).await?;
        verify_foreign_key_integrity(&pool).await?;
        // Retry briefly in case background SQLx connection teardown from the dropped seed pool is
        // still finishing `sqlite3_close`, preventing `journal_mode = DELETE` on the first attempt.
        let mut switched_to_delete = false;
        for attempt in 0..20 {
            let _ = sqlx::query("PRAGMA wal_checkpoint(TRUNCATE)").execute(&pool).await;
            match sqlx::query_scalar::<_, String>("PRAGMA journal_mode = DELETE")
                .fetch_one(&pool)
                .await
            {
                Ok(mode) if mode.eq_ignore_ascii_case("delete") => {
                    switched_to_delete = true;
                    break;
                }
                Ok(_) | Err(_) if attempt < 19 => {
                    tokio::time::sleep(Duration::from_millis(25)).await;
                }
                Ok(mode) => {
                    anyhow::bail!(
                        "Failed to switch fixture {} to DELETE journal_mode (still '{mode}')",
                        path.display()
                    );
                }
                Err(err) => return Err(err.into()),
            }
        }
        anyhow::ensure!(
            switched_to_delete,
            "Failed to finalize fixture {} into DELETE journal_mode",
            path.display()
        );
        Ok::<(), anyhow::Error>(())
    }
    .await;
    pool.close().await;
    res
}

/// Discovers deterministic fixture handles and counts from a SQLite database file using a
/// dedicated read-only connection (never acquiring a write lock or mutating the fixture).
pub async fn inspect_fixture_handles(
    db_path: &Path,
    scale_entries: usize,
) -> Result<FixtureHandles> {
    let opts = SqliteConnectOptions::new()
        .filename(db_path)
        .read_only(true)
        .busy_timeout(Duration::from_secs(30));
    let mut conn = SqliteConnection::connect_with(&opts).await.with_context(|| {
        format!("Failed to open read-only SQLite connection to {}", db_path.display())
    })?;
    let res = inspect_fixture_handles_on_conn(&mut conn, scale_entries).await;
    let _ = conn.close().await;
    res
}

async fn inspect_fixture_handles_on_conn(
    conn: &mut SqliteConnection,
    scale_entries: usize,
) -> Result<FixtureHandles> {
    let total_entries: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entries").fetch_one(&mut *conn).await?;
    let feed_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM feed_sources").fetch_one(&mut *conn).await?;
    let tag_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM collection_specs WHERE collection_role = 'tag'")
            .fetch_one(&mut *conn)
            .await?;
    let consumption_log_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM consumption_log").fetch_one(&mut *conn).await?;
    let rebroadcast_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM rebroadcast_links").fetch_one(&mut *conn).await?;
    let simulcast_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM entry_links").fetch_one(&mut *conn).await?;
    let comparison_count: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM comparisons").fetch_one(&mut *conn).await?;

    let primary_feed_id: String = sqlx::query_scalar(
        "SELECT fs.collection_id
         FROM feed_sources fs
         LEFT JOIN collection_entries ce ON ce.collection_id = fs.collection_id
         GROUP BY fs.collection_id
         ORDER BY COUNT(ce.entry_id) DESC, fs.collection_id ASC
         LIMIT 1",
    )
    .fetch_optional(&mut *conn)
    .await?
    .unwrap_or_else(|| "bench-feed-0000".to_owned());

    let primary_tag_id: String = sqlx::query_scalar(
        "SELECT cs.collection_id
         FROM collection_specs cs
         LEFT JOIN collection_entries ce ON ce.collection_id = cs.collection_id
         WHERE cs.collection_role = 'tag'
         GROUP BY cs.collection_id
         ORDER BY COUNT(ce.entry_id) DESC, cs.collection_id ASC
         LIMIT 1",
    )
    .fetch_optional(&mut *conn)
    .await?
    .unwrap_or_else(|| "bench-tag-0".to_owned());

    let raw_orderings: Vec<String> = sqlx::query_scalar(
        "SELECT ordering_json FROM comparisons
         WHERE scope_collection_id IS NULL
         ORDER BY ts ASC, id ASC",
    )
    .fetch_all(&mut *conn)
    .await?;

    let mut ranking_orderings = Vec::with_capacity(raw_orderings.len());
    let mut item_set = std::collections::BTreeSet::new();
    for raw in raw_orderings {
        if let Ok(ord) = serde_json::from_str::<Vec<Vec<String>>>(&raw) {
            for group in &ord {
                for id in group {
                    item_set.insert(id.clone());
                }
            }
            ranking_orderings.push(ord);
        }
    }
    let ranking_item_ids: Vec<String> = item_set.into_iter().collect();

    Ok(FixtureHandles {
        scale_entries,
        total_entries,
        feed_count,
        tag_count,
        consumption_log_count,
        rebroadcast_count,
        simulcast_count,
        comparison_count,
        primary_feed_id,
        primary_tag_id,
        ranking_item_ids,
        ranking_orderings,
    })
}

struct SeedFeed {
    id: String,
    feed_type: FeedType,
    entry_kind: EntryKind,
    show_in_inbox: bool,
    title: String,
    url: String,
}

struct SeedFeedItem {
    id: String,
    feed_idx: usize,
    kind: EntryKind,
    content_type: ContentType,
    title: String,
    creators_json: String,
    url: String,
    url_match_key: String,
    published_at: String,
    created_at: String,
    summary: String,
    merged_into_id: Option<String>,
    inbox_state: &'static str,
    progress: f64,
    interaction_updated_at: Option<String>,
    has_rich_html: bool,
    duration_secs: Option<i64>,
}

struct SeedCatalogItem {
    id: String,
    kind: EntryKind,
    title: String,
    creators_json: String,
    release_year: i64,
    created_at: String,
    summary: String,
}

fn format_utc_offset(secs: i64) -> String {
    let dt = UtcDateTime::from_unix_secs(secs).unwrap_or(UtcDateTime::UNIX_EPOCH);
    dt.to_rfc3339_secs().replace('Z', "+00:00")
}

fn make_summary(rng: &mut SplitMix64, idx: usize, label: &str) -> String {
    let w1 = TOPIC_WORDS[rng.next_usize(TOPIC_WORDS.len())];
    let w2 = TOPIC_WORDS[rng.next_usize(TOPIC_WORDS.len())];
    let w3 = TOPIC_WORDS[rng.next_usize(TOPIC_WORDS.len())];
    format!(
        "Synthetic {label} #{idx:06} examining {w1}, {w2}, and {w3} across realistic \
         production-scale workloads. Includes empirical benchmarks, archival notes, \
         cross-referenced citations, and reproducible indexing metrics for Roche."
    )
}

fn make_rich_html_and_plain(idx: usize, title: &str, w1: &str, w2: &str) -> (String, String) {
    let para = format!(
        "In section {idx}, we study how {w1} interacts with {w2} under realistic SQLite \
         WAL concurrency, examining B-tree page locality, index selectivity, and steady-state \
         latency distributions across tens of thousands of entries."
    );
    let mut html = String::with_capacity(3_000);
    html.push_str("<article><h1>");
    html.push_str(title);
    html.push_str("</h1>");
    let mut plain = String::with_capacity(2_600);
    plain.push_str(title);
    for section in 0..8 {
        html.push_str("<p>");
        html.push_str(&para);
        html.push_str(" Revision pass ");
        html.push_str(&section.to_string());
        html.push_str(
            " confirms deterministic query plans, zero transient temp sorts, and bounded memory \
             footprint during paginated inbox rendering.</p>",
        );
        plain.push(' ');
        plain.push_str(&para);
        plain.push_str(" Revision pass ");
        plain.push_str(&section.to_string());
    }
    html.push_str("</article>");
    (html, plain)
}

fn build_feeds(scale: BenchScale, rng: &mut SplitMix64) -> Vec<SeedFeed> {
    let feed_count = (scale.entries() / 260).max(20);
    let hidden_target = ((feed_count * 33) / 1000).max(1);
    let mut feeds = Vec::with_capacity(feed_count);
    for idx in 0..feed_count {
        let (feed_type, entry_kind) = if idx == 0 {
            (FeedType::Podcast, EntryKind::Podcast)
        } else if idx == 1 {
            (FeedType::Rss, EntryKind::Publication)
        } else if idx == 2 {
            (FeedType::Youtube, EntryKind::Channel)
        } else if idx == 3 {
            (FeedType::Arxiv, EntryKind::Collection)
        } else {
            let bucket = rng.next_bps();
            if bucket < 7_200 {
                (FeedType::Podcast, EntryKind::Podcast)
            } else if bucket < 8_800 {
                (FeedType::Rss, EntryKind::Publication)
            } else if bucket < 9_800 {
                (FeedType::Youtube, EntryKind::Channel)
            } else {
                (FeedType::Arxiv, EntryKind::Collection)
            }
        };
        // Mark `hidden_target` podcast feeds (never feed 0) as `show_in_inbox = false`.
        let show_in_inbox = !(idx >= 4
            && feed_type == FeedType::Podcast
            && idx < 4 + hidden_target * 2
            && feeds.iter().filter(|f: &&SeedFeed| !f.show_in_inbox).count() < hidden_target);
        let w = TOPIC_WORDS[idx % TOPIC_WORDS.len()];
        feeds.push(SeedFeed {
            id: format!("bench-feed-{idx:04}"),
            feed_type,
            entry_kind,
            show_in_inbox,
            title: format!("Synthetic {w} Feed {idx:04}"),
            url: format!("https://bench.invalid/feeds/{idx:04}.xml"),
        });
    }
    feeds
}

#[expect(clippy::too_many_lines)]
fn build_feed_items(
    feed_item_count: usize,
    feeds: &[SeedFeed],
    rng: &mut SplitMix64,
) -> Vec<SeedFeedItem> {
    let pod_feeds: Vec<usize> = feeds
        .iter()
        .enumerate()
        .filter(|(_, f)| f.feed_type == FeedType::Podcast)
        .map(|(i, _)| i)
        .collect();
    let rss_feeds: Vec<usize> = feeds
        .iter()
        .enumerate()
        .filter(|(_, f)| f.feed_type == FeedType::Rss)
        .map(|(i, _)| i)
        .collect();
    let yt_feeds: Vec<usize> = feeds
        .iter()
        .enumerate()
        .filter(|(_, f)| f.feed_type == FeedType::Youtube)
        .map(|(i, _)| i)
        .collect();
    let arxiv_feeds: Vec<usize> = feeds
        .iter()
        .enumerate()
        .filter(|(_, f)| f.feed_type == FeedType::Arxiv)
        .map(|(i, _)| i)
        .collect();

    let in_progress_target = ((feed_item_count * 7) / 10_000).max(6);
    let mut in_progress_assigned = 0usize;
    let mut last_live_pod: Option<String> = None;
    let mut last_live_art: Option<String> = None;
    let mut last_live_vid: Option<String> = None;

    let mut items = Vec::with_capacity(feed_item_count);
    for idx in 0..feed_item_count {
        let kind_bps = rng.next_bps();
        let (kind, content_type, feed_idx) = if idx < 2 {
            (EntryKind::Paper, ContentType::Paper, arxiv_feeds[idx % arxiv_feeds.len()])
        } else if kind_bps < 8_280 {
            // Skew 8% of podcasts toward primary feed 0 so `feed_scoped` has rich cardinality.
            let fi = if rng.next_bps() < 800 {
                pod_feeds[0]
            } else {
                pod_feeds[rng.next_usize(pod_feeds.len())]
            };
            (EntryKind::PodcastEpisode, ContentType::Audio, fi)
        } else if kind_bps < 9_180 {
            (EntryKind::Video, ContentType::Video, yt_feeds[rng.next_usize(yt_feeds.len())])
        } else if kind_bps < 9_980 {
            (EntryKind::Article, ContentType::Article, rss_feeds[rng.next_usize(rss_feeds.len())])
        } else {
            (EntryKind::Paper, ContentType::Paper, arxiv_feeds[rng.next_usize(arxiv_feeds.len())])
        };

        let id = format!("bench-fi-{idx:06}");
        let ts_secs = BASE_EPOCH_SECS
            + i64::try_from(rng.next_usize(usize::try_from(SPAN_SECS).unwrap_or(1))).unwrap_or(0);
        let published_at = format_utc_offset(ts_secs);
        let created_at = format_utc_offset(ts_secs + 60);

        let merged_into_id = if idx > 16 && rng.next_bps() < 380 {
            match kind {
                EntryKind::PodcastEpisode => last_live_pod.clone(),
                EntryKind::Article => last_live_art.clone(),
                EntryKind::Video => last_live_vid.clone(),
                _ => None,
            }
        } else {
            None
        };

        if merged_into_id.is_none() {
            match kind {
                EntryKind::PodcastEpisode => last_live_pod = Some(id.clone()),
                EntryKind::Article => last_live_art = Some(id.clone()),
                EntryKind::Video => last_live_vid = Some(id.clone()),
                _ => {}
            }
        }

        let is_unread = idx.is_multiple_of(2);
        let inbox_state = if is_unread { "unread" } else { "dismissed" };
        let (progress, interaction_updated_at) = if merged_into_id.is_none()
            && is_unread
            && in_progress_assigned < in_progress_target
            && (idx.is_multiple_of(17) || idx < in_progress_target * 2)
        {
            in_progress_assigned += 1;
            let p = 0.08 + f64::from(rng.next_bps() % 82) / 100.0;
            (p, Some(format_utc_offset(ts_secs + 3_600)))
        } else {
            (0.0, None)
        };

        let creator = CREATOR_NAMES[rng.next_usize(CREATOR_NAMES.len())];
        let w1 = TOPIC_WORDS[rng.next_usize(TOPIC_WORDS.len())];
        let w2 = TOPIC_WORDS[rng.next_usize(TOPIC_WORDS.len())];
        let title = format!("Episode {idx:06}: {w1} and {w2}");
        let url = format!("https://bench.invalid/items/{idx:06}");
        let url_match_key = format!("bench.invalid/items/{idx:06}");
        let summary = make_summary(rng, idx, kind.as_str());
        let has_rich_html = matches!(kind, EntryKind::Article | EntryKind::Paper)
            || (kind == EntryKind::PodcastEpisode && idx.is_multiple_of(5));
        let duration_secs = match kind {
            EntryKind::PodcastEpisode => Some(1_200 + i64::from(rng.next_bps() % 3_600)),
            EntryKind::Video => Some(300 + i64::from(rng.next_bps() % 2_400)),
            _ => None,
        };

        items.push(SeedFeedItem {
            id,
            feed_idx,
            kind,
            content_type,
            title,
            creators_json: format!("[\"{creator}\"]"),
            url,
            url_match_key,
            published_at,
            created_at,
            summary,
            merged_into_id,
            inbox_state,
            progress,
            interaction_updated_at,
            has_rich_html,
            duration_secs,
        });
    }
    items
}

fn build_catalog_items(catalog_count: usize, rng: &mut SplitMix64) -> Vec<SeedCatalogItem> {
    let mut out = Vec::with_capacity(catalog_count);
    for idx in 0..catalog_count {
        let bucket = rng.next_bps();
        let kind = if bucket < 4_800 {
            EntryKind::Song
        } else if bucket < 6_800 {
            EntryKind::Album
        } else if bucket < 7_800 {
            EntryKind::Artist
        } else if bucket < 8_800 {
            EntryKind::Movie
        } else if bucket < 9_400 {
            EntryKind::Tv
        } else {
            EntryKind::Book
        };
        let creator = CREATOR_NAMES[rng.next_usize(CREATOR_NAMES.len())];
        let w1 = TOPIC_WORDS[rng.next_usize(TOPIC_WORDS.len())];
        let w2 = TOPIC_WORDS[rng.next_usize(TOPIC_WORDS.len())];
        let year = 1965 + i64::from(rng.next_bps() % 61);
        let ts_secs = BASE_EPOCH_SECS
            + i64::try_from(rng.next_usize(usize::try_from(SPAN_SECS).unwrap_or(1))).unwrap_or(0);
        out.push(SeedCatalogItem {
            id: format!("bench-cat-{idx:06}"),
            kind,
            title: format!("Catalog {w1} {w2} #{idx:06}"),
            creators_json: format!("[\"{creator}\"]"),
            release_year: year,
            created_at: format_utc_offset(ts_secs),
            summary: make_summary(rng, idx, kind.as_str()),
        });
    }
    out
}

async fn seed_server_database(db: &Db, scale: BenchScale, seed: u64) -> Result<()> {
    let mut rng = SplitMix64::new(seed);
    let total_n = scale.entries();
    let feed_item_count = (total_n * 56) / 100;
    let catalog_count = total_n.saturating_sub(feed_item_count);

    let feeds = build_feeds(scale, &mut rng);
    let feed_items = build_feed_items(feed_item_count, &feeds, &mut rng);
    let catalog_items = build_catalog_items(catalog_count, &mut rng);

    let mut tx = db.begin_write().await?;
    let conn = tx.conn();

    insert_feeds_and_tags(conn, &feeds).await?;
    insert_feed_items_and_satellites(conn, &feeds, &feed_items).await?;
    insert_catalog_items(conn, &catalog_items).await?;
    insert_tags_and_system_memberships(conn, &feed_items, &catalog_items).await?;
    insert_consumption_logs(conn, total_n, &feed_items, &catalog_items, &mut rng).await?;
    insert_rebroadcasts_and_simulcasts(conn, total_n, &feeds, &feed_items, &mut rng).await?;
    insert_comparisons(conn, total_n, &catalog_items, &mut rng).await?;
    populate_contentless_fts(conn, &feed_items, &catalog_items).await?;

    tx.commit_without_fts_flush().await?;
    Ok(())
}

async fn insert_feeds_and_tags(conn: &mut SqliteConnection, feeds: &[SeedFeed]) -> Result<()> {
    let created = format_utc_offset(BASE_EPOCH_SECS);
    for chunk in feeds.chunks(BATCH_SIZE) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO entries (id, kind, title, summary, created_at, updated_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, f| {
            b.push_bind(&f.id)
                .push_bind(f.entry_kind)
                .push_bind(&f.title)
                .push_bind(format!("Synthetic subscription feed for {}", f.title))
                .push_bind(&created)
                .push_bind(&created)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;

        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO collection_specs (collection_id, slug, collection_role, rule_json, color) ",
        );
        qb.push_values(chunk, |mut b, f| {
            b.push_bind(&f.id)
                .push_bind(Option::<String>::None)
                .push_bind("feed")
                .push_bind(Option::<String>::None)
                .push_bind(Option::<String>::None);
        });
        qb.build().execute(&mut *conn).await?;

        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO feed_sources \
             (collection_id, feed_url, source_type, feed_title, poll_interval, is_active, show_in_inbox, hlc) ",
        );
        qb.push_values(chunk, |mut b, f| {
            b.push_bind(&f.id)
                .push_bind(&f.url)
                .push_bind(f.feed_type)
                .push_bind(&f.title)
                .push_bind(30_i64)
                .push_bind(1_i64)
                .push_bind(i64::from(f.show_in_inbox))
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;

        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id) ",
        );
        qb.push_values(chunk, |mut b, f| {
            b.push_bind("feed_url").push_bind(&f.url).push_bind(&f.id);
        });
        qb.build().execute(&mut *conn).await?;
    }

    for (idx, (name, color)) in TAG_SPECS.iter().enumerate() {
        let id = format!("bench-tag-{idx}");
        let lower = name.to_ascii_lowercase();
        let slug = format!("tag:{lower}");
        sqlx::query(
            "INSERT INTO entries (id, kind, title, created_at, updated_at, hlc)
             VALUES (?, 'collection', ?, ?, ?, ?)",
        )
        .bind(&id)
        .bind(*name)
        .bind(&created)
        .bind(&created)
        .bind(SEED_HLC)
        .execute(&mut *conn)
        .await?;
        sqlx::query(
            "INSERT INTO collection_specs (collection_id, slug, collection_role, color)
             VALUES (?, ?, 'tag', ?)",
        )
        .bind(&id)
        .bind(&slug)
        .bind(*color)
        .execute(&mut *conn)
        .await?;
        sqlx::query(
            "INSERT OR IGNORE INTO entry_identifiers (scheme, value, entry_id)
             VALUES ('tag', ?, ?)",
        )
        .bind(&lower)
        .bind(&id)
        .execute(&mut *conn)
        .await?;
    }
    Ok(())
}

async fn insert_feed_items_and_satellites(
    conn: &mut SqliteConnection,
    feeds: &[SeedFeed],
    items: &[SeedFeedItem],
) -> Result<()> {
    for chunk in items.chunks(BATCH_SIZE) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO entries \
             (id, kind, title, creators_json, url, url_match_key, published_at, summary, \
              merged_into_id, created_at, updated_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, it| {
            b.push_bind(&it.id)
                .push_bind(it.kind)
                .push_bind(&it.title)
                .push_bind(&it.creators_json)
                .push_bind(&it.url)
                .push_bind(&it.url_match_key)
                .push_bind(&it.published_at)
                .push_bind(&it.summary)
                .push_bind(it.merged_into_id.as_deref())
                .push_bind(&it.created_at)
                .push_bind(&it.created_at)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;

        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO entry_state \
             (entry_id, inbox_state, progress, interaction_updated_at, updated_at, hlc, sort_ts) ",
        );
        qb.push_values(chunk, |mut b, it| {
            b.push_bind(&it.id)
                .push_bind(it.inbox_state)
                .push_bind(it.progress)
                .push_bind(it.interaction_updated_at.as_deref())
                .push_bind(&it.created_at)
                .push_bind(SEED_HLC)
                .push_bind(&it.published_at);
        });
        qb.build().execute(&mut *conn).await?;

        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO collection_entries (collection_id, entry_id, added_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, it| {
            b.push_bind(&feeds[it.feed_idx].id)
                .push_bind(&it.id)
                .push_bind(&it.created_at)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;

        let content_rows: Vec<_> = chunk
            .iter()
            .enumerate()
            .map(|(offset, it)| {
                let enc = if it.has_rich_html {
                    let w1 = TOPIC_WORDS[offset % TOPIC_WORDS.len()];
                    let w2 = TOPIC_WORDS[(offset + 5) % TOPIC_WORDS.len()];
                    let (html, _) = make_rich_html_and_plain(offset, &it.title, w1, w2);
                    encode_content_html(Some(&html))
                } else {
                    encode_content_html(None)
                };
                (it.id.as_str(), enc, it.content_type)
            })
            .collect();

        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO entry_content \
             (entry_id, content_html, content_html_zstd, content_html_bytes, content_type) ",
        );
        qb.push_values(content_rows, |mut b, (entry_id, enc, ct)| {
            b.push_bind(entry_id)
                .push_bind(enc.plain)
                .push_bind(enc.zstd)
                .push_bind(enc.byte_len)
                .push_bind(ct);
        });
        qb.build().execute(&mut *conn).await?;

        let media_rows: Vec<&SeedFeedItem> =
            chunk.iter().filter(|it| it.duration_secs.is_some()).collect();
        if !media_rows.is_empty() {
            let mut qb = QueryBuilder::<Sqlite>::new(
                "INSERT INTO entry_media \
                 (id, entry_id, media_type, remote_url, duration, created_at) ",
            );
            qb.push_values(media_rows, |mut b, it| {
                let media_type = if it.kind == EntryKind::Video { "video" } else { "audio" };
                let ext = if it.kind == EntryKind::Video { "mp4" } else { "mp3" };
                b.push_bind(format!("enclosure:{}", it.id))
                    .push_bind(&it.id)
                    .push_bind(media_type)
                    .push_bind(format!("https://cdn.bench.invalid/media/{}.{ext}", it.id))
                    .push_bind(it.duration_secs)
                    .push_bind(&it.created_at);
            });
            qb.build().execute(&mut *conn).await?;
        }
    }
    Ok(())
}

async fn insert_catalog_items(
    conn: &mut SqliteConnection,
    items: &[SeedCatalogItem],
) -> Result<()> {
    for chunk in items.chunks(BATCH_SIZE) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO entries \
             (id, kind, title, creators_json, release_year, summary, created_at, updated_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, it| {
            b.push_bind(&it.id)
                .push_bind(it.kind)
                .push_bind(&it.title)
                .push_bind(&it.creators_json)
                .push_bind(it.release_year)
                .push_bind(&it.summary)
                .push_bind(&it.created_at)
                .push_bind(&it.created_at)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;
    }
    Ok(())
}

async fn insert_tags_and_system_memberships(
    conn: &mut SqliteConnection,
    feed_items: &[SeedFeedItem],
    catalog_items: &[SeedCatalogItem],
) -> Result<()> {
    let live_unread: Vec<&SeedFeedItem> = feed_items
        .iter()
        .filter(|it| it.merged_into_id.is_none() && it.inbox_state == "unread")
        .collect();
    if live_unread.is_empty() {
        return Ok(());
    }

    // Tag ~0.07% of total entries (at least 28 live unread items, weighted toward bench-tag-0).
    let total_n = feed_items.len() + catalog_items.len();
    let tag_assign_target = ((total_n * 7) / 10_000).max(28).min(live_unread.len());
    let mut rows: Vec<(String, String, Option<f64>, String)> = Vec::new();
    let step = (live_unread.len() / tag_assign_target.max(1)).max(1);
    for idx in 0..tag_assign_target {
        let item = live_unread[(idx * step) % live_unread.len()];
        let tag_idx = if idx.is_multiple_of(3) { 0 } else { idx % TAG_SPECS.len() };
        rows.push((format!("bench-tag-{tag_idx}"), item.id.clone(), None, item.created_at.clone()));
    }

    // Add 16 starred unread items and 12 Up Next audio queue episodes (batch-dismiss protection).
    for item in live_unread.iter().take(16) {
        rows.push((
            STARRED_COLLECTION_ID.to_owned(),
            item.id.clone(),
            None,
            item.created_at.clone(),
        ));
    }
    let mut queue_pos = 1.0_f64;
    for item in live_unread.iter().filter(|it| it.kind == EntryKind::PodcastEpisode).take(12) {
        rows.push((
            UP_NEXT_COLLECTION_ID.to_owned(),
            item.id.clone(),
            Some(queue_pos),
            item.created_at.clone(),
        ));
        queue_pos += 1.0;
    }

    // Add up to 20 catalog books/articles to Want-to-Read.
    let mut wtr_added = 0usize;
    for item in catalog_items.iter().filter(|c| c.kind == EntryKind::Book).take(20) {
        rows.push((
            WANT_TO_READ_COLLECTION_ID.to_owned(),
            item.id.clone(),
            None,
            item.created_at.clone(),
        ));
        wtr_added += 1;
    }
    if wtr_added < 10 {
        for item in live_unread.iter().filter(|it| it.kind == EntryKind::Article).take(10) {
            rows.push((
                WANT_TO_READ_COLLECTION_ID.to_owned(),
                item.id.clone(),
                None,
                item.created_at.clone(),
            ));
        }
    }

    for chunk in rows.chunks(BATCH_SIZE) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT OR IGNORE INTO collection_entries \
             (collection_id, entry_id, position, added_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, (col_id, entry_id, pos, added_at)| {
            b.push_bind(col_id)
                .push_bind(entry_id)
                .push_bind(*pos)
                .push_bind(added_at)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;
    }
    Ok(())
}

async fn insert_consumption_logs(
    conn: &mut SqliteConnection,
    total_n: usize,
    feed_items: &[SeedFeedItem],
    catalog_items: &[SeedCatalogItem],
    rng: &mut SplitMix64,
) -> Result<()> {
    let target_logs = (total_n * 108) / 100;
    let mut logs: Vec<(String, String, String, &'static str)> = Vec::with_capacity(target_logs);
    let mut log_seq = 0usize;

    // ~24% of dismissed feed items get a `'consumed'` log (never touching in-progress unread).
    for item in feed_items {
        if item.merged_into_id.is_none()
            && item.inbox_state == "dismissed"
            && rng.next_bps() < 4_800
            && logs.len() < target_logs
        {
            logs.push((
                format!("bench-log-{log_seq:07}"),
                item.id.clone(),
                item.created_at.clone(),
                "consumed",
            ));
            log_seq += 1;
        }
    }

    // Fill remaining logs across catalog items (~99.5% consumed, ~0.5% started).
    if !catalog_items.is_empty() {
        while logs.len() < target_logs {
            let item = &catalog_items[rng.next_usize(catalog_items.len())];
            let status =
                if matches!(item.kind, EntryKind::Book | EntryKind::Movie | EntryKind::Album)
                    && rng.next_bps() < 40
                {
                    "started"
                } else {
                    "consumed"
                };
            let ts_secs = BASE_EPOCH_SECS
                + i64::try_from(rng.next_usize(usize::try_from(SPAN_SECS).unwrap_or(1)))
                    .unwrap_or(0);
            logs.push((
                format!("bench-log-{log_seq:07}"),
                item.id.clone(),
                format_utc_offset(ts_secs),
                status,
            ));
            log_seq += 1;
        }
    }

    for chunk in logs.chunks(BATCH_SIZE) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO consumption_log (id, entry_id, ts, status, created_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, (id, entry_id, ts, status)| {
            b.push_bind(id)
                .push_bind(entry_id)
                .push_bind(ts)
                .push_bind(*status)
                .push_bind(ts)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;
    }
    Ok(())
}

async fn insert_rebroadcasts_and_simulcasts(
    conn: &mut SqliteConnection,
    total_n: usize,
    feeds: &[SeedFeed],
    feed_items: &[SeedFeedItem],
    rng: &mut SplitMix64,
) -> Result<()> {
    let mut pods_by_feed: Vec<Vec<&SeedFeedItem>> = vec![Vec::new(); feeds.len()];
    let mut live_videos: Vec<&SeedFeedItem> = Vec::new();
    let mut hidden_pods: Vec<&SeedFeedItem> = Vec::new();
    let mut visible_pods: Vec<&SeedFeedItem> = Vec::new();

    for it in feed_items {
        if it.merged_into_id.is_some() {
            continue;
        }
        match it.kind {
            EntryKind::PodcastEpisode => {
                pods_by_feed[it.feed_idx].push(it);
                if feeds[it.feed_idx].show_in_inbox {
                    visible_pods.push(it);
                } else {
                    hidden_pods.push(it);
                }
            }
            EntryKind::Video => live_videos.push(it),
            _ => {}
        }
    }

    let used_reb = insert_rebroadcast_links(conn, total_n, &mut pods_by_feed, rng).await?;
    insert_rebroadcast_cues(conn, total_n, &visible_pods, &used_reb, rng).await?;
    insert_simulcast_links(conn, total_n, &live_videos, &hidden_pods, &visible_pods).await?;
    Ok(())
}

async fn insert_rebroadcast_links<'a>(
    conn: &mut SqliteConnection,
    total_n: usize,
    pods_by_feed: &mut [Vec<&'a SeedFeedItem>],
    rng: &mut SplitMix64,
) -> Result<std::collections::HashSet<&'a str>> {
    let reb_target = (total_n * 29) / 1_000;
    let mut reb_links: Vec<(String, String, i64, String)> = Vec::with_capacity(reb_target);
    let mut used_reb_entries = std::collections::HashSet::new();
    for eps in pods_by_feed {
        if reb_links.len() >= reb_target {
            break;
        }
        if eps.len() < 2 {
            continue;
        }
        eps.sort_by(|a, b| a.published_at.cmp(&b.published_at).then_with(|| a.id.cmp(&b.id)));
        let mut i = 0usize;
        while i + 1 < eps.len() && reb_links.len() < reb_target {
            let orig = eps[i];
            let reb = eps[i + 1];
            let has_updates = i64::from(rng.next_bps() < 700);
            reb_links.push((orig.id.clone(), reb.id.clone(), has_updates, reb.created_at.clone()));
            used_reb_entries.insert(orig.id.as_str());
            used_reb_entries.insert(reb.id.as_str());
            i += 7;
        }
    }

    for chunk in reb_links.chunks(BATCH_SIZE) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT OR IGNORE INTO rebroadcast_links \
             (original_entry_id, rebroadcast_entry_id, status, origin, confidence, match_tier, \
              has_updates, created_at, updated_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, (orig, reb, has_updates, ts)| {
            b.push_bind(orig)
                .push_bind(reb)
                .push_bind("linked")
                .push_bind("auto_match")
                .push_bind(0.92_f64)
                .push_bind("title_and_structure")
                .push_bind(*has_updates)
                .push_bind(ts)
                .push_bind(ts)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;
    }
    Ok(used_reb_entries)
}

async fn insert_rebroadcast_cues(
    conn: &mut SqliteConnection,
    total_n: usize,
    visible_pods: &[&SeedFeedItem],
    used_reb_entries: &std::collections::HashSet<&str>,
    rng: &mut SplitMix64,
) -> Result<()> {
    let cue_target = ((total_n * 4) / 1_000).max(4);
    let mut cues: Vec<(String, i64, String)> = Vec::with_capacity(cue_target);
    for ep in visible_pods {
        if cues.len() >= cue_target {
            break;
        }
        if !used_reb_entries.contains(ep.id.as_str()) {
            let has_updates = i64::from(rng.next_bps() < 2_500);
            cues.push((ep.id.clone(), has_updates, ep.created_at.clone()));
        }
    }
    for chunk in cues.chunks(BATCH_SIZE) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT OR IGNORE INTO rebroadcast_cues \
             (entry_id, status, cues_json, has_updates, created_at, updated_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, (entry_id, has_updates, ts)| {
            b.push_bind(entry_id)
                .push_bind("detected")
                .push_bind("[\"classic_replay\"]")
                .push_bind(*has_updates)
                .push_bind(ts)
                .push_bind(ts)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;
    }
    Ok(())
}

async fn insert_simulcast_links(
    conn: &mut SqliteConnection,
    total_n: usize,
    live_videos: &[&SeedFeedItem],
    hidden_pods: &[&SeedFeedItem],
    visible_pods: &[&SeedFeedItem],
) -> Result<()> {
    let sim_target = (total_n / 1_000).max(6).min(live_videos.len());
    let mut sim_links: Vec<(String, String, String)> = Vec::with_capacity(sim_target);
    for (idx, vid) in live_videos.iter().take(sim_target).enumerate() {
        let pod = if idx < hidden_pods.len().min(sim_target / 3 + 1) {
            hidden_pods[idx]
        } else if !visible_pods.is_empty() {
            visible_pods[(idx * 13) % visible_pods.len()]
        } else {
            continue;
        };
        if pod.id == vid.id {
            continue;
        }
        let (a, b) = if pod.id < vid.id {
            (pod.id.clone(), vid.id.clone())
        } else {
            (vid.id.clone(), pod.id.clone())
        };
        sim_links.push((a, b, vid.created_at.clone()));
    }
    for chunk in sim_links.chunks(BATCH_SIZE) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT OR IGNORE INTO entry_links \
             (entry_a_id, entry_b_id, status, origin, confidence, created_at, updated_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, (a, b_id, ts)| {
            b.push_bind(a)
                .push_bind(b_id)
                .push_bind("linked")
                .push_bind("auto_match")
                .push_bind(0.95_f64)
                .push_bind(ts)
                .push_bind(ts)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;
    }
    Ok(())
}

async fn insert_comparisons(
    conn: &mut SqliteConnection,
    total_n: usize,
    catalog_items: &[SeedCatalogItem],
    rng: &mut SplitMix64,
) -> Result<()> {
    let comp_target = ((total_n * 125) / 10_000).max(25);
    let rankable: Vec<&str> = catalog_items
        .iter()
        .filter(|c| matches!(c.kind, EntryKind::Album | EntryKind::Movie | EntryKind::Book))
        .map(|c| c.id.as_str())
        .collect();
    if rankable.len() < 8 {
        return Ok(());
    }

    // Partition into 6 realistic connected components of up to 80 items each so EP does real work
    // without blowing up O(N_c^3) at XL scale.
    let num_components = 6usize;
    let items_per_comp = (rankable.len() / num_components).clamp(6, 80);
    let mut rows: Vec<(String, String, String)> = Vec::with_capacity(comp_target);

    for idx in 0..comp_target {
        let comp_id = idx % num_components;
        let base = comp_id * items_per_comp;
        if base + 2 > rankable.len() {
            continue;
        }
        let comp_len = (rankable.len() - base).min(items_per_comp);
        let k = 2 + rng.next_usize(4.min(comp_len.saturating_sub(1)).max(1));
        let mut chosen: Vec<usize> = Vec::with_capacity(k);
        while chosen.len() < k {
            let pick = rng.next_usize(comp_len);
            if !chosen.contains(&pick) {
                chosen.push(pick);
            }
        }
        // Sort mostly by latent ground truth (index ascending) with ~12% adjacent upsets.
        chosen.sort_unstable();
        if chosen.len() >= 2 && rng.next_bps() < 1_200 {
            let swap_i = rng.next_usize(chosen.len() - 1);
            chosen.swap(swap_i, swap_i + 1);
        }
        let mut ordering: Vec<Vec<&str>> = Vec::with_capacity(chosen.len());
        let tie_last = chosen.len() >= 3 && rng.next_bps() < 800;
        if tie_last {
            for &c in &chosen[..chosen.len() - 2] {
                ordering.push(vec![rankable[base + c]]);
            }
            ordering.push(vec![
                rankable[base + chosen[chosen.len() - 2]],
                rankable[base + chosen[chosen.len() - 1]],
            ]);
        } else {
            for &c in &chosen {
                ordering.push(vec![rankable[base + c]]);
            }
        }
        let ordering_json = serde_json::to_string(&ordering)?;
        let ts = format_utc_offset(BASE_EPOCH_SECS + i64::try_from(idx * 900).unwrap_or(0));
        rows.push((format!("bench-cmp-{idx:06}"), ts, ordering_json));
    }

    for chunk in rows.chunks(BATCH_SIZE) {
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO comparisons (id, ts, scope_collection_id, ordering_json, created_at, hlc) ",
        );
        qb.push_values(chunk, |mut b, (id, ts, json)| {
            b.push_bind(id)
                .push_bind(ts)
                .push_bind(Option::<String>::None)
                .push_bind(json)
                .push_bind(ts)
                .push_bind(SEED_HLC);
        });
        qb.build().execute(&mut *conn).await?;
    }
    Ok(())
}

async fn populate_contentless_fts(
    conn: &mut SqliteConnection,
    feed_items: &[SeedFeedItem],
    catalog_items: &[SeedCatalogItem],
) -> Result<()> {
    sqlx::query("INSERT INTO entries_fts(entries_fts) VALUES('delete-all')")
        .execute(&mut *conn)
        .await?;
    sqlx::query("DELETE FROM fts_pending").execute(&mut *conn).await?;

    // Index all live entries directly from `entries` in rowid order using a lightweight query
    // (avoiding per-row HTML sanitization overhead while matching `verify_and_heal_fts_index`).
    let mut last_rowid = 0_i64;
    loop {
        let rows: Vec<(i64, String, String, String)> = sqlx::query_as(
            "SELECT rowid, title, creators_json, COALESCE(summary, '')
             FROM entries
             WHERE rowid > ? AND merged_into_id IS NULL
             ORDER BY rowid ASC
             LIMIT ?",
        )
        .bind(last_rowid)
        .bind(i64::try_from(BATCH_SIZE).unwrap_or(400))
        .fetch_all(&mut *conn)
        .await?;

        if rows.is_empty() {
            break;
        }
        let batch_len = rows.len();
        if let Some((rowid, _, _, _)) = rows.last() {
            last_rowid = *rowid;
        }
        let mut qb = QueryBuilder::<Sqlite>::new(
            "INSERT INTO entries_fts (rowid, title, creators, summary, content_html) ",
        );
        qb.push_values(rows, |mut b, (rowid, title, creators, summary)| {
            b.push_bind(rowid)
                .push_bind(title)
                .push_bind(creators)
                .push_bind(summary)
                .push_bind("");
        });
        qb.build().execute(&mut *conn).await?;

        if batch_len < BATCH_SIZE {
            break;
        }
    }

    if !feed_items.is_empty() || !catalog_items.is_empty() {
        sqlx::query("INSERT INTO entries_fts(entries_fts) VALUES('optimize')")
            .execute(&mut *conn)
            .await?;
    }
    Ok(())
}
