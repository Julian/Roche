use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use axum::{
    Json,
    extract::State,
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
};
use serde::{Deserialize, Serialize};

use super::{
    ViewHydrationInput, links::web_primary_open_url, sanitize_catalog_creators,
    sanitize_collection_plain_fields,
};
use crate::{
    api::{
        error::{ApiError, ProblemJson, ProblemPath, ProblemQuery},
        http_auth::{
            RequestSecurityContext, append_set_cookie, build_cookie, extract_named_cookie,
        },
    },
    db::{CatalogEntry, CollectionSummary, ComparisonRecord},
    ranking::{MAX_FOCUSED_CUSTOM_ROUNDS, MAX_K_DEFAULT, MIN_K, focused_safety_round_cap},
    service::{RankSessionRequest, RankedEntryRow, RocheService},
};

const RANK_K_COOKIE_NAME: &str = "roche_rank_k";
const PREF_COOKIE_MAX_AGE_SECS: u64 = 365 * 24 * 60 * 60;
const MAX_COVERED_CLUSTERS: usize = 12;
const MAX_COVERED_TOKENS_PER_CLUSTER: usize = MAX_K_DEFAULT * 2;
const MAX_EXCLUDED_TOKENS: usize = 24;

#[must_use]
fn extract_rank_k_cookie(headers: &HeaderMap) -> Option<usize> {
    let raw = extract_named_cookie(headers, RANK_K_COOKIE_NAME)?;
    let parsed = raw.parse::<usize>().ok()?;
    (MIN_K..=MAX_K_DEFAULT).contains(&parsed).then_some(parsed)
}

