//! Tier 1 Rust benchmark case definitions, corpus generators, and calibration/timing runner.

use std::{
    collections::HashMap,
    fmt::Write as _,
    hint::black_box,
    time::{Duration, Instant},
};

use anyhow::Result;
use roche_core::{
    dearrow::{
        dearrow_hash_prefix, parse_dearrow_branding_prefix_response, resolve_dearrow_presentation,
    },
    domain::{ArchiveBatchOptions, ArchiveBatchScope},
    html::HtmlSanitizer,
    math_runs::{MathRunConfig, MathRunSpan, consume_math_run, render_spans_as_latex},
    pdf_fonts::PdfFontKind,
    ranking::{extract_ep_components, solve_ep_component},
};
use serde_json::json;
use url::Url;

use super::{
    fixture::FixtureHandles,
    protocol::{Fnv1a64, MelpomeneEnv, SuiteCaseResult, SuiteOutput, TimingFd, matches_filter},
};
use crate::db::{ContentType, Db, ItemFilter, ItemStatusFilter};

const AUTO_CALIBRATE_TARGET_NS: u128 = 20_000_000; // 20 ms per case
const MAX_CALIBRATED_ITERS: u64 = 10_000;

/// Metadata describing a registered Rust benchmark case.
#[derive(Debug, Clone, Copy)]
pub struct CaseMeta {
    pub id: &'static str,
    pub group: &'static str,
    pub kind: CaseKind,
}

/// Enumerates every Tier 1 Rust benchmark case.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CaseKind {
    InboxUnreadAll,
    InboxUnreadArticles,
    InboxArchivedAll,
    InboxFeedScoped,
    InboxTagScoped,
    InboxCountUnreadCold,
    InboxCountUnreadWarm,
    InboxBatchDismissSummary,
    FeedsListCold,
    FeedsListWarm,
    TagsListCold,
    TagsListWarm,
    HomeConcurrentBootstrap,
    RankingEpSolve,
    CoreHtmlParse,
    CoreMathRuns,
    CoreDeArrowParse,
}

pub const ALL_CASES: [CaseMeta; 17] = [
    CaseMeta { id: "inbox[unread_all]", group: "inbox", kind: CaseKind::InboxUnreadAll },
    CaseMeta { id: "inbox[unread_articles]", group: "inbox", kind: CaseKind::InboxUnreadArticles },
    CaseMeta { id: "inbox[archived_all]", group: "inbox", kind: CaseKind::InboxArchivedAll },
    CaseMeta { id: "inbox[feed_scoped]", group: "inbox", kind: CaseKind::InboxFeedScoped },
    CaseMeta { id: "inbox[tag_scoped]", group: "inbox", kind: CaseKind::InboxTagScoped },
    CaseMeta {
        id: "inbox[count_unread_cold]",
        group: "inbox",
        kind: CaseKind::InboxCountUnreadCold,
    },
    CaseMeta {
        id: "inbox[count_unread_warm]",
        group: "inbox",
        kind: CaseKind::InboxCountUnreadWarm,
    },
    CaseMeta {
        id: "inbox[batch_dismiss_summary]",
        group: "inbox",
        kind: CaseKind::InboxBatchDismissSummary,
    },
    CaseMeta { id: "feeds[list_cold]", group: "feeds", kind: CaseKind::FeedsListCold },
    CaseMeta { id: "feeds[list_warm]", group: "feeds", kind: CaseKind::FeedsListWarm },
    CaseMeta { id: "tags[list_cold]", group: "tags", kind: CaseKind::TagsListCold },
    CaseMeta { id: "tags[list_warm]", group: "tags", kind: CaseKind::TagsListWarm },
    CaseMeta {
        id: "home[concurrent_bootstrap]",
        group: "home",
        kind: CaseKind::HomeConcurrentBootstrap,
    },
    CaseMeta { id: "ranking[ep_solve]", group: "ranking", kind: CaseKind::RankingEpSolve },
    CaseMeta { id: "core[html_parse]", group: "core", kind: CaseKind::CoreHtmlParse },
    CaseMeta { id: "core[math_runs]", group: "core", kind: CaseKind::CoreMathRuns },
    CaseMeta { id: "core[dearrow_parse]", group: "core", kind: CaseKind::CoreDeArrowParse },
];

