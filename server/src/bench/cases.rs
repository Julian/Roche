//! Tier 1 Rust benchmark case definitions, corpus generators, and Melpomene Worker Protocol v1
//! registration.

use std::{cell::Cell, collections::HashMap, fmt::Write as _, rc::Rc};

use anyhow::Result;
use mel_suite::{CaseOpts, InitCtx, RunOut, Suite};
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
use tokio::runtime::Runtime;
use url::Url;

use super::fixture::FixtureHandles;
use crate::db::{ContentType, Db, ItemFilter, ItemStatusFilter};

const DEFAULT_TARGET_MS: u64 = 20;
const EXPLAIN_MAX_CHARS: usize = 512;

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

impl CaseKind {
    #[must_use]
    pub const fn uses_db(self) -> bool {
        !matches!(self, Self::CoreHtmlParse | Self::CoreMathRuns | Self::CoreDeArrowParse)
    }

    #[must_use]
    pub const fn is_sync(self) -> bool {
        matches!(
            self,
            Self::CoreHtmlParse
                | Self::CoreMathRuns
                | Self::CoreDeArrowParse
                | Self::RankingEpSolve
        )
    }

    #[must_use]
    pub const fn needs_cold_cache_invalidation(self) -> bool {
        matches!(
            self,
            Self::InboxCountUnreadCold
                | Self::FeedsListCold
                | Self::TagsListCold
                | Self::HomeConcurrentBootstrap
        )
    }