fn append_rank_k_set_cookie(resp: &mut Response, rank_k: usize, secure: bool) {
    let clamped = rank_k.clamp(MIN_K, MAX_K_DEFAULT);
    let cookie = build_cookie(
        RANK_K_COOKIE_NAME,
        clamped.to_string(),
        PREF_COOKIE_MAX_AGE_SECS,
        false,
        secure,
    );
    append_set_cookie(resp, &cookie.to_string());
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct RankSessionApiQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    want: bool,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    focus: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    round: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    skip: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    max_rounds: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    min_rounds: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    done: bool,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    random: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    covered: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    excluded: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    add_covered: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    round_excluded: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    active_ids: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    k: Option<usize>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[allow(clippy::struct_excessive_bools)]
pub(in crate::api) struct RankSessionPayload {
    collection: CollectionSummary,
    want: bool,
    is_priority_scope: bool,
    comparison_count: usize,
    total_rows: usize,
    compared_rows: usize,
    round: usize,
    skip: usize,
    max_rounds: usize,
    focus_id: Option<String>,
    focus_row: Option<RankedEntryRow>,
    focus_is_compared: bool,
    focus_compared_rank: Option<usize>,
    #[cfg_attr(test, ts(type = "TierLetter | null"))]
    focus_compared_tier: Option<char>,
    cluster: Vec<CatalogEntry>,
    priority_ids: Vec<String>,
    artist_links: HashMap<String, String>,
    open_urls: HashMap<String, String>,
    title_html: HashMap<String, String>,
    title_plain: HashMap<String, String>,
    covered: String,
    excluded: String,
    skip_covered: String,
    skip_notice: Option<String>,
    settled: bool,
    focus_missing: bool,
}

fn short_cluster_token_slice(id: &str) -> &str {
    match id.char_indices().nth(8) {
        Some((idx, _)) => &id[..idx],
        None => id,
    }
}

fn short_cluster_token(id: &str) -> String {
    short_cluster_token_slice(id).to_owned()
}

fn cluster_signature_from_ids(ids: &[&str]) -> String {
    let mut tokens: Vec<String> = ids.iter().map(|id| short_cluster_token(id)).collect();
    tokens.sort_unstable();
    tokens.dedup();
    tokens.join(".")
}

fn parse_covered_signatures(raw: Option<&str>) -> Vec<HashSet<String>> {
    raw.map(str::trim).filter(|s| !s.is_empty()).map_or_default(|s| {
        s.split('|')
            .filter(|part| !part.is_empty())
            .take(MAX_COVERED_CLUSTERS)
            .map(|part| {
                part.split('.')
                    .filter(|tok| !tok.is_empty())
                    .take(MAX_COVERED_TOKENS_PER_CLUSTER)
                    .map(ToOwned::to_owned)
                    .collect::<HashSet<_>>()
            })
            .filter(|set| !set.is_empty())
            .collect()
    })
}

fn append_covered_signature(existing: Option<&str>, sig: &str) -> String {
    let mut list: Vec<&str> = existing
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map_or_default(|s| s.split('|').filter(|p| !p.is_empty()).collect());
    if !sig.is_empty() && !list.contains(&sig) {
        list.push(sig);
    }
    if list.len() > MAX_COVERED_CLUSTERS {
        list.drain(0..(list.len() - MAX_COVERED_CLUSTERS));
    }
    list.join("|")
}

fn parse_excluded_tokens(raw: Option<&str>) -> HashSet<String> {
    raw.map(str::trim).filter(|s| !s.is_empty()).map_or_default(|s| {
        let mut list: Vec<&str> = s.split('.').filter(|p| !p.is_empty()).collect();
        if list.len() > MAX_EXCLUDED_TOKENS {
            list.drain(0..(list.len() - MAX_EXCLUDED_TOKENS));
        }
        list.into_iter().map(ToOwned::to_owned).collect()
    })
}

fn merge_excluded_tokens(
    existing: Option<&str>,
    newly_excluded_ids: &[&str],
    submitted_tokens: &HashSet<String>,
) -> String {
    let mut list: Vec<String> =
        existing.map(str::trim).filter(|s| !s.is_empty()).map_or_default(|s| {
            s.split('.')
                .filter(|p| !p.is_empty() && !submitted_tokens.contains(*p))
                .map(ToOwned::to_owned)
                .collect()
        });
    for &raw_id in newly_excluded_ids {
        let tok = short_cluster_token(raw_id);
        if !tok.is_empty() && !submitted_tokens.contains(&tok) && !list.contains(&tok) {
            list.push(tok);
        }
    }
    if list.len() > MAX_EXCLUDED_TOKENS {
        list.drain(0..(list.len() - MAX_EXCLUDED_TOKENS));
    }
    list.join(".")
}

fn is_cluster_ids_covered(cluster_ids: &[String], covered: &[HashSet<String>]) -> bool {
    if cluster_ids.is_empty() || covered.is_empty() {
        return false;
    }
    covered
        .iter()
        .any(|prev| cluster_ids.iter().all(|id| prev.contains(short_cluster_token_slice(id))))
}

fn parse_csv_ids(raw: Option<&str>) -> Vec<&str> {
    raw.map_or_default(|s| s.split(',').map(str::trim).filter(|id| !id.is_empty()).collect())
}

fn resolve_rank_session_tokens(q: &RankSessionApiQuery) -> (String, String) {
    let add_covered_ids = parse_csv_ids(q.add_covered.as_deref());
    let effective_covered = if add_covered_ids.is_empty() {
        append_covered_signature(q.covered.as_deref(), "")
    } else {
        append_covered_signature(
            q.covered.as_deref(),
            &cluster_signature_from_ids(&add_covered_ids),
        )
    };
    let round_excluded_ids = parse_csv_ids(q.round_excluded.as_deref());
    let active_tokens: HashSet<String> =
        parse_csv_ids(q.active_ids.as_deref()).into_iter().map(short_cluster_token).collect();
    let effective_excluded = if round_excluded_ids.is_empty() && active_tokens.is_empty() {
        merge_excluded_tokens(q.excluded.as_deref(), &[], &HashSet::new())
    } else {
        merge_excluded_tokens(q.excluded.as_deref(), &round_excluded_ids, &active_tokens)
    };
    (effective_covered, effective_excluded)
}

fn collect_focused_skip_tokens(
    focus_id: &str,
    covered_sets: &[HashSet<String>],
) -> HashSet<String> {
    let focus_tok = short_cluster_token_slice(focus_id);
    let mut tokens = HashSet::new();
    for set in covered_sets {
        if set.contains(focus_tok) {
            for tok in set {
                if tok.as_str() != focus_tok {
                    tokens.insert(tok.clone());
                }
            }
        }
    }
    tokens
}

pub(in crate::api) async fn rank_session_get(
    State(service): State<Arc<RocheService>>,
    headers: HeaderMap,
    ProblemPath(slug): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<RankSessionApiQuery>,
) -> Result<Json<RankSessionPayload>, ApiError> {
    let round = q.round.unwrap_or(0);
    let skip_count = q.skip.unwrap_or(0);
    let explicit_k = q.k.map(|v| v.clamp(MIN_K, MAX_K_DEFAULT));
    let cookie_k = extract_rank_k_cookie(&headers);
    let effective_k = explicit_k.or(cookie_k).unwrap_or(MAX_K_DEFAULT).clamp(MIN_K, MAX_K_DEFAULT);
    let default_cap = focused_safety_round_cap(effective_k);
    let effective_max_rounds =
        q.max_rounds.unwrap_or(default_cap).clamp(1, MAX_FOCUSED_CUSTOM_ROUNDS);
    let effective_min_rounds = q.min_rounds.unwrap_or(0).min(effective_max_rounds);

    let is_random = q.random == Some(1);
    let focus_clean = q.focus.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let (effective_covered, effective_excluded) = resolve_rank_session_tokens(&q);
    let covered_sets = parse_covered_signatures(Some(&effective_covered));
    let excluded_tokens = parse_excluded_tokens(Some(&effective_excluded));
    let skip_faced_tokens: Option<HashSet<String>> = if skip_count > 0
        && !is_random
        && let Some(fid) = focus_clean
    {
        let canonical_skip_focus =
            service.db().catalog().follow_merged_id(fid).await?.unwrap_or_else(|| fid.to_owned());
        let tokens = collect_focused_skip_tokens(&canonical_skip_focus, &covered_sets);
        (!tokens.is_empty()).then_some(tokens)
    } else {
        None
    };

    let mut session = service
        .catalog()
        .prepare_rank_session(
            &RankSessionRequest {
                slug_or_id: &slug,
                want: q.want,
                focus_id: focus_clean,
                done: q.done,
                random: is_random,
                max_rounds: effective_max_rounds,
                min_rounds: effective_min_rounds,
                round,
                skip_count,
                effective_k,
                excluded_tokens: Some(&excluded_tokens),
                session_faced_tokens: skip_faced_tokens.as_ref(),
            },
            short_cluster_token_slice,
            |cand_ids| is_cluster_ids_covered(cand_ids, &covered_sets),
        )
        .await?;

    let effective_want = q.want || session.is_priority_scope;
    let settled = session.cluster.entries.len() < 2;
    let dealt_ids: Vec<&str> = session.cluster.entries.iter().map(|e| e.id.as_str()).collect();
    let skip_covered =
        append_covered_signature(Some(&effective_covered), &cluster_signature_from_ids(&dealt_ids));
    let (meta, open_urls) = hydrate_and_sanitize_rank_session(&service, &mut session).await;
    let resolved_focus_id = if is_random {
        None
    } else {
        session
            .focus_row
            .as_ref()
            .map(|r| r.entry.id.clone())
            .or_else(|| focus_clean.map(ToOwned::to_owned))
    };

    Ok(Json(RankSessionPayload {
        collection: session.collection,
        want: effective_want,
        is_priority_scope: session.is_priority_scope,
        comparison_count: session.comparison_count,
        total_rows: session.total_rows,
        compared_rows: session.compared_rows,
        round,
        skip: skip_count,
        max_rounds: effective_max_rounds,
        focus_id: resolved_focus_id,
        focus_row: session.focus_row,
        focus_is_compared: session.focus_is_compared,
        focus_compared_rank: session.focus_compared_rank,
        focus_compared_tier: session.focus_compared_tier,
        cluster: session.cluster.entries,
        priority_ids: session.cluster.priority_ids,
        artist_links: meta.artist_links,
        open_urls,
        title_html: meta.title_html,
        title_plain: meta.title_plain,
        covered: effective_covered,
        excluded: effective_excluded,
        skip_covered,
        skip_notice: session.skip_notice,
        settled,
        focus_missing: session.focus_missing,
    }))
}

async fn hydrate_and_sanitize_rank_session(
    service: &RocheService,
    session: &mut crate::service::RankSessionSelection,
) -> (super::HydratedViewMeta, HashMap<String, String>) {
    let mut hydration = ViewHydrationInput::default();
    let mut open_urls = HashMap::new();
    for entry in &session.cluster.entries {
        hydration.push_entry(entry, false);
        if let Some(u) = web_primary_open_url(entry) {
            open_urls.insert(entry.id.clone(), u);
        }
    }
    if let Some(ref fr) = session.focus_row {
        hydration.push_title(&fr.entry.id, &fr.entry.title);
    }
    let meta = hydration.hydrate(service).await;

    sanitize_collection_plain_fields(&mut session.collection);
    for entry in &mut session.cluster.entries {
        sanitize_catalog_creators(entry);
    }
    if let Some(ref mut fr) = session.focus_row {
        sanitize_catalog_creators(&mut fr.entry);
    }
    (meta, open_urls)
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct RankSubmitRequest {
    ordering: Vec<Vec<String>>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    want: bool,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    covered: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    excluded: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    round_excluded: Vec<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    k: Option<usize>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct RankSubmitResponse {
    comparison: ComparisonRecord,
    next_covered: String,
    next_excluded: String,
    undo_excluded: Option<String>,
    want: bool,
}

pub(in crate::api) async fn rank_session_submit(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(slug): ProblemPath<String>,
    ProblemJson(req): ProblemJson<RankSubmitRequest>,
) -> Result<Response, ApiError> {
    let secure = sec.forwarded_https;
    let total_cards: usize = req.ordering.iter().map(Vec::len).sum();
    if total_cards < MIN_K {
        return Err(ApiError::bad_request("Invalid comparison ordering"));
    }

    let (effective_want, scope_col_id) = if req.want {
        let col = service.db().catalog().get_or_create_want_collection(&slug).await?;
        (true, Some(col.id))
    } else {
        service.catalog().resolve_ranking_scope(&slug, false).await?
    };

    let comparison =
        service.catalog().append_comparison(scope_col_id.as_deref(), &req.ordering, None).await?;

    let submitted_ids: Vec<&str> =
        req.ordering.iter().flat_map(|g| g.iter().map(String::as_str)).collect();
    let submitted_sig = cluster_signature_from_ids(&submitted_ids);
    let next_covered = append_covered_signature(req.covered.as_deref(), &submitted_sig);
    let submitted_tokens: HashSet<String> =
        submitted_ids.iter().map(|id| short_cluster_token(id)).collect();
    let newly_excluded_refs: Vec<&str> =
        req.round_excluded.iter().map(String::as_str).filter(|s| !s.is_empty()).collect();
    let prev_excluded = req.excluded.as_deref().unwrap_or("");
    let next_excluded =
        merge_excluded_tokens(Some(prev_excluded), &newly_excluded_refs, &submitted_tokens);
    let undo_excluded = (next_excluded != prev_excluded).then(|| prev_excluded.to_owned());

    let mut resp = (
        StatusCode::CREATED,
        Json(RankSubmitResponse {
            comparison,
            next_covered,
            next_excluded,
            undo_excluded,
            want: effective_want,
        }),
    )
        .into_response();
    if let Some(k_val) = req.k {
        append_rank_k_set_cookie(&mut resp, k_val.clamp(MIN_K, MAX_K_DEFAULT), secure);
    }
    Ok(resp)
}

pub(in crate::api) async fn comparison_undo_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<StatusCode, ApiError> {
    let _ = service.catalog().delete_comparison_returning_scope(&id).await?;
    Ok(StatusCode::NO_CONTENT)
}

#[cfg(test)]
mod tests {
    use axum::{
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use serde_json::Value;
    use tower::ServiceExt as _;

    use crate::{
        api::ApiRoutes,
        db::{Db, UpsertEntryInput},
        domain::{CollectionRole, ConsumptionStatus, EntryKind},
        ingest::FeedFetcher,
        service::create_device_token,
    };

    #[derive(Clone)]
    struct DummyRankFetcher;

    impl FeedFetcher for DummyRankFetcher {
        fn fetch_feed(
            &self,
            _url: &url::Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unused")))
        }
    }

    #[tokio::test]
    async fn rank_session_get_emits_title_plain_and_canonical_covered_excluded_tokens() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "rank-session-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyRankFetcher);

        let col = db
            .catalog()
            .create_manual_collection(
                "Papers $O(n \\log n)$",
                Some("math-papers"),
                CollectionRole::List,
                None,
                None,
            )
            .await
            .expect("create collection");

        let mut ids = Vec::new();
        for (idx, title) in [
            "Order $a \\ll b \\gg c$ and $\\alpha \\le \\beta$",
            "Fraction $\\frac{1}{2}$ in $\\mathbb{R}$",
            "Complexity $O(n \\log n)$",
        ]
        .into_iter()
        .enumerate()
        {
            let entry = db
                .catalog()
                .upsert_entry(&UpsertEntryInput {
                    id: Some(format!("paper{idx}000-full-uuid")),
                    kind: Some(EntryKind::Paper),
                    title: title.to_owned(),
                    creators: vec!["Alice &amp; Bob".to_owned()],
                    url: None,
                    published_at: None,
                    release_year: Some(2025),
                    summary: None,
                    thumbnail_url: None,
                    metadata: None,
                    identifiers: Vec::new(),
                    parent_collection_id: Some(col.id.clone()),
                    parent_position: None,
                })
                .await
                .expect("upsert entry");
            db.catalog()
                .log_consumption(&entry.id, ConsumptionStatus::Consumed, None, None)
                .await
                .expect("log consumed");
            ids.push(entry.id);
        }

        let req = Request::builder()
            .method("GET")
            .uri(format!(
                "/api/v1/catalog/rank/math-papers/session?excluded=paper000&add_covered={},{}&round_excluded={}&active_ids={}",
                ids[1], ids[0], ids[2], ids[0]
            ))
            .header(header::AUTHORIZATION, &auth)
            .body(Body::empty())
            .expect("build request");
        let resp = app.oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = to_bytes(resp.into_body(), usize::MAX).await.expect("read body");
        let json: Value = serde_json::from_slice(&bytes).expect("parse json");

        assert_eq!(json["collection"]["title"], "Papers O(n log n)");
        assert_eq!(json["covered"], "paper000.paper100");
        // paper000 was removed via active_ids, paper200 was added via round_excluded.
        assert_eq!(json["excluded"], "paper200");
        let cluster = json["cluster"].as_array().expect("cluster array");
        assert!(cluster.len() >= 2, "expected rankable cluster of at least 2 entries");
        assert!(
            json["skip_covered"].as_str().expect("skip_covered").starts_with("paper000.paper100")
        );
        // Verify title_plain strips inline LaTeX accurately for dealt entries.
        for entry in cluster {
            let id = entry["id"].as_str().expect("entry id");
            let plain = json["title_plain"][id].as_str().expect("title_plain entry");
            assert!(!plain.contains('$'), "title_plain should strip delimiters: {plain}");
            assert_eq!(entry["creators"][0], "Alice & Bob");
        }
        assert_eq!(json["title_plain"][&ids[0]], "Order a ≪ b ≫ c and α ≤ β");
        assert_eq!(json["title_plain"][&ids[1]], "Fraction 1/2 in ℝ");
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn rank_session_get_adapts_max_rounds_by_k_and_honors_min_rounds_and_skip() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "rank-adaptive-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyRankFetcher);

        let col = db
            .catalog()
            .create_manual_collection(
                "Adaptive List",
                Some("adaptive-list"),
                CollectionRole::List,
                None,
                None,
            )
            .await
            .expect("create collection");

        let mut ids = Vec::new();
        for idx in 0..15usize {
            let entry = db
                .catalog()
                .upsert_entry(&UpsertEntryInput {
                    id: Some(format!("adap{idx:04}-full-uuid")),
                    kind: Some(EntryKind::Book),
                    title: format!("Book {idx:02}"),
                    parent_collection_id: Some(col.id.clone()),
                    ..UpsertEntryInput::default()
                })
                .await
                .expect("upsert entry");
            db.catalog()
                .log_consumption(&entry.id, ConsumptionStatus::Consumed, None, None)
                .await
                .expect("log consumed");
            ids.push(entry.id);
        }

        // Default `max_rounds` adapts to `effective_k` (k=5 => 10, k=3 => 12, k=2 => 14),
        // and custom `max_rounds` clamps to `MAX_FOCUSED_CUSTOM_ROUNDS` (50).
        for (query, expected_max) in
            [("", 10usize), ("?k=3", 12), ("?k=2", 14), ("?max_rounds=99", 50)]
        {
            let req = Request::builder()
                .method("GET")
                .uri(format!("/api/v1/catalog/rank/adaptive-list/session{query}"))
                .header(header::AUTHORIZATION, &auth)
                .body(Body::empty())
                .expect("build request");
            let resp = app.clone().oneshot(req).await.expect("oneshot");
            assert_eq!(resp.status(), StatusCode::OK);
            let bytes = to_bytes(resp.into_body(), usize::MAX).await.expect("read body");
            let json: Value = serde_json::from_slice(&bytes).expect("parse json");
            assert_eq!(json["max_rounds"], expected_max, "mismatch for query '{query}'");
        }

        // Calibrate `ids[0..14]` and push `ids[14]` cleanly to a settled position.
        for start in (0..13usize).step_by(2) {
            let end = (start + 5).min(14);
            let ord: Vec<Vec<String>> = ids[start..end].iter().map(|id| vec![id.clone()]).collect();
            db.catalog().append_comparison(None, &ord, None).await.expect("seed comp");
        }
        let focus_id = ids[14].clone();
        // Place `focus_id` directly between `ids[6]` and `ids[7]` over 3 rounds so immediate
        // neighbors above/below are faced and adaptive local settlement triggers.
        db.catalog()
            .append_comparison(
                None,
                &[
                    vec![ids[2].clone()],
                    vec![ids[5].clone()],
                    vec![focus_id.clone()],
                    vec![ids[8].clone()],
                    vec![ids[11].clone()],
                ],
                None,
            )
            .await
            .expect("round 1");
        db.catalog()
            .append_comparison(
                None,
                &[
                    vec![ids[4].clone()],
                    vec![ids[6].clone()],
                    vec![focus_id.clone()],
                    vec![ids[7].clone()],
                    vec![ids[9].clone()],
                ],
                None,
            )
            .await
            .expect("round 2");
        db.catalog()
            .append_comparison(
                None,
                &[
                    vec![ids[5].clone()],
                    vec![ids[6].clone()],
                    vec![focus_id.clone()],
                    vec![ids[7].clone()],
                    vec![ids[10].clone()],
                ],
                None,
            )
            .await
            .expect("round 3");

        // At round=3 without min_rounds, focused session settles adaptively.
        let settled_req = Request::builder()
            .method("GET")
            .uri(format!("/api/v1/catalog/rank/adaptive-list/session?focus={focus_id}&round=3"))
            .header(header::AUTHORIZATION, &auth)
            .body(Body::empty())
            .expect("build settled request");
        let settled_resp = app.clone().oneshot(settled_req).await.expect("oneshot settled");
        assert_eq!(settled_resp.status(), StatusCode::OK);
        let settled_bytes =
            to_bytes(settled_resp.into_body(), usize::MAX).await.expect("read settled body");
        let settled_json: Value =
            serde_json::from_slice(&settled_bytes).expect("parse settled json");
        assert_eq!(settled_json["settled"], true);
        assert_eq!(
            settled_json["cluster"].as_array().expect("settled cluster array").as_slice(),
            &[] as &[Value]
        );

        // Keep Refining (`min_rounds=5&max_rounds=8`) keeps dealing instead of re-settling.
        let refine_req = Request::builder()
            .method("GET")
            .uri(format!(
                "/api/v1/catalog/rank/adaptive-list/session?focus={focus_id}&round=3&min_rounds=5&max_rounds=8"
            ))
            .header(header::AUTHORIZATION, &auth)
            .body(Body::empty())
            .expect("build refine request");
        let refine_resp = app.clone().oneshot(refine_req).await.expect("oneshot refine");
        assert_eq!(refine_resp.status(), StatusCode::OK);
        let refine_bytes =
            to_bytes(refine_resp.into_body(), usize::MAX).await.expect("read refine body");
        let refine_json: Value = serde_json::from_slice(&refine_bytes).expect("parse refine json");
        assert_eq!(refine_json["settled"], false);
        assert_eq!(refine_json["max_rounds"], 8);
        assert!(refine_json["cluster"].as_array().expect("refine cluster array").len() >= 2);
        assert_eq!(refine_json["priority_ids"][0], focus_id);

        // Focused Skip (`skip=1` with covered cluster) bypasses settlement and avoids covered peers.
        let skip_covered = format!(
            "{}.{}.{}.{}.{}",
            super::short_cluster_token(&focus_id),
            super::short_cluster_token(&ids[5]),
            super::short_cluster_token(&ids[6]),
            super::short_cluster_token(&ids[7]),
            super::short_cluster_token(&ids[10]),
        );
        let skip_req = Request::builder()
            .method("GET")
            .uri(format!(
                "/api/v1/catalog/rank/adaptive-list/session?focus={focus_id}&round=3&skip=1&covered={skip_covered}"
            ))
            .header(header::AUTHORIZATION, &auth)
            .body(Body::empty())
            .expect("build skip request");
        let skip_resp = app.oneshot(skip_req).await.expect("oneshot skip");
        assert_eq!(skip_resp.status(), StatusCode::OK);
        let skip_bytes = to_bytes(skip_resp.into_body(), usize::MAX).await.expect("read skip body");
        let skip_json: Value = serde_json::from_slice(&skip_bytes).expect("parse skip json");
        assert_eq!(skip_json["settled"], false);
        let skip_cluster = skip_json["cluster"].as_array().expect("skip cluster array");
        assert!(skip_cluster.len() >= 2);
        assert_eq!(skip_json["priority_ids"][0], focus_id);
        let skipped_opps = [&ids[5], &ids[6], &ids[7], &ids[10]];
        for entry in skip_cluster {
            let eid = entry["id"].as_str().expect("skip cluster entry id");
            if eid != focus_id {
                assert!(
                    !skipped_opps.iter().any(|s| s.as_str() == eid),
                    "expected focused skip to avoid covered opponent {eid}"
                );
            }
        }
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn rank_session_get_exposes_compared_rank_skip_notice_random_focus_and_merge_canon() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "rank-wire-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyRankFetcher);

        let col = db
            .catalog()
            .create_manual_collection(
                "Five Wire",
                Some("five-wire"),
                CollectionRole::List,
                None,
                None,
            )
            .await
            .expect("create collection");
        let mut ids = Vec::new();
        for i in 0..5usize {
            let e = db
                .catalog()
                .upsert_entry(&UpsertEntryInput {
                    id: Some(format!("wire{i:04}-full-uuid")),
                    kind: Some(EntryKind::Book),
                    title: format!("Wire Book {i}"),
                    parent_collection_id: Some(col.id.clone()),
                    ..UpsertEntryInput::default()
                })
                .await
                .expect("upsert");
            db.catalog()
                .log_consumption(&e.id, ConsumptionStatus::Consumed, None, None)
                .await
                .expect("consume");
            ids.push(e.id);
        }
        // Only compare the first 3 so `compared_rows == 3 < total_rows == 5`.
        db.catalog()
            .append_comparison(
                None,
                &[vec![ids[0].clone()], vec![ids[1].clone()], vec![ids[2].clone()]],
                None,
            )
            .await
            .expect("compare");

        // 1. Uncompared focus (`ids[4]`): `focus_is_compared == false`, `focus_compared_rank == null`.
        let uncomp_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri(format!("/api/v1/catalog/rank/five-wire/session?focus={}", ids[4]))
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("oneshot");
        assert_eq!(uncomp_resp.status(), StatusCode::OK);
        let uncomp_json: Value = serde_json::from_slice(
            &to_bytes(uncomp_resp.into_body(), usize::MAX).await.expect("b"),
        )
        .expect("json");
        assert_eq!(uncomp_json["total_rows"], 5);
        assert_eq!(uncomp_json["compared_rows"], 3);
        assert_eq!(uncomp_json["focus_is_compared"], false);
        assert!(uncomp_json["focus_compared_rank"].is_null());
        assert!(uncomp_json["focus_compared_tier"].is_null());

        // 2. Compared focus (`ids[2]` = #3 of 3 ranked, while #5 of 5 overall).
        let comp_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri(format!(
                        "/api/v1/catalog/rank/five-wire/session?focus={}&done=true",
                        ids[2]
                    ))
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("oneshot");
        let comp_json: Value =
            serde_json::from_slice(&to_bytes(comp_resp.into_body(), usize::MAX).await.expect("b"))
                .expect("json");
        assert_eq!(comp_json["focus_is_compared"], true);
        assert_eq!(comp_json["focus_compared_rank"], 3);
        assert_eq!(comp_json["focus_row"]["rank"], 5);
        assert!(comp_json["focus_compared_tier"].is_string());

        // 3. `?focus=<invalid>&random=1` stays active (`focus_missing == false`, `focus_id == null`).
        let rand_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri("/api/v1/catalog/rank/five-wire/session?focus=bogus-id&random=1")
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("oneshot");
        let rand_json: Value =
            serde_json::from_slice(&to_bytes(rand_resp.into_body(), usize::MAX).await.expect("b"))
                .expect("json");
        assert_eq!(rand_json["focus_missing"], false);
        assert!(rand_json["focus_id"].is_null());
        assert_eq!(rand_json["settled"], false);
        assert_eq!(rand_json["cluster"].as_array().expect("arr").len(), 5);

        // 4. Skip on 5-item list at k=5 returns `settled == false` and `skip_notice`.
        let all5_covered: String =
            ids.iter().map(|id| super::short_cluster_token(id)).collect::<Vec<_>>().join(".");
        let skip_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri(format!(
                        "/api/v1/catalog/rank/five-wire/session?skip=1&covered={all5_covered}"
                    ))
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("oneshot");
        let skip_json: Value =
            serde_json::from_slice(&to_bytes(skip_resp.into_body(), usize::MAX).await.expect("b"))
                .expect("json");
        assert_eq!(skip_json["settled"], false);
        assert_eq!(skip_json["cluster"].as_array().expect("arr").len(), 5);
        assert_eq!(
            skip_json["skip_notice"],
            "All items are shown — lower Compare size to swap items"
        );

        // 5. Merged focus ID canonicalizes cleanly to `ids[0]` in `focus_id` & `focus_row`.
        let dup = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                kind: Some(EntryKind::Book),
                title: "Duplicate Wire 0".to_owned(),
                ..UpsertEntryInput::default()
            })
            .await
            .expect("dup");
        db.catalog().merge_entries(&dup.id, &ids[0]).await.expect("merge");
        let merged_resp = app
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri(format!("/api/v1/catalog/rank/five-wire/session?focus={}", dup.id))
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("oneshot");
        let merged_json: Value = serde_json::from_slice(
            &to_bytes(merged_resp.into_body(), usize::MAX).await.expect("b"),
        )
        .expect("json");
        assert_eq!(merged_json["focus_missing"], false);
        assert_eq!(merged_json["focus_id"], ids[0]);
        assert_eq!(merged_json["focus_row"]["entry"]["id"], ids[0]);
    }

    #[tokio::test]
    async fn rank_session_get_keep_comparing_random_deals_cluster_on_well_calibrated_list() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "rank-settled-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyRankFetcher);

        let col = db
            .catalog()
            .create_manual_collection(
                "Calibrated Wire",
                Some("calibrated-wire"),
                CollectionRole::List,
                None,
                None,
            )
            .await
            .expect("create collection");
        let mut ids = Vec::new();
        for i in 0..4usize {
            let e = db
                .catalog()
                .upsert_entry(&UpsertEntryInput {
                    kind: Some(EntryKind::Book),
                    title: format!("Calibrated Wire Book {i}"),
                    parent_collection_id: Some(col.id.clone()),
                    ..UpsertEntryInput::default()
                })
                .await
                .expect("upsert");
            db.catalog()
                .log_consumption(&e.id, ConsumptionStatus::Consumed, None, None)
                .await
                .expect("consume");
            ids.push(e.id);
        }
        let strict: Vec<Vec<String>> = ids.iter().map(|id| vec![id.clone()]).collect();
        for _ in 0..6 {
            db.catalog().append_comparison(None, &strict, None).await.expect("compare");
        }

        // Without `random=1`, a well-calibrated collection settles.
        let settled_resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri("/api/v1/catalog/rank/calibrated-wire/session?k=4")
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("oneshot");
        assert_eq!(settled_resp.status(), StatusCode::OK);
        let settled_json: Value = serde_json::from_slice(
            &to_bytes(settled_resp.into_body(), usize::MAX).await.expect("b"),
        )
        .expect("json");
        assert_eq!(settled_json["settled"], true);
        assert_eq!(settled_json["cluster"].as_array().expect("arr").len(), 0);

        // Keep Comparing (`random=1`) relaxes min_confusability to 0.0 and deals a full board.
        let keep_resp = app
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri("/api/v1/catalog/rank/calibrated-wire/session?k=4&random=1")
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("oneshot");
        assert_eq!(keep_resp.status(), StatusCode::OK);
        let keep_json: Value =
            serde_json::from_slice(&to_bytes(keep_resp.into_body(), usize::MAX).await.expect("b"))
                .expect("json");
        assert_eq!(keep_json["settled"], false);
        assert_eq!(keep_json["cluster"].as_array().expect("arr").len(), 4);
    }
}