struct CaseRunOutcome {
    parity: String,
    result_count: usize,
}

struct CoreBenchCorpus {
    sample_html: String,
    sample_base_url: Url,
    math_lines: Vec<Vec<BenchSpan>>,
    dearrow_json: String,
    dearrow_prefix: String,
    dearrow_video_ids: Vec<(String, String)>,
}

struct BenchSpan {
    text: String,
    kind: PdfFontKind,
    size: f32,
    pos: f32,
}

impl MathRunSpan for BenchSpan {
    fn text(&self) -> &str {
        &self.text
    }
    fn font_kind(&self) -> PdfFontKind {
        self.kind
    }
    fn font_size(&self) -> f32 {
        self.size
    }
    fn vertical_pos(&self) -> f32 {
        self.pos
    }
}

impl CoreBenchCorpus {
    fn build() -> Result<Self> {
        let sample_html = build_sample_html();
        let sample_base_url = Url::parse("https://bench.invalid/articles/storage-locality")?;
        let math_lines = build_math_lines();
        let (dearrow_json, dearrow_prefix, dearrow_video_ids) = build_dearrow_corpus();

        Ok(Self {
            sample_html,
            sample_base_url,
            math_lines,
            dearrow_json,
            dearrow_prefix,
            dearrow_video_ids,
        })
    }
}

fn build_sample_html() -> String {
    let mut html = String::with_capacity(20_000);
    html.push_str(
        "<!doctype html><html><head><title>Synthetic Systems Paper</title>\
         <meta name=\"author\" content=\"Ada Mercer, Linus Kestrel\">\
         <script>window.__telemetry = 1;</script><style>.nav { display: none; }</style></head>\
         <body><nav><a href=\"/home\">Home</a><a href=\"/about\">About</a></nav>\
         <main><article><h1>Deterministic SQLite Indexing at Scale</h1>",
    );
    for section in 0..24 {
        let _ = write!(
            html,
            "<h2 id=\"sec-{section}\">Section {section}: Storage Locality</h2>\
             <p>Benchmark paragraph {section} evaluating <a href=\"/posts/{section}\">WAL \
             checkpoints</a>, B-tree fanout, and <code>SELECT COUNT(*)</code> latency with \
             <math><mi>O</mi><mo>(</mo><mi>n</mi><mi>log</mi><mi>n</mi><mo>)</mo></math> \
             bounds and safe HTML sanitization.</p>\
             <pre><code class=\"language-rust\">fn step_{section}(x: u64) -> u64 {{ x.wrapping_mul(31) }}</code></pre>\
             <figure><img src=\"/img/chart-{section}.png\" alt=\"Chart {section}\"></figure>"
        );
    }
    html.push_str("</article></main><footer>Copyright Synthetic Bench</footer></body></html>");
    html
}

fn build_math_lines() -> Vec<Vec<BenchSpan>> {
    let mut math_lines = Vec::with_capacity(120);
    for line_idx in 0..120 {
        let spans = vec![
            BenchSpan {
                text: "F".to_owned(),
                kind: PdfFontKind::BlackboardBold,
                size: 10.0,
                pos: 200.0,
            },
            BenchSpan {
                text: format!("{}", (line_idx % 5) + 2),
                kind: PdfFontKind::Roman,
                size: 7.0,
                pos: 204.0,
            },
            BenchSpan {
                text: "n".to_owned(),
                kind: PdfFontKind::MathItalic,
                size: 7.0,
                pos: 195.0,
            },
            BenchSpan { text: "(".to_owned(), kind: PdfFontKind::Roman, size: 10.0, pos: 200.0 },
            BenchSpan {
                text: "x".to_owned(),
                kind: PdfFontKind::MathItalic,
                size: 10.0,
                pos: 200.0,
            },
            BenchSpan { text: ") = ".to_owned(), kind: PdfFontKind::Roman, size: 10.0, pos: 200.0 },
            BenchSpan { text: "log".to_owned(), kind: PdfFontKind::Roman, size: 10.0, pos: 200.0 },
            BenchSpan {
                text: "k".to_owned(),
                kind: PdfFontKind::MathItalic,
                size: 10.0,
                pos: 200.0,
            },
            BenchSpan {
                text: "≤".to_owned(),
                kind: PdfFontKind::MathSymbol,
                size: 10.0,
                pos: 200.0,
            },
            BenchSpan {
                text: format!("{}", 10 + (line_idx % 90)),
                kind: PdfFontKind::Roman,
                size: 10.0,
                pos: 200.0,
            },
            BenchSpan {
                text: " theorem".to_owned(),
                kind: PdfFontKind::Bold,
                size: 10.0,
                pos: 200.0,
            },
        ];
        math_lines.push(spans);
    }
    math_lines
}