    #[must_use]
    pub const fn is_warm_cached_case(self) -> bool {
        matches!(self, Self::InboxCountUnreadWarm | Self::FeedsListWarm | Self::TagsListWarm)
    }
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

pub struct CaseRunOutcome {
    pub parity: String,
    pub result_count: usize,
}

pub struct CoreBenchCorpus {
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
    pub fn build() -> Result<Self> {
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
        let entry = if idx.is_multiple_of(3) {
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
        let orig_title = if idx.is_multiple_of(2) {
            format!("YOU WON'T BELIEVE THIS CRAZY SQLITE INDEXING TRICK #{idx}!!!")
        } else {
            format!("Building an AI/ML HTTP/2 Server on macOS #{idx}")
        };
        dearrow_video_ids.push((vid, orig_title));
    }
    (serde_json::Value::Object(root).to_string(), chosen_prefix, dearrow_video_ids)
}

/// Registers metadata for all cases without opening a database or building corpora (for `--list`).
pub fn register_case_metas(suite: &mut Suite) {
    for meta in ALL_CASES {
        suite.case_meta(meta.id, base_case_opts(meta, None));
    }
}

/// Registers every selected Tier 1 Rust benchmark case onto `suite`.
///
/// Builds `CoreBenchCorpus` lazily (only when a `core[*]` case is selected), collects non-gating
/// SQLite `EXPLAIN QUERY PLAN` diagnostics for selected DB cases, executes pure-CPU cases
/// synchronously without Tokio `block_on` overhead, and constructs `RunOut` / `extra_info` JSON
/// strictly once per round outside the timed iteration loop.
pub fn register_cases(
    init: &InitCtx,
    suite: &mut Suite,
    rt: &Rc<Runtime>,
    db_handles: Option<&(Rc<Db>, Rc<FixtureHandles>)>,
    scale_entries: usize,
) -> Result<()> {
    let needs_core = ALL_CASES.iter().any(|meta| !meta.kind.uses_db() && init.selected(meta.id));
    let corpus = if needs_core { Some(Rc::new(CoreBenchCorpus::build()?)) } else { None };
    // Tracks read-cache invalidation epochs so warm-cached cases prime once initially (and only
    // re-prime if a cold case invalidated the read caches in between), rather than running an
    // unmeasured extra query before every single measured round.
    let invalidation_epoch = Rc::new(Cell::new(1_u64));

    for meta in ALL_CASES {
        if !init.selected(meta.id) {
            continue;
        }
        let explain_diag = if let Some((db, handles)) = db_handles {
            rt.block_on(collect_explain_for_case(db, handles, meta.kind))?
        } else {
            None
        };
        let opts = base_case_opts(meta, explain_diag);
        let rt_c = Rc::clone(rt);
        let corpus_c = corpus.as_ref().map(Rc::clone);
        let db_h = db_handles.map(|(db, h)| (Rc::clone(db), Rc::clone(h)));

        let run_outcome = move || -> Result<CaseRunOutcome> {
            let h_ref = db_h.as_ref().map(|(_, h)| h.as_ref());
            if meta.kind.is_sync() {
                execute_sync_case(h_ref, corpus_c.as_deref(), meta.kind)
            } else {
                let db_ref = db_h.as_ref().map(|(db, _)| db.as_ref());
                let c_ref = corpus_c.as_deref();
                rt_c.block_on(execute_db_case(db_ref, h_ref, c_ref, meta.kind))
            }
        };

        let h_meta = db_handles.map(|(_, h)| Rc::clone(h));
        let to_run_out = move |outcome: CaseRunOutcome| -> RunOut {
            outcome_to_run_out(&outcome, h_meta.as_deref(), scale_entries, meta.kind.uses_db())
        };
        if meta.kind.needs_cold_cache_invalidation() {
            let rt_inv = Rc::clone(rt);
            let db_inv = db_handles
                .map(|(db, _)| Rc::clone(db))
                .ok_or_else(|| anyhow::anyhow!("Missing DB handle for case '{}'", meta.id))?;
            let epoch_inv = Rc::clone(&invalidation_epoch);
            suite.case_timed(meta.id, opts, move |ctx| {
                ctx.measure_each_try_then(
                    |_| {
                        epoch_inv.set(epoch_inv.get().wrapping_add(1));
                        rt_inv.block_on(invalidate_read_caches(&db_inv))
                    },
                    |()| run_outcome(),
                    &to_run_out,
                )
            });
        } else if meta.kind.is_warm_cached_case() {
            let epoch_warm = Rc::clone(&invalidation_epoch);
            let primed_epoch: Cell<Option<u64>> = Cell::new(None);
            suite.case_timed(meta.id, opts, move |ctx| {
                let current_epoch = epoch_warm.get();
                if primed_epoch.get() != Some(current_epoch) {
                    // Prime the read cache once initially or after a cold case invalidated caches,
                    // keeping consecutive warm rounds free of unmeasured priming work.
                    let _ = run_outcome()?;
                    primed_epoch.set(Some(current_epoch));
                }
                ctx.measure_try_then(|_| run_outcome(), &to_run_out)
            });
        } else {
            suite.case_timed(meta.id, opts, move |ctx| {
                ctx.measure_try_then(|_| run_outcome(), &to_run_out)
            });
        }
    }
    Ok(())
}

fn base_case_opts(meta: CaseMeta, explain: Option<String>) -> CaseOpts {
    CaseOpts {
        group: Some(meta.group.to_owned()),
        target_ms: Some(DEFAULT_TARGET_MS),
        diagnostics_json: explain.map(|plan| json!({ "explain": plan }).to_string()),
        ..Default::default()
    }
}

fn item_filter_for_case(kind: CaseKind, handles: Option<&FixtureHandles>) -> Option<ItemFilter> {
    match kind {
        CaseKind::InboxUnreadAll => Some(ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            per_page: Some(50),
            ..Default::default()
        }),
        CaseKind::InboxUnreadArticles => Some(ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            content_type: Some(ContentType::Article),
            per_page: Some(50),
            ..Default::default()
        }),
        CaseKind::InboxArchivedAll => Some(ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Archived),
            per_page: Some(50),
            ..Default::default()
        }),
        CaseKind::InboxFeedScoped => handles.map(|h| ItemFilter {
            inbox_only: Some(true),
            status: Some(ItemStatusFilter::Unread),
            feed_id: Some(h.primary_feed_id.clone()),
            per_page: Some(50),
            ..Default::default()
        }),
        CaseKind::InboxTagScoped => handles.map(|h| ItemFilter {
            status: Some(ItemStatusFilter::Unread),
            tag_id: Some(h.primary_tag_id.clone()),
            per_page: Some(50),
            ..Default::default()
        }),
        _ => None,
    }
}

fn format_explain_compact(lines: &[String]) -> Option<String> {
    if lines.is_empty() {
        return None;
    }
    let joined = lines.join(" | ");
    if joined.chars().count() <= EXPLAIN_MAX_CHARS {
        return Some(joined);
    }
    let mut out: String = joined.chars().take(EXPLAIN_MAX_CHARS.saturating_sub(3)).collect();
    out.push_str("...");
    Some(out)
}

