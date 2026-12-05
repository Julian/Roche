use std::{
    collections::{BTreeMap, HashMap, HashSet},
    sync::Arc,
};

use axum::{Json, extract::State, http::StatusCode};
use serde::{Deserialize, Serialize};

use super::{LIST_PAGE_SIZE, ViewHydrationInput};
use crate::{
    api::error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath, ProblemQuery},
    db::{CatalogEntry, CollectionSummary, ConsumptionLogView, DiaryKindFilter},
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
pub(in crate::api) struct DiaryPageQuery {
    #[serde(default)]
    year: Option<i32>,
    #[serde(default)]
    status: Option<String>,
    #[serde(default)]
    kind: Option<String>,
    #[serde(default)]
    page: Option<usize>,
}

#[derive(Debug, Serialize)]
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
    artist_links: HashMap<String, String>,
    diary_tiers: HashMap<String, char>,
    title_html: HashMap<String, String>,
}

pub(in crate::api) async fn diary_page_get(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(q): ProblemQuery<DiaryPageQuery>,
) -> Result<Json<DiaryPagePayload>, ApiError> {
    let status_norm = q.status.as_deref().map(|s| s.trim().to_ascii_lowercase());
    let status_filter = match status_norm.as_deref() {
        Some("all") => None,
        Some("started") => Some(ConsumptionStatus::Started),
        Some("abandoned" | "skipped") => Some(ConsumptionStatus::Abandoned),
        _ => Some(ConsumptionStatus::Consumed),
    };
    let kind_filter = DiaryKindFilter::parse_optional(q.kind.as_deref())
        .unwrap_or(DiaryKindFilter::DefaultNonSong);

    let catalog = service.catalog();
    let (sql_year_counts_res, kind_summary_res) = tokio::join!(
        catalog.list_diary_year_counts_with_kind(status_filter, kind_filter),
        catalog.list_diary_kind_summary(q.year, status_filter),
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

    let entries = catalog
        .list_diary_page_with_kind(q.year, status_filter, kind_filter, DIARY_PAGE_SIZE, offset)
        .await?;

    let cadence_year = q.year.or_else(|| year_counts_map.keys().next_back().copied());
    let cadence_months: Vec<(String, usize)> = if let Some(target_yr) = cadence_year {
        catalog
            .diary_month_counts_for_year(target_yr, status_filter, kind_filter)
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
    for e in &entries {
        hydration.push_entry(&e.entry, false);
    }
    let catalog_entries: Vec<CatalogEntry> = entries.iter().map(|e| e.entry.clone()).collect();
    let (meta, diary_tiers) =
        tokio::join!(hydration.hydrate(&service), catalog.load_tiers_for_entries(&catalog_entries));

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
        artist_links: meta.artist_links,
        diary_tiers,
        title_html: meta.title_html,
    }))
}

#[derive(Debug, Default, Deserialize)]
pub(in crate::api) struct QueuesQuery {
    #[serde(default)]
    sort: Option<String>,
}

#[derive(Debug, Serialize)]
pub(in crate::api) struct QueuesPayload {
    in_progress: Vec<InProgressRow>,
    queues: Vec<RankedCollectionView>,
    total_items: usize,
    artist_links: HashMap<String, String>,
    reader_item_ids: HashSet<String>,
    title_html: HashMap<String, String>,
    entry_durations: HashMap<String, i64>,
}

pub(in crate::api) async fn queues_get(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(q): ProblemQuery<QueuesQuery>,
) -> Result<Json<QueuesPayload>, ApiError> {
    let sort = WantQueueSort::parse_optional(q.sort.as_deref());
    let catalog = service.catalog();
    let (collections_res, in_progress_res) =
        tokio::join!(catalog.list_collections(true, false), service.list_in_progress(Some(100)));
    let collections = collections_res?;
    let in_progress = in_progress_res?;
    let mut want_cols: Vec<CollectionSummary> = collections
        .into_iter()
        .filter(|c| c.role == CollectionRole::Want && c.member_count > 0)
        .collect();
    want_cols.sort_by_key(|c| c.title.to_lowercase());

    let in_progress_ids: Vec<String> =
        in_progress.iter().map(|row| row.entry_id().to_owned()).collect();
    let ((queues, mut total_items), in_progress_in_want) = tokio::try_join!(
        catalog.load_want_queues_overview(&want_cols, LIST_PAGE_SIZE, sort),
        catalog.want_entry_ids_in(&in_progress_ids),
    )?;
    let in_progress_only_count =
        in_progress.iter().filter(|row| !in_progress_in_want.contains(row.entry_id())).count();
    total_items = total_items.saturating_add(in_progress_only_count);

    let mut hydration = ViewHydrationInput::default();
    let mut duration_entry_ids = Vec::new();
    for q in &queues {
        for r in &q.rows {
            hydration.push_entry(&r.entry, true);
            duration_entry_ids.push(r.entry.id.clone());
        }
    }
    for row in &in_progress {
        hydration.push_in_progress(row);
        duration_entry_ids.push(row.entry_id().to_owned());
    }
    let (meta, entry_durations_res) = tokio::join!(
        hydration.hydrate(&service),
        service.load_entry_durations(&duration_entry_ids),
    );
    let entry_durations = entry_durations_res?;

    Ok(Json(QueuesPayload {
        in_progress,
        queues,
        total_items,
        artist_links: meta.artist_links,
        reader_item_ids: meta.reader_item_ids,
        title_html: meta.title_html,
        entry_durations,
    }))
}

#[derive(Debug, Deserialize)]
pub(in crate::api) struct QuickLogRequest {
    title: String,
    kind: String,
    action: String,
    #[serde(default)]
    creators: Vec<String>,
    #[serde(default)]
    release_year: Option<i32>,
    #[serde(default)]
    identifier: Option<String>,
    #[serde(default)]
    notes: Option<String>,
    #[serde(default)]
    rank_after: bool,
}

pub(in crate::api) async fn quick_log_post(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<QuickLogRequest>,
) -> Result<(StatusCode, Json<QuickLogOutcome>), ApiError> {
    let outcome = service
        .catalog()
        .quick_log_entry(QuickLogInput {
            title: req.title,
            kind: req.kind,
            action: req.action,
            creators: req.creators,
            release_year: req.release_year,
            identifier: req.identifier,
            notes: req.notes,
            rank_after: req.rank_after,
        })
        .await?;
    Ok((StatusCode::CREATED, Json(outcome)))
}

#[derive(Debug, Default, Deserialize)]
pub(in crate::api) struct WantCompleteRequest {
    #[serde(default)]
    rank_after: bool,
}

#[derive(Debug, Serialize)]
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