fn build_dearrow_corpus() -> (String, String, Vec<(String, String)>) {
    let mut prefix_buckets: HashMap<String, Vec<String>> = HashMap::new();
    let alphabet = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut seed_idx = 0_u64;
    let chosen_prefix = loop {
        let mut id = String::with_capacity(11);
        let mut v = seed_idx.wrapping_mul(2_654_435_761).wrapping_add(17);
        for _ in 0..11 {
            let idx = usize::try_from(v % u64::try_from(alphabet.len()).unwrap_or(64)).unwrap_or(0);
            id.push(char::from(alphabet[idx]));
            v = v.wrapping_mul(6_364_136_223_846_793_005_u64.wrapping_add(1)) ^ (v >> 7);
        }
        seed_idx += 1;
        if let Some(pfx) = dearrow_hash_prefix(&id) {
            let bucket = prefix_buckets.entry(pfx.clone()).or_default();
            if !bucket.contains(&id) {
                bucket.push(id);
            }
            if bucket.len() >= 12 {
                break pfx;
            }
        }
    };
    let matching_ids = prefix_buckets.remove(&chosen_prefix).unwrap_or_default();
    let mut root = serde_json::Map::new();
    let mut dearrow_video_ids = Vec::with_capacity(matching_ids.len());
    for (idx, vid) in matching_ids.into_iter().enumerate() {
        let idx_f = f64::from(u32::try_from(idx).unwrap_or(0));
        let entry = if idx % 3 == 0 {
            json!({
                "titles": [
                    {"title": format!(">macOS and >iPhone SQLite Benchmark #{idx}"), "original": false, "votes": 14, "locked": false, "casualMode": false},
                    {"title": "low vote title", "original": false, "votes": -2, "locked": false, "casualMode": false}
                ],
                "thumbnails": [
                    {"timestamp": 42.5 + idx_f, "original": false, "votes": 5, "locked": false}
                ],
                "randomTime": 0.35,
                "videoDuration": 620.0
            })
        } else if idx % 3 == 1 {
            json!({
                "titles": [{"title": "", "original": true, "votes": 2, "locked": true, "casualMode": false}],
                "thumbnails": [],
                "randomTime": 0.42,
                "videoDuration": 900.0
            })
        } else {
            json!({
                "titles": [],
                "thumbnails": [],
                "randomTime": 0.55,
                "videoDuration": 1200.0
            })
        };
        root.insert(vid.clone(), entry);
        let orig_title = if idx % 2 == 0 {
            format!("YOU WON'T BELIEVE THIS CRAZY SQLITE INDEXING TRICK #{idx}!!!")
        } else {
            format!("Building an AI/ML HTTP/2 Server on macOS #{idx}")
        };
        dearrow_video_ids.push((vid, orig_title));
    }
    (serde_json::Value::Object(root).to_string(), chosen_prefix, dearrow_video_ids)
}

/// Options controlling a Rust benchmark suite execution.
#[derive(Debug, Clone)]
pub struct SuiteRunOptions {
    pub filter: Option<String>,
    pub explicit_iters: Option<u64>,
    pub smoke: bool,
    pub list_only: bool,
}