async fn collect_explain_for_case(
    db: &Db,
    handles: &FixtureHandles,
    kind: CaseKind,
) -> Result<Option<String>> {
    if let Some(filter) = item_filter_for_case(kind, Some(handles)) {
        let lines = db.items().explain_list_filtered_page(&filter).await?;
        return Ok(format_explain_compact(&lines));
    }
    let lines = match kind {
        CaseKind::InboxCountUnreadCold | CaseKind::InboxCountUnreadWarm => {
            db.items().explain_count_unread().await?
        }
        CaseKind::InboxBatchDismissSummary => {
            db.items().explain_archive_batch_unbounded(None, None).await?
        }
        CaseKind::FeedsListCold | CaseKind::FeedsListWarm => db.feeds().explain_list().await?,
        CaseKind::TagsListCold | CaseKind::TagsListWarm => db.tags().explain_list().await?,
        CaseKind::InboxUnreadAll
        | CaseKind::InboxUnreadArticles
        | CaseKind::InboxArchivedAll
        | CaseKind::InboxFeedScoped
        | CaseKind::InboxTagScoped
        | CaseKind::HomeConcurrentBootstrap
        | CaseKind::RankingEpSolve
        | CaseKind::CoreHtmlParse
        | CaseKind::CoreMathRuns
        | CaseKind::CoreDeArrowParse => return Ok(None),
    };
    Ok(format_explain_compact(&lines))
}

fn outcome_to_run_out(
    outcome: &CaseRunOutcome,
    handles: Option<&FixtureHandles>,
    scale_entries: usize,
    uses_db: bool,
) -> RunOut {
    let extra_info = if uses_db {
        let (total_entries, feed_count) =
            handles.map_or((0, 0), |h| (h.total_entries, h.feed_count));
        json!({
            "scale": scale_entries,
            "result_count": outcome.result_count,
            "total_entries": total_entries,
            "feed_count": feed_count,
        })
    } else {
        json!({
            "scale": scale_entries,
            "result_count": outcome.result_count,
        })
    };
    RunOut::parity(outcome.parity.clone()).with_extra_info_json(extra_info.to_string())
}

pub async fn invalidate_read_caches(db: &Db) -> Result<()> {
    let mut tx = db.begin_write().await?;
    let res = sqlx::query(
        "UPDATE sync_clock SET read_cache_version = read_cache_version + 1 WHERE id = 1",
    )
    .execute(tx.conn())
    .await?;
    anyhow::ensure!(
        res.rows_affected() == 1,
        "invalidate_read_caches expected sync_clock id=1 row to exist, affected {} rows",
        res.rows_affected()
    );
    tx.commit_without_fts_flush().await?;
    Ok(())
}

pub async fn execute_case_once(
    db: Option<&Db>,
    handles: Option<&FixtureHandles>,
    corpus: &CoreBenchCorpus,
    kind: CaseKind,
) -> Result<CaseRunOutcome> {
    if kind.is_sync() {
        execute_sync_case(handles, Some(corpus), kind)
    } else {
        execute_db_case(db, handles, Some(corpus), kind).await
    }
}

