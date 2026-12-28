use std::{
    collections::{BTreeMap, HashMap, HashSet},
    sync::Arc,
};

use axum::{Json, extract::State, http::StatusCode};
use roche_core::math::strip_inline_math_delimiters;
use serde::{Deserialize, Serialize};

use super::{
    LIST_PAGE_SIZE, ReaderFoundInLink, ViewHydrationInput, resolve_found_in_links_batch,
    resolve_item_favicon_candidates, resolve_web_favicon_candidates, sanitize_catalog_creators,
    sanitize_collection_plain_fields, sanitize_in_progress_plain_fields, sanitize_opt_plain,
};
use crate::{
    api::{
        error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath, ProblemQuery},
        http_auth::RequestSecurityContext,
    },
    db::{CatalogEntry, CollectionSummary, ConsumptionLogView, DiaryKindFilter, DiaryQuery},
    domain::{CollectionRole, ConsumptionStatus, EntryKind},
    service::{
        InProgressRow, QuickLogInput, QuickLogOutcome, RankedCollectionView, RocheService,
        WantQueueSort,
    },
};

const DIARY_PAGE_SIZE: usize = 200;
const MONTH_ABBR: [&str; 12] =
    ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct DiaryPageQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    year: Option<i32>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    status: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    kind: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    page: Option<usize>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct DiaryPagePayload {
    entries: Vec<ConsumptionLogView>,
    total_for_filter: usize,
    total_all_years: usize,
    page_num: usize,
    total_pages: usize,
    year_counts: Vec<(i32, usize)>,
    non_song_kind_counts: Vec<(EntryKind, usize)>,
    has_songs: bool,
    cadence_year: Option<i32>,
    cadence_months: Vec<(String, usize)>,
    reader_item_ids: HashSet<String>,
    subscribed_feed_ids: HashSet<String>,
    artist_links: HashMap<String, String>,
    #[cfg_attr(test, ts(type = "Record<string, TierLetter>"))]
    diary_tiers: HashMap<String, char>,
    title_html: HashMap<String, String>,
    title_plain: HashMap<String, String>,
    entry_feed_titles: HashMap<String, String>,
}

pub(in crate::api) async fn diary_page_get(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(q): ProblemQuery<DiaryPageQuery>,
) -> Result<Json<DiaryPagePayload>, ApiError> {
    let status_filter = match q.status.as_deref().map(str::trim) {
        Some(s) if s.eq_ignore_ascii_case("all") => None,
        Some(s) => Some(s.parse::<ConsumptionStatus>().unwrap_or(ConsumptionStatus::Consumed)),
        None => Some(ConsumptionStatus::Consumed),
    };
    let kind_filter = DiaryKindFilter::parse_optional(q.kind.as_deref())
        .unwrap_or(DiaryKindFilter::DefaultNonSong);

    let catalog = service.catalog();
    let catalog_repo = catalog.repo();
    let base_query =
        DiaryQuery { year: q.year, status: status_filter, kind_filter, ..DiaryQuery::default() };
    let (sql_year_counts_res, kind_summary_res) = tokio::join!(
        catalog_repo.list_diary_year_counts(base_query),
        catalog_repo.list_diary_kind_summary(base_query),
    );
    let sql_year_counts = sql_year_counts_res?;
    let (non_song_kind_counts, has_songs) = kind_summary_res?;

    let mut year_counts_map: BTreeMap<i32, usize> = BTreeMap::new();
    let mut total_all_years = 0usize;
    for &(yr, cnt) in &sql_year_counts {
        let n = usize::try_from(cnt).unwrap_or(0);
        year_counts_map.insert(yr, n);
        total_all_years = total_all_years.saturating_add(n);
    }
    let total_for_filter =
        q.year.map_or(total_all_years, |yr| year_counts_map.get(&yr).copied().unwrap_or(0));

    let total_pages = total_for_filter.max(1).div_ceil(DIARY_PAGE_SIZE);
    let page_num = q.page.unwrap_or(1).clamp(1, total_pages);
    let offset = (page_num - 1) * DIARY_PAGE_SIZE;

    let mut entries = catalog_repo
        .list_diary(DiaryQuery { limit: DIARY_PAGE_SIZE, offset, ..base_query })
        .await?;

    let cadence_year = q.year.or_else(|| year_counts_map.keys().next_back().copied());
    let cadence_months: Vec<(String, usize)> = if let Some(target_yr) = cadence_year {
        catalog_repo
            .diary_month_counts_for_year(target_yr, base_query)
            .await?
            .into_iter()
            .rev()
            .take(8)
            .filter_map(|(mo, cnt)| {
                MONTH_ABBR
                    .get(usize::try_from(mo.checked_sub(1)?).ok()?)
                    .map(|&lbl| (lbl.to_owned(), cnt))
            })
            .collect()
    } else {
        Vec::new()
    };
    let year_counts: Vec<(i32, usize)> = year_counts_map.into_iter().rev().collect();

    let mut hydration = ViewHydrationInput::default();
    let mut entry_ids = Vec::with_capacity(entries.len());
    for e in &entries {
        hydration.push_entry(&e.entry, true);
        entry_ids.push(e.entry.id.clone());
    }
    let catalog_entries: Vec<CatalogEntry> = entries.iter().map(|e| e.entry.clone()).collect();
    let (meta, diary_tiers, entry_feed_titles_res) = tokio::join!(
        hydration.hydrate(&service),
        catalog.load_tiers_for_entries(&catalog_entries),
        catalog_repo.load_primary_feed_titles_for_entries(&entry_ids),
    );
    let entry_feed_titles = entry_feed_titles_res?;
    for entry in &mut entries {
        sanitize_catalog_creators(&mut entry.entry);
    }

    Ok(Json(DiaryPagePayload {
        entries,
        total_for_filter,
        total_all_years,
        page_num,
        total_pages,
        year_counts,
        non_song_kind_counts,
        has_songs,
        cadence_year,
        cadence_months,
        reader_item_ids: meta.reader_item_ids,
        subscribed_feed_ids: meta.subscribed_feed_ids,
        artist_links: meta.artist_links,
        diary_tiers,
        title_html: meta.title_html,
        title_plain: meta.title_plain,
        entry_feed_titles,
    }))
}