/// Lists registered benchmark cases matching `filter` without opening a database or running
/// migrations.
pub fn list_cases(filter: Option<&str>) -> Result<SuiteOutput> {
    let matched: Vec<CaseMeta> = ALL_CASES
        .into_iter()
        .filter(|c| filter.is_none_or(|pat| matches_filter(pat, c.id)))
        .collect();
    if matched.is_empty() {
        anyhow::bail!("No benchmark cases matched filter '{}'", filter.unwrap_or_default());
    }
    let cases = matched
        .into_iter()
        .map(|c| SuiteCaseResult::listed(c.id.to_owned(), c.group.to_owned()))
        .collect();
    Ok(SuiteOutput { cases })
}

/// Runs the filtered Tier 1 Rust benchmark suite against `db`, honoring `env` and `opts`.
pub async fn run_suite(
    db: &Db,
    handles: &FixtureHandles,
    env: &MelpomeneEnv,
    opts: &SuiteRunOptions,
) -> Result<SuiteOutput> {
    let effective_filter = env.filter.as_deref().or(opts.filter.as_deref());
    let list_only = env.list_only || opts.list_only;
    if list_only {
        return list_cases(effective_filter);
    }

    let matched: Vec<CaseMeta> = ALL_CASES
        .into_iter()
        .filter(|c| effective_filter.is_none_or(|pat| matches_filter(pat, c.id)))
        .collect();

    if matched.is_empty() {
        anyhow::bail!(
            "No benchmark cases matched filter '{}'",
            effective_filter.unwrap_or_default()
        );
    }

    let corpus = CoreBenchCorpus::build()?;
    let smoke = env.smoke_only || opts.smoke;
    let mut planned: Vec<(CaseMeta, u64, String)> = Vec::with_capacity(matched.len());

    // Warmup & calibration phase (strictly BEFORE emitting `READY\n` to `MEL_TIMING_FD`).
    for meta in matched {
        if smoke {
            planned.push((meta, 1, String::new()));
            continue;
        }
        let warm = execute_case_once(db, handles, &corpus, meta.kind).await?;
        let iters = if let Some(&locked) = env.calibration.get(meta.id) {
            locked.max(1)
        } else if let Some(explicit) = opts.explicit_iters {
            explicit.max(1)
        } else {
            calibrate_case_iters(db, handles, &corpus, meta.kind).await?
        };
        planned.push((meta, iters, warm.parity));
    }

    // Emit `READY\n` right before the measured window and `DONE\n` right after.
    let mut timing_fd = TimingFd::new(env.timing_fd);
    timing_fd.emit_ready();

    let mut results = Vec::with_capacity(planned.len());
    for (meta, iters, warm_parity) in planned {
        let (total_ns, outcome) = measure_case(db, handles, &corpus, meta.kind, iters).await?;
        if !warm_parity.is_empty() && outcome.parity != warm_parity {
            anyhow::bail!(
                "Non-deterministic parity in case '{}': warmup='{}' measured='{}'",
                meta.id,
                warm_parity,
                outcome.parity
            );
        }
        let extra_info = json!({
            "scale": handles.scale_entries,
            "result_count": outcome.result_count,
            "total_entries": handles.total_entries,
            "feed_count": handles.feed_count,
        });
        results.push(SuiteCaseResult::active(
            meta.id.to_owned(),
            meta.group.to_owned(),
            total_ns,
            iters,
            Some(outcome.parity),
            Some(extra_info),
        ));
    }

    timing_fd.emit_done();
    Ok(SuiteOutput { cases: results })
}

async fn calibrate_case_iters(
    db: &Db,
    handles: &FixtureHandles,
    corpus: &CoreBenchCorpus,
    kind: CaseKind,
) -> Result<u64> {
    let mut n = 1_u64;
    for _ in 0..8 {
        let (dt_ns, _) = measure_case(db, handles, corpus, kind, n).await?;
        let dt = u128::from(dt_ns);
        if dt >= AUTO_CALIBRATE_TARGET_NS || n >= MAX_CALIBRATED_ITERS {
            break;
        }
        let next =
            u128::from(n).saturating_mul(AUTO_CALIBRATE_TARGET_NS).checked_div(dt).map_or_else(
                || n.saturating_mul(10),
                |scaled| {
                    u64::try_from(scaled).unwrap_or(MAX_CALIBRATED_ITERS).max(n.saturating_mul(2))
                },
            );
        n = next.clamp(1, MAX_CALIBRATED_ITERS);
    }
    Ok(n)
}