fn execute_sync_case(
    handles: Option<&FixtureHandles>,
    corpus: Option<&CoreBenchCorpus>,
    kind: CaseKind,
) -> Result<CaseRunOutcome> {
    let require_corpus =
        || corpus.ok_or_else(|| anyhow::anyhow!("Benchmark case requires CoreBenchCorpus"));
    match kind {
        CaseKind::RankingEpSolve => {
            let handles =
                handles.ok_or_else(|| anyhow::anyhow!("Benchmark case requires FixtureHandles"))?;
            let comps =
                extract_ep_components(&handles.ranking_item_ids, &handles.ranking_orderings);
            let mut h = Fnv1a64::default();
            let mut solved_items = 0usize;
            for comp in &comps {
                if let Some(scores) = solve_ep_component(comp) {
                    solved_items += scores.len();
                    for score in scores {
                        #[expect(clippy::cast_possible_truncation)]
                        let mean_q = (score.mean * 1_000_000.0).round() as i64;
                        #[expect(clippy::cast_possible_truncation)]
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
            let corpus = require_corpus()?;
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
            hash_html_canonical(&mut h, &cleaned);
            Ok(CaseRunOutcome {
                parity: format!("len={}:{}", cleaned.len(), h.finish_hex()),
                result_count: cleaned.len(),
            })
        }
        CaseKind::CoreMathRuns => {
            let corpus = require_corpus()?;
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
            let corpus = require_corpus()?;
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
        _ => anyhow::bail!("CaseKind {kind:?} is asynchronous and must run via execute_db_case"),
    }
}

#[expect(clippy::too_many_lines)]
async fn execute_db_case(
    db: Option<&Db>,
    handles: Option<&FixtureHandles>,
    _corpus: Option<&CoreBenchCorpus>,
    kind: CaseKind,
) -> Result<CaseRunOutcome> {
    let require_db = || db.ok_or_else(|| anyhow::anyhow!("Benchmark case requires DB handle"));
    match kind {
        CaseKind::InboxUnreadAll
        | CaseKind::InboxUnreadArticles
        | CaseKind::InboxArchivedAll
        | CaseKind::InboxFeedScoped
        | CaseKind::InboxTagScoped => {
            let db = require_db()?;
            let filter = item_filter_for_case(kind, handles)
                .ok_or_else(|| anyhow::anyhow!("Benchmark case requires FixtureHandles"))?;
            let page = db.items().list_filtered_page(&filter).await?;
            Ok(hash_item_page(&page.items, page.has_more))
        }
        CaseKind::InboxCountUnreadCold | CaseKind::InboxCountUnreadWarm => {
            let db = require_db()?;
            let n = db.items().count_unread().await?;
            Ok(CaseRunOutcome {
                parity: format!("count={n}"),
                result_count: usize::try_from(n).unwrap_or(0),
            })
        }
        CaseKind::InboxBatchDismissSummary => {
            let db = require_db()?;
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
            let db = require_db()?;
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
            let db = require_db()?;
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
            let db = require_db()?;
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
        CaseKind::RankingEpSolve
        | CaseKind::CoreHtmlParse
        | CaseKind::CoreMathRuns
        | CaseKind::CoreDeArrowParse => {
            anyhow::bail!("Synchronous CaseKind {kind:?} must run via execute_sync_case")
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

/// Hashes sanitized HTML deterministically across processes even when `ammonia`/`html5ever`
/// emits tag attributes in randomized `HashMap` iteration order.
fn hash_html_canonical(h: &mut Fnv1a64, html: &str) {
    let mut rest = html;
    let mut attrs: Vec<&str> = Vec::new();
    while let Some(lt) = rest.find('<') {
        if lt > 0 {
            h.update_bytes(b"T");
            h.update_str(&rest[..lt]);
        }
        let after_lt = &rest[lt + 1..];
        if let Some(comment_rest) = after_lt.strip_prefix("!--") {
            if let Some(end_c) = comment_rest.find("-->") {
                h.update_bytes(b"C");
                h.update_str(&comment_rest[..end_c]);
                rest = &comment_rest[end_c + 3..];
                continue;
            }
            h.update_bytes(b"T");
            h.update_str(&rest[lt..]);
            return;
        }
        let Some(gt) = find_html_tag_end(after_lt) else {
            h.update_bytes(b"T");
            h.update_str(&rest[lt..]);
            return;
        };
        let mut tag_body = after_lt[..gt].trim();
        let self_closing = tag_body.ends_with('/');
        if self_closing {
            tag_body = tag_body[..tag_body.len() - 1].trim_end();
        }
        attrs.clear();
        let tag_name = tag_body.find(char::is_whitespace).map_or(tag_body, |ws| {
            let mut attr_rest = tag_body[ws..].trim_start();
            while !attr_rest.is_empty() {
                let end = next_html_attr_end(attr_rest);
                attrs.push(attr_rest[..end].trim());
                attr_rest = attr_rest[end..].trim_start();
            }
            attrs.sort_unstable();
            &tag_body[..ws]
        });
        h.update_bytes(b"<");
        h.update_str(tag_name);
        for attr in &attrs {
            h.update_bytes(b"A");
            h.update_str(attr);
        }
        if self_closing {
            h.update_bytes(b"/");
        }
        h.update_bytes(b">");
        rest = &after_lt[gt + 1..];
    }
    if !rest.is_empty() {
        h.update_bytes(b"T");
        h.update_str(rest);
    }
}

fn find_html_tag_end(s: &str) -> Option<usize> {
    let mut quote: Option<char> = None;
    for (idx, ch) in s.char_indices() {
        match quote {
            Some(q) if ch == q => quote = None,
            None if ch == '"' || ch == '\'' => quote = Some(ch),
            None if ch == '>' => return Some(idx),
            Some(_) | None => {}
        }
    }
    None
}

fn next_html_attr_end(s: &str) -> usize {
    let mut quote: Option<char> = None;
    for (idx, ch) in s.char_indices() {
        match quote {
            Some(q) if ch == q => quote = None,
            None if ch == '"' || ch == '\'' => quote = Some(ch),
            None if ch.is_whitespace() => return idx,
            Some(_) | None => {}
        }
    }
    s.len()
}

/// Deterministic 64-bit FNV-1a hasher for compact cross-run parity digests.
#[derive(Debug, Clone, Copy)]
struct Fnv1a64(u64);

impl Default for Fnv1a64 {
    fn default() -> Self {
        Self(0xcbf2_9ce4_8422_2325)
    }
}

impl Fnv1a64 {
    fn update_bytes(&mut self, bytes: &[u8]) {
        for &b in bytes {
            self.0 ^= u64::from(b);
            self.0 = self.0.wrapping_mul(0x0100_0000_01b3);
        }
    }

    fn update_str(&mut self, s: &str) {
        self.update_bytes(s.as_bytes());
        self.update_bytes(&[0xff]);
    }

    fn update_u64(&mut self, v: u64) {
        self.update_bytes(&v.to_le_bytes());
    }

    fn update_i64(&mut self, v: i64) {
        self.update_bytes(&v.to_le_bytes());
    }

    #[must_use]
    fn finish_hex(self) -> String {
        format!("{:016x}", self.0)
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::{CaseRunOutcome, Fnv1a64, hash_html_canonical, outcome_to_run_out};

    fn canonical_digest(html: &str) -> String {
        let mut h = Fnv1a64::default();
        hash_html_canonical(&mut h, html);
        h.finish_hex()
    }

    #[test]
    fn hash_html_canonical_is_invariant_across_attribute_permutations_and_tricky_syntax() {
        // Basic attribute reordering.
        assert_eq!(
            canonical_digest(r#"<a href="/x" rel="noopener noreferrer">hi</a>"#),
            canonical_digest(r#"<a rel="noopener noreferrer" href="/x">hi</a>"#),
        );
        // `>` inside quoted attribute values must not prematurely close the tag.
        assert_eq!(
            canonical_digest(r#"<a title="a > b" href="/x">ok</a>"#),
            canonical_digest(r#"<a href="/x" title="a > b">ok</a>"#),
        );
        assert_eq!(
            canonical_digest("<a title='a > b' href='/x'>ok</a>"),
            canonical_digest("<a href='/x' title='a > b'>ok</a>"),
        );
        // Compact and spaced self-closing tags stay invariant across attribute permutations.
        assert_eq!(
            canonical_digest(r#"<img src="a" alt="b"/>"#),
            canonical_digest(r#"<img alt="b" src="a"/>"#),
        );
        assert_eq!(
            canonical_digest(r#"<img src="a" alt="b"/>"#),
            canonical_digest(r#"<img alt="b" src="a" />"#),
        );
        // Boolean attributes alongside valued attributes.
        assert_eq!(
            canonical_digest(r#"<input disabled type="text" readonly>"#),
            canonical_digest(r#"<input readonly disabled type="text">"#),
        );
        // Comments preserve exact order (never sorted as attributes) and tolerate `>` inside.
        assert_ne!(
            canonical_digest("<!-- alpha > beta --><p>x</p>"),
            canonical_digest("<!-- beta > alpha --><p>x</p>"),
        );
        // Domain separation prevents text vs tag collisions and malformed unclosed tags don't panic.
        assert_ne!(canonical_digest("<p>ab</p>"), canonical_digest("pab"));
        let _ = canonical_digest("<div class=\"unclosed");
        let _ = canonical_digest("<!-- unclosed comment");
    }

    #[test]
    fn outcome_to_run_out_emits_valid_extra_info_json() {
        let outcome = CaseRunOutcome { parity: "n=3:abc".to_owned(), result_count: 3 };
        let non_db = outcome_to_run_out(&outcome, None, 2_000, false);
        assert_eq!(non_db.parity.as_deref(), Some("n=3:abc"));
        let parsed: serde_json::Value =
            serde_json::from_str(non_db.extra_info_json.as_deref().unwrap()).unwrap();
        assert_eq!(parsed["scale"], 2_000);
        assert_eq!(parsed["result_count"], 3);
        assert!(parsed.get("total_entries").is_none());
    }
}