#[derive(Debug, Default, Deserialize)]
pub(in crate::api) struct QueuesQuery {
    #[serde(default)]
    sort: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct QueuesPayload {
    in_progress: Vec<InProgressRow>,
    queues: Vec<RankedCollectionView>,
    total_items: usize,
    artist_links: HashMap<String, String>,
    reader_item_ids: HashSet<String>,
    subscribed_feed_ids: HashSet<String>,
    title_html: HashMap<String, String>,
    title_plain: HashMap<String, String>,
    favicon_candidates: HashMap<String, Vec<String>>,
    entry_durations: HashMap<String, i64>,
    entry_feed_titles: HashMap<String, String>,
    #[serde(default, skip_serializing_if = "HashMap::is_empty")]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    found_in_by_entry_id: HashMap<String, Vec<ReaderFoundInLink>>,
}

fn collect_queues_found_in_inputs(
    queues: &[RankedCollectionView],
    in_progress: &[InProgressRow],
) -> (HashMap<String, Vec<roche_core::found_in::FoundInSource>>, Vec<String>) {
    let mut raw_by_entry = HashMap::new();
    let mut in_progress_item_ids = Vec::new();
    for q in queues {
        for r in &q.rows {
            let sources =
                roche_core::found_in::extract_found_in_from_value(Some(&r.entry.metadata));
            if !sources.is_empty() {
                raw_by_entry.entry(r.entry.id.clone()).or_insert(sources);
            }
        }
    }
    for row in in_progress {
        match row {
            InProgressRow::Catalog { entry, .. } => {
                let sources =
                    roche_core::found_in::extract_found_in_from_value(Some(&entry.metadata));
                if !sources.is_empty() {
                    raw_by_entry.entry(entry.id.clone()).or_insert(sources);
                }
            }
            InProgressRow::Item { item, .. } => {
                in_progress_item_ids.push(item.id.clone());
            }
        }
    }
    (raw_by_entry, in_progress_item_ids)
}

async fn load_queues_found_in_map(
    service: &RocheService,
    queues: &[RankedCollectionView],
    in_progress: &[InProgressRow],
) -> HashMap<String, Vec<ReaderFoundInLink>> {
    let (mut raw_by_entry, in_progress_item_ids) =
        collect_queues_found_in_inputs(queues, in_progress);
    match service.db().items().load_found_in_for_entry_ids(&in_progress_item_ids).await {
        Ok(in_prog_found_in) => {
            for (eid, sources) in in_prog_found_in {
                raw_by_entry.entry(eid).or_insert(sources);
            }
        }
        Err(err) => {
            tracing::warn!(
                error = %err,
                "Failed to load found_in provenance for in-progress queue items"
            );
        }
    }
    resolve_found_in_links_batch(service, raw_by_entry).await
}

pub(in crate::api) async fn queues_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemQuery(q): ProblemQuery<QueuesQuery>,
) -> Result<Json<QueuesPayload>, ApiError> {
    let sort = WantQueueSort::parse_optional(q.sort.as_deref());
    let catalog = service.catalog();
    let catalog_repo = catalog.repo();
    let (collections_res, in_progress_res) = tokio::join!(
        catalog_repo.list_collections(true, false),
        service.list_in_progress(Some(100))
    );
    let collections = collections_res?;
    let mut in_progress = in_progress_res?;
    let mut want_cols: Vec<CollectionSummary> = collections
        .into_iter()
        .filter(|c| c.role == CollectionRole::Want && c.member_count > 0)
        .collect();
    want_cols.sort_by(|a, b| {
        roche_core::sort::cmp_title_id_ignoring_articles(&a.title, &a.id, &b.title, &b.id)
    });

    let in_progress_ids: Vec<String> =
        in_progress.iter().map(|row| row.entry_id().to_owned()).collect();
    let (queues_res, in_progress_in_want_res) = tokio::join!(
        catalog.load_want_queues_overview(&want_cols, LIST_PAGE_SIZE, sort),
        catalog_repo.want_entry_ids_in(&in_progress_ids),
    );
    let (mut queues, mut total_items) = queues_res?;
    let in_progress_in_want = in_progress_in_want_res?;
    let in_progress_only_count =
        in_progress.iter().filter(|row| !in_progress_in_want.contains(row.entry_id())).count();
    total_items = total_items.saturating_add(in_progress_only_count);

    let mut hydration = ViewHydrationInput::default();
    let mut entry_ids = Vec::new();
    for q in &queues {
        for r in &q.rows {
            hydration.push_entry(&r.entry, true);
            entry_ids.push(r.entry.id.clone());
        }
    }
    for row in &in_progress {
        hydration.push_in_progress(row);
        entry_ids.push(row.entry_id().to_owned());
    }
    let (meta, entry_durations_res, entry_feed_titles_res, found_in_by_entry_id) = tokio::join!(
        hydration.hydrate(&service),
        service.load_entry_durations(&entry_ids),
        catalog_repo.load_primary_feed_titles_for_entries(&entry_ids),
        load_queues_found_in_map(&service, &queues, &in_progress),
    );
    let entry_durations = entry_durations_res?;
    let entry_feed_titles = entry_feed_titles_res?;

    let mut favicon_candidates = HashMap::new();
    for row in &mut in_progress {
        if let InProgressRow::Item { item, .. } = row {
            favicon_candidates
                .entry(item.id.clone())
                .or_insert_with(|| resolve_item_favicon_candidates(item, sec.forwarded_https));
        }
        sanitize_in_progress_plain_fields(row);
    }
    for q in &mut queues {
        sanitize_collection_plain_fields(&mut q.collection);
        for r in &mut q.rows {
            if r.entry.url.is_some() {
                favicon_candidates.entry(r.entry.id.clone()).or_insert_with(|| {
                    resolve_web_favicon_candidates(
                        None,
                        None,
                        r.entry.url.as_deref(),
                        None,
                        sec.forwarded_https,
                    )
                });
            }
            sanitize_catalog_creators(&mut r.entry);
        }
    }

    Ok(Json(QueuesPayload {
        in_progress,
        queues,
        total_items,
        artist_links: meta.artist_links,
        reader_item_ids: meta.reader_item_ids,
        subscribed_feed_ids: meta.subscribed_feed_ids,
        title_html: meta.title_html,
        title_plain: meta.title_plain,
        favicon_candidates,
        entry_durations,
        entry_feed_titles,
        found_in_by_entry_id,
    }))
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS), ts(rename = "QuickLogResponse"))]
pub(in crate::api) struct QuickLogApiResponse {
    #[serde(flatten)]
    outcome: QuickLogOutcome,
    title_plain: String,
}

pub(in crate::api) async fn quick_log_post(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<QuickLogInput>,
) -> Result<(StatusCode, Json<QuickLogApiResponse>), ApiError> {
    let mut outcome = service.catalog().quick_log_entry(req).await?;
    let title_plain = strip_inline_math_delimiters(&outcome.entry.title);
    sanitize_opt_plain(&mut outcome.queue_title);
    sanitize_catalog_creators(&mut outcome.entry);
    Ok((StatusCode::CREATED, Json(QuickLogApiResponse { outcome, title_plain })))
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct WantCompleteRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    rank_after: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct WantCompleteResponse {
    logged: ConsumptionLogView,
    rank_slug: Option<String>,
}

pub(in crate::api) async fn want_complete_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath((queue, entry_id)): ProblemPath<(String, String)>,
    OptionalProblemJson(req): OptionalProblemJson<WantCompleteRequest>,
) -> Result<Json<WantCompleteResponse>, ApiError> {
    let (logged, rank_slug) =
        service.catalog().complete_want_queue_entry(&queue, &entry_id, req.rank_after).await?;
    Ok(Json(WantCompleteResponse { logged, rank_slug }))
}