const fn needs_cold_cache_invalidation(kind: CaseKind) -> bool {
    matches!(
        kind,
        CaseKind::InboxCountUnreadCold
            | CaseKind::FeedsListCold
            | CaseKind::TagsListCold
            | CaseKind::HomeConcurrentBootstrap
    )
}

const fn is_warm_cached_case(kind: CaseKind) -> bool {
    matches!(
        kind,
        CaseKind::InboxCountUnreadWarm | CaseKind::FeedsListWarm | CaseKind::TagsListWarm
    )
}

async fn invalidate_read_caches(db: &Db) -> Result<()> {
    let mut tx = db.begin_write().await?;
    sqlx::query("UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1")
        .execute(tx.conn())
        .await?;
    tx.commit_without_fts_flush().await?;
    Ok(())
}

async fn measure_case(
    db: &Db,
    handles: &FixtureHandles,
    corpus: &CoreBenchCorpus,
    kind: CaseKind,
    iters: u64,
) -> Result<(u64, CaseRunOutcome)> {
    let count = iters.max(1);
    let mut total_elapsed = Duration::ZERO;
    let mut last_outcome = None;

    if needs_cold_cache_invalidation(kind) {
        for _ in 0..count {
            invalidate_read_caches(db).await?;
            let t0 = Instant::now();
            let outcome = execute_case_once(db, handles, corpus, kind).await?;
            total_elapsed += t0.elapsed();
            last_outcome = Some(black_box(outcome));
        }
    } else {
        if is_warm_cached_case(kind) {
            // Prime the read cache immediately before timing so filtered subsets like
            // `--filter inbox[count_unread_cold],feeds[list_warm]` never suffer cold-cache leakage.
            let _ = black_box(execute_case_once(db, handles, corpus, kind).await?);
        }
        let t0 = Instant::now();
        for _ in 0..count {
            let outcome = execute_case_once(db, handles, corpus, kind).await?;
            last_outcome = Some(black_box(outcome));
        }
        total_elapsed = t0.elapsed();
    }

    let total_ns = u64::try_from(total_elapsed.as_nanos()).unwrap_or(u64::MAX);
    let outcome = last_outcome
        .ok_or_else(|| anyhow::anyhow!("Benchmark case ran 0 iterations unexpectedly"))?;
    Ok((total_ns, outcome))
}

