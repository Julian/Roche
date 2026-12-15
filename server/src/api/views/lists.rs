use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use axum::{Json, extract::State, http::StatusCode};
use serde::{Deserialize, Serialize};

use super::{
    LIST_PAGE_SIZE, ViewHydrationInput,
    links::{WebExternalLink, collect_web_external_links, extract_entry_tags},
};
use crate::{
    api::error::{ApiError, ProblemJson, ProblemPath, ProblemQuery},
    db::{CatalogEntry, CollectionGeneratorState, CollectionSummary},
    domain::{EntryKind, ListStatusFilter},
    service::{
        RankedCollectionFilter, RankedCollectionView, ResolveAddListEntryOutcome, RocheService,
    },
};

const CATALOG_SEARCH_LIMIT: usize = 80;
const LIST_PREVIEW_THUMB_LIMIT: usize = 5;

#[derive(Debug, Default, Deserialize)]
pub(in crate::api) struct ListsOverviewQuery {
    #[serde(default)]
    q: Option<String>,
    #[serde(default)]
    kind: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ListsOverviewPayload {
    collections: Vec<CollectionSummary>,
    dynamic_collection_ids: HashSet<String>,
    previews: HashMap<String, Vec<(String, String)>>,
    generators: HashMap<String, CollectionGeneratorState>,
    generator_external_links: HashMap<String, Vec<WebExternalLink>>,
    search_entries: Option<Vec<CatalogEntry>>,
    search_truncated: bool,
    invalid_kind: Option<String>,
    artist_links: HashMap<String, String>,
    title_html: HashMap<String, String>,
}

pub(in crate::api) async fn lists_overview_get(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(query): ProblemQuery<ListsOverviewQuery>,
) -> Result<Json<ListsOverviewPayload>, ApiError> {
    let repo = service.db().catalog();
    let collections = repo.list_collections(false, false).await?;
    let clean_q = query.q.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let raw_kind = query.kind.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let (parsed_kind, invalid_kind) =
        raw_kind.map_or((None, None), |raw| match EntryKind::parse_flexible(raw) {
            Ok(k) if k != EntryKind::Collection => (Some(k), None),
            _ => (None, Some(raw.to_owned())),
        });
    let is_searching = clean_q.is_some() || parsed_kind.is_some() || invalid_kind.is_some();

    let (search_entries, search_truncated) = if invalid_kind.is_some() {
        (Some(Vec::new()), false)
    } else if is_searching {
        let fetch_limit = if parsed_kind.is_none() { 500 } else { CATALOG_SEARCH_LIMIT + 1 };
        let non_collections: Vec<CatalogEntry> = repo
            .search_entries(clean_q, parsed_kind, fetch_limit)
            .await?
            .into_iter()
            .filter(|e| e.kind != EntryKind::Collection)
            .take(CATALOG_SEARCH_LIMIT + 1)
            .collect();
        let truncated = non_collections.len() > CATALOG_SEARCH_LIMIT;
        let matched: Vec<CatalogEntry> =
            non_collections.into_iter().take(CATALOG_SEARCH_LIMIT).collect();
        (Some(matched), truncated)
    } else {
        (None, false)
    };

    let previews = repo
        .load_collection_preview_thumbnails(&collections, LIST_PREVIEW_THUMB_LIMIT)
        .await
        .unwrap_or_default();

    let generators: HashMap<String, CollectionGeneratorState> =
        if collections.iter().any(|c| c.has_generator) {
            repo.list_collection_generators(false)
                .await
                .unwrap_or_default()
                .into_iter()
                .map(|st| (st.collection_id.clone(), st))
                .collect()
        } else {
            HashMap::new()
        };

    let mut hydration = ViewHydrationInput::default();
    if let Some(ref matched) = search_entries {
        for e in matched {
            hydration.push_entry(e, false);
        }
    }
    let mut generator_external_links = HashMap::new();
    for g in generators.values() {
        if let Some(ref e) = g.current_entry {
            hydration.push_entry(e, false);
            generator_external_links.insert(e.id.clone(), collect_web_external_links(e, None));
        }
    }
    let meta = hydration.hydrate(&service).await;

    let dynamic_collection_ids: HashSet<String> =
        collections.iter().filter(|c| c.is_dynamic()).map(|c| c.id.clone()).collect();

    Ok(Json(ListsOverviewPayload {
        collections,
        dynamic_collection_ids,
        previews,
        generators,
        generator_external_links,
        search_entries,
        search_truncated,
        invalid_kind,
        artist_links: meta.artist_links,
        title_html: meta.title_html,
    }))
}

#[derive(Debug, Default, Deserialize)]
pub(in crate::api) struct ListDetailQuery {
    #[serde(default)]
    page: Option<usize>,
    #[serde(default)]
    status: Option<String>,
    #[serde(default)]
    tier: Option<String>,
    #[serde(default)]
    kind: Option<String>,
    #[serde(default)]
    q: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ListDetailPayload {
    view: RankedCollectionView,
    is_dynamic: bool,
    status_filter: ListStatusFilter,
    default_status_filter: ListStatusFilter,
    total_matching: usize,
    full_total: usize,
    all_total: usize,
    full_tier_counts: [usize; 5],
    kind_counts: Vec<(EntryKind, usize)>,
    page_num: usize,
    total_pages: usize,
    reader_item_ids: HashSet<String>,
    artist_links: HashMap<String, String>,
    generator: Option<CollectionGeneratorState>,
    generator_external_links: Vec<WebExternalLink>,
    generator_tags: Vec<String>,
    title_html: HashMap<String, String>,
}

pub(in crate::api) async fn list_detail_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(slug): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<ListDetailQuery>,
) -> Result<Json<ListDetailPayload>, ApiError> {
    let active_status = q.status.as_deref().and_then(ListStatusFilter::parse_query);
    let active_tier = q
        .tier
        .as_deref()
        .map(str::trim)
        .filter(|s| s.len() == 1)
        .and_then(|s| s.chars().next())
        .map(|c| c.to_ascii_uppercase())
        .filter(|c| matches!(c, 'S' | 'A' | 'B' | 'C' | 'D'));
    let active_kind = q
        .kind
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(|k| EntryKind::parse_flexible(k).ok());
    let active_q = q.q.as_deref().map(str::trim).filter(|s| !s.is_empty());

    let filter = RankedCollectionFilter {
        status: active_status,
        tier: active_tier,
        kind: active_kind,
        query: active_q,
    };
    let page = service
        .catalog()
        .get_ranked_collection_page(
            &slug,
            false,
            &filter,
            q.page.unwrap_or(1),
            LIST_PAGE_SIZE,
            true,
        )
        .await?;

    let generator = if page.view.collection.has_generator {
        let gen_key = page.view.collection.slug.as_deref().unwrap_or(&page.view.collection.id);
        service.db().catalog().get_collection_generator(gen_key).await.ok()
    } else {
        None
    };

    let mut hydration = ViewHydrationInput::default();
    for r in &page.view.rows {
        hydration.push_entry(&r.entry, true);
    }
    let (generator_external_links, generator_tags) =
        generator.as_ref().and_then(|gs| gs.current_entry.as_ref()).map_or_else(
            || (Vec::new(), Vec::new()),
            |drawn| {
                hydration.push_entry(drawn, false);
                (collect_web_external_links(drawn, None), extract_entry_tags(drawn))
            },
        );
    let meta = hydration.hydrate(&service).await;

    let is_dynamic = page.view.collection.is_dynamic();
    Ok(Json(ListDetailPayload {
        view: page.view,
        is_dynamic,
        status_filter: page.status_filter,
        default_status_filter: page.default_status_filter,
        total_matching: page.total_matching,
        full_total: page.full_total,
        all_total: page.all_total,
        full_tier_counts: page.full_tier_counts,
        kind_counts: page.kind_counts,
        page_num: page.page_num,
        total_pages: page.total_pages,
        reader_item_ids: meta.reader_item_ids,
        artist_links: meta.artist_links,
        generator,
        generator_external_links,
        generator_tags,
        title_html: meta.title_html,
    }))
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ResolveAddListEntryRequest {
    title_or_id: String,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    kind: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    creators: Vec<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    release_year: Option<i32>,
}

pub(in crate::api) async fn list_add_resolved_entry(
    State(service): State<Arc<RocheService>>,
    ProblemPath(slug): ProblemPath<String>,
    ProblemJson(req): ProblemJson<ResolveAddListEntryRequest>,
) -> Result<(StatusCode, Json<ResolveAddListEntryOutcome>), ApiError> {
    let outcome = service
        .catalog()
        .resolve_or_create_and_add_to_collection(
            &slug,
            &req.title_or_id,
            req.kind.as_deref(),
            req.creators,
            req.release_year,
        )
        .await?;
    Ok((StatusCode::CREATED, Json(outcome)))
}
