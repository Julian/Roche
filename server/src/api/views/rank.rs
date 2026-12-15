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

use super::{ViewHydrationInput, links::web_primary_open_url};
use crate::{
    api::{
        error::{ApiError, ProblemJson, ProblemPath, ProblemQuery},
        http_auth::{
            RequestSecurityContext, append_set_cookie, build_cookie, extract_named_cookie,
        },
    },
    db::{CatalogEntry, CollectionSummary, ComparisonRecord},
    ranking::{MAX_FOCUSED_ROUNDS, MAX_K_DEFAULT, MIN_K},
    service::{RankedEntryRow, RocheService},
};

const RANK_K_COOKIE_NAME: &str = "roche_rank_k";
const PREF_COOKIE_MAX_AGE_SECS: u64 = 365 * 24 * 60 * 60;
const MAX_CUSTOM_ROUNDS: usize = 50;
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
pub(in crate::api) struct RankSessionApiQuery {
    #[serde(default)]
    want: bool,
    #[serde(default)]
    focus: Option<String>,
    #[serde(default)]
    round: Option<usize>,
    #[serde(default)]
    skip: Option<usize>,
    #[serde(default)]
    max_rounds: Option<usize>,
    #[serde(default)]
    done: bool,
    #[serde(default)]
    random: Option<usize>,
    #[serde(default)]
    covered: Option<String>,
    #[serde(default)]
    excluded: Option<String>,
    #[serde(default)]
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
    round: usize,
    skip: usize,
    max_rounds: usize,
    effective_k: usize,
    focus_id: Option<String>,
    focus_row: Option<RankedEntryRow>,
    cluster: Vec<CatalogEntry>,
    priority_ids: Vec<String>,
    artist_links: HashMap<String, String>,
    open_urls: HashMap<String, String>,
    title_html: HashMap<String, String>,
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

pub(in crate::api) async fn rank_session_get(
    State(service): State<Arc<RocheService>>,
    headers: HeaderMap,
    ProblemPath(slug): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<RankSessionApiQuery>,
) -> Result<Json<RankSessionPayload>, ApiError> {
    let round = q.round.unwrap_or(0);
    let skip_count = q.skip.unwrap_or(0);
    let effective_max_rounds =
        q.max_rounds.unwrap_or(MAX_FOCUSED_ROUNDS).clamp(MAX_FOCUSED_ROUNDS, MAX_CUSTOM_ROUNDS);
    let explicit_k = q.k.map(|v| v.clamp(MIN_K, MAX_K_DEFAULT));
    let cookie_k = extract_rank_k_cookie(&headers);
    let effective_k = explicit_k.or(cookie_k).unwrap_or(MAX_K_DEFAULT).clamp(MIN_K, MAX_K_DEFAULT);

    let focus_clean = q.focus.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let covered_sets = parse_covered_signatures(q.covered.as_deref());
    let excluded_tokens = parse_excluded_tokens(q.excluded.as_deref());

    let session = service
        .catalog()
        .prepare_rank_session(
            &slug,
            q.want,
            focus_clean,
            q.done,
            q.random == Some(1),
            effective_max_rounds,
            round,
            skip_count,
            effective_k,
            &excluded_tokens,
            short_cluster_token_slice,
            |cand_ids| is_cluster_ids_covered(cand_ids, &covered_sets),
        )
        .await?;

    let effective_want = q.want || session.is_priority_scope;
    let settled = session.cluster.entries.len() < 2;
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
    let meta = hydration.hydrate(&service).await;

    Ok(Json(RankSessionPayload {
        collection: session.collection,
        want: effective_want,
        is_priority_scope: session.is_priority_scope,
        comparison_count: session.comparison_count,
        total_rows: session.total_rows,
        round,
        skip: skip_count,
        max_rounds: effective_max_rounds,
        effective_k,
        focus_id: if q.random == Some(1) { None } else { focus_clean.map(ToOwned::to_owned) },
        focus_row: session.focus_row,
        cluster: session.cluster.entries,
        priority_ids: session.cluster.priority_ids,
        artist_links: meta.artist_links,
        open_urls,
        title_html: meta.title_html,
        settled,
        focus_missing: session.focus_missing,
    }))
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