#[allow(clippy::too_many_lines)]
async fn execute_case_once(
    db: &Db,
    handles: &FixtureHandles,
    corpus: &CoreBenchCorpus,
    kind: CaseKind,
) -> Result<CaseRunOutcome> {
    match kind {
        CaseKind::InboxUnreadAll => {
            let page = db
                .items()
                .list_filtered_page(&ItemFilter {
                    inbox_only: Some(true),
                    status: Some(ItemStatusFilter::Unread),
                    per_page: Some(50),
                    ..Default::default()
                })
                .await?;
            Ok(hash_item_page(&page.items, page.has_more))
        }
        CaseKind::InboxUnreadArticles => {
            let page = db
                .items()
                .list_filtered_page(&ItemFilter {
                    inbox_only: Some(true),
                    status: Some(ItemStatusFilter::Unread),
                    content_type: Some(ContentType::Article),
                    per_page: Some(50),
                    ..Default::default()
                })
                .await?;
            Ok(hash_item_page(&page.items, page.has_more))
        }
        CaseKind::InboxArchivedAll => {
            let page = db
                .items()
                .list_filtered_page(&ItemFilter {
                    inbox_only: Some(true),
                    status: Some(ItemStatusFilter::Archived),
                    per_page: Some(50),
                    ..Default::default()
                })
                .await?;
            Ok(hash_item_page(&page.items, page.has_more))
        }
        CaseKind::InboxFeedScoped => {
            let page = db
                .items()
                .list_filtered_page(&ItemFilter {
                    inbox_only: Some(true),
                    status: Some(ItemStatusFilter::Unread),
                    feed_id: Some(handles.primary_feed_id.clone()),
                    per_page: Some(50),
                    ..Default::default()
                })
                .await?;
            Ok(hash_item_page(&page.items, page.has_more))
        }
        CaseKind::InboxTagScoped => {
            let page = db
                .items()
                .list_filtered_page(&ItemFilter {
                    status: Some(ItemStatusFilter::Unread),
                    tag_id: Some(handles.primary_tag_id.clone()),
                    per_page: Some(50),
                    ..Default::default()
                })
                .await?;
            Ok(hash_item_page(&page.items, page.has_more))
        }
        CaseKind::InboxCountUnreadCold | CaseKind::InboxCountUnreadWarm => {
            let n = db.items().count_unread().await?;
            Ok(CaseRunOutcome {
                parity: format!("count={n}"),
                result_count: usize::try_from(n).unwrap_or(0),
            })
        }
        CaseKind::InboxBatchDismissSummary => {
            let out = db
                .items()
                .archive_batch(
                    &ArchiveBatchScope::AllUnread,
                    ArchiveBatchOptions { older_than_days: None, dry_run: true },
                )
                .await?;
            let mut sorted_ids = out.archived_ids.clone();
            sorted_ids.sort_unstable();
            let mut h = Fnv1a64::default();
            for id in sorted_ids.iter().take(20) {
                h.update_str(id);
            }
            Ok(CaseRunOutcome {
                parity: format!(
                    "elig={}:prot={}:rem={}:{}",
                    out.archived_count,
                    out.protected_count,
                    out.remaining_count,
                    h.finish_hex()
                ),
                result_count: usize::try_from(out.archived_count).unwrap_or(0),
            })
        }
        CaseKind::FeedsListCold | CaseKind::FeedsListWarm => {
            let feeds = db.feeds().list_shared().await?;
            let mut h = Fnv1a64::default();
            let mut total_unread = 0_i64;
            for f in feeds.iter() {
                h.update_str(&f.id);
                h.update_i64(f.unread_count);
                h.update_i64(f.consumed_count);
                h.update_i64(f.entry_count);
                total_unread += f.unread_count;
            }
            Ok(CaseRunOutcome {
                parity: format!("feeds={}:unread={}:{}", feeds.len(), total_unread, h.finish_hex()),
                result_count: feeds.len(),
            })
        }
        CaseKind::TagsListCold | CaseKind::TagsListWarm => {
            let tags = db.tags().list_shared().await?;
            let mut h = Fnv1a64::default();
            let mut total_unread = 0_i64;
            for t in tags.iter() {
                h.update_str(&t.id);
                h.update_i64(t.unread_count);
                total_unread += t.unread_count;
            }
            Ok(CaseRunOutcome {
                parity: format!("tags={}:unread={}:{}", tags.len(), total_unread, h.finish_hex()),
                result_count: tags.len(),
            })
        }
        CaseKind::HomeConcurrentBootstrap => {
            let unread_filter = ItemFilter {
                inbox_only: Some(true),
                status: Some(ItemStatusFilter::Unread),
                per_page: Some(20),
                ..Default::default()
            };
            let in_progress_filter = ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                in_progress_only: Some(true),
                per_page: Some(10),
                ..Default::default()
            };
            let items_repo = db.items();
            let feeds_repo = db.feeds();
            let tags_repo = db.tags();
            let (unread_count, unread_page, in_progress_page, feeds, tags) = tokio::try_join!(
                items_repo.count_unread(),
                items_repo.list_filtered_page(&unread_filter),
                items_repo.list_filtered_page(&in_progress_filter),
                feeds_repo.list_shared(),
                tags_repo.list_shared(),
            )?;
            let mut h = Fnv1a64::default();
            h.update_i64(unread_count);
            for item in &unread_page.items {
                h.update_str(&item.id);
            }
            for item in &in_progress_page.items {
                h.update_str(&item.id);
            }
            h.update_u64(u64::try_from(feeds.len()).unwrap_or(0));
            h.update_u64(u64::try_from(tags.len()).unwrap_or(0));
            Ok(CaseRunOutcome {
                parity: format!(
                    "u={unread_count}:p={}:ip={}:f={}:t={}:{}",
                    unread_page.items.len(),
                    in_progress_page.items.len(),
                    feeds.len(),
                    tags.len(),
                    h.finish_hex()
                ),
                result_count: unread_page.items.len() + in_progress_page.items.len(),
            })
        }
        CaseKind::RankingEpSolve => {
            let comps =
                extract_ep_components(&handles.ranking_item_ids, &handles.ranking_orderings);
            let mut h = Fnv1a64::default();
            let mut solved_items = 0usize;
            for comp in &comps {
                if let Some(scores) = solve_ep_component(comp) {
                    solved_items += scores.len();
                    for score in scores {
                        #[allow(clippy::cast_possible_truncation)]
                        let mean_q = (score.mean * 1_000_000.0).round() as i64;
                        #[allow(clippy::cast_possible_truncation)]
                        let var_q = (score.variance * 1_000_000.0).round() as i64;
                        h.update_i64(mean_q);
                        h.update_i64(var_q);
                    }
                }
            }
            Ok(CaseRunOutcome {
                parity: format!("comps={}:items={}:{}", comps.len(), solved_items, h.finish_hex()),
                result_count: solved_items,
            })
        }
        CaseKind::CoreHtmlParse => {
            let snap = HtmlSanitizer::extract_snapshot_with_base(
                &corpus.sample_html,
                Some(&corpus.sample_base_url),
            );
            let cleaned =
                HtmlSanitizer::clean_with_base(&corpus.sample_html, Some(&corpus.sample_base_url));
            let mut h = Fnv1a64::default();
            if let Some(t) = &snap.title {
                h.update_str(t);
            }
            h.update_str(&cleaned);
            Ok(CaseRunOutcome {
                parity: format!("len={}:{}", cleaned.len(), h.finish_hex()),
                result_count: cleaned.len(),
            })
        }
        CaseKind::CoreMathRuns => {
            let mut h = Fnv1a64::default();
            let mut total_chars = 0usize;
            for line in &corpus.math_lines {
                let consumed = consume_math_run(line, 0, 200.0, 10.0, MathRunConfig::XML_REFLOW);
                let rendered = render_spans_as_latex(line, 200.0, 10.0, MathRunConfig::XML_REFLOW);
                total_chars += consumed.expr.len() + rendered.len();
                h.update_str(&consumed.expr);
                h.update_str(&rendered);
            }
            Ok(CaseRunOutcome {
                parity: format!("chars={total_chars}:{}", h.finish_hex()),
                result_count: corpus.math_lines.len(),
            })
        }
        CaseKind::CoreDeArrowParse => {
            let parsed = parse_dearrow_branding_prefix_response(
                &corpus.dearrow_json,
                Some(&corpus.dearrow_prefix),
            )
            .ok_or_else(|| anyhow::anyhow!("Synthetic DeArrow corpus failed to parse"))?;
            let mut h = Fnv1a64::default();
            let mut overrides = 0usize;
            for (vid, orig_title) in &corpus.dearrow_video_ids {
                let pres = resolve_dearrow_presentation(
                    vid,
                    orig_title,
                    None,
                    true,
                    parsed.get(vid),
                    false,
                );
                if pres.has_override {
                    overrides += 1;
                }
                h.update_str(&pres.display_title);
                if let Some(u) = &pres.primary_thumbnail_url {
                    h.update_str(u);
                }
            }
            Ok(CaseRunOutcome {
                parity: format!("parsed={}:ovr={overrides}:{}", parsed.len(), h.finish_hex()),
                result_count: parsed.len(),
            })
        }
    }
}

fn hash_item_page(items: &[crate::db::Item], has_more: bool) -> CaseRunOutcome {
    let mut h = Fnv1a64::default();
    for item in items {
        h.update_str(&item.id);
    }
    h.update_u64(u64::from(has_more));
    CaseRunOutcome {
        parity: format!("n={}:more={}:{}", items.len(), u8::from(has_more), h.finish_hex()),
        result_count: items.len(),
    }
}
