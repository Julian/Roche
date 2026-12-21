use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use axum::{Json, extract::State};
use roche_core::identity::WANT_TO_READ_COLLECTION_ID;
use serde::{Deserialize, Serialize};

use super::{
    ViewHydrationInput, collect_item_favicons_and_sanitize,
    links::{WebExternalLink, collect_web_external_links, extract_entry_tags},
    render_title_maps, resolve_item_favicon_candidates, sanitize_catalog_creators,
    sanitize_collection_plain_fields, sanitize_generator_plain_fields,
    sanitize_in_progress_plain_fields,
};
use crate::{
    api::{
        error::{ApiError, ProblemQuery},
        http_auth::RequestSecurityContext,
    },
    db::{CatalogEntry, CollectionGeneratorState, ConsumptionLogView, Item, ItemFilter, ItemPage},
    domain::{CollectionRole, ConsumptionStatus, ItemSortField, ItemStatusFilter},
    service::{InProgressRow, RocheService, WorkspaceSearchResults},
};

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct InboxPagePayload {
    #[serde(flatten)]
    page: ItemPage,
    title_html: HashMap<String, String>,
    title_plain: HashMap<String, String>,
    favicon_candidates: HashMap<String, Vec<String>>,
}

pub(in crate::api) async fn inbox_page_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemQuery(filter): ProblemQuery<ItemFilter>,
) -> Result<Json<InboxPagePayload>, ApiError> {
    let mut page = service.items().list_page(&filter).await?;
    let (title_html, title_plain) =
        render_title_maps(page.items.iter().map(|i| (i.id.as_str(), i.title.as_str())));
    let mut favicon_candidates = HashMap::with_capacity(page.items.len());
    collect_item_favicons_and_sanitize(
        &mut page.items,
        sec.forwarded_https,
        true,
        &mut favicon_candidates,
    );
    Ok(Json(InboxPagePayload { page, title_html, title_plain, favicon_candidates }))
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct RefreshAllResponse {
    feeds_refreshed: usize,
    boards_refreshed: usize,
    total: usize,
}

pub(in crate::api) async fn refresh_all_sources(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<RefreshAllResponse>, ApiError> {
    let outcome = service.refresh_all_sources_in_background().await?;
    Ok(Json(RefreshAllResponse {
        feeds_refreshed: outcome.feeds,
        boards_refreshed: outcome.boards,
        total: outcome.total,
    }))
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct HomeQuery {
    #[serde(default = "crate::util::default_true")]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    include_unread: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct HomePayload {
    in_progress: Vec<InProgressRow>,
    unread_items: Vec<Item>,
    unread_total: i64,
    want_to_read_items: Vec<Item>,
    want_to_read_total: usize,
    other_want_total: usize,
    active_generators: Vec<CollectionGeneratorState>,
    generator_external_links: HashMap<String, Vec<WebExternalLink>>,
    generator_tags: HashMap<String, Vec<String>>,
    recent_diary: Vec<ConsumptionLogView>,
    artist_links: HashMap<String, String>,
    #[cfg_attr(test, ts(type = "Record<string, TierLetter>"))]
    diary_tiers: HashMap<String, char>,
    reader_item_ids: HashSet<String>,
    subscribed_feed_ids: HashSet<String>,
    title_html: HashMap<String, String>,
    title_plain: HashMap<String, String>,
    favicon_candidates: HashMap<String, Vec<String>>,
    is_refreshing: bool,
}

#[allow(clippy::too_many_lines)]
pub(in crate::api) async fn home_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemQuery(query): ProblemQuery<HomeQuery>,
) -> Result<Json<HomePayload>, ApiError> {
    let wtr_filter = ItemFilter {
        collection_id: Some(WANT_TO_READ_COLLECTION_ID.to_owned()),
        include_content: Some(false),
        sort: Some(ItemSortField::AddedAt),
        per_page: Some(12),
        ..ItemFilter::default()
    };

    let catalog = service.catalog();
    let items = service.items();
    let items_repo = service.db().items();
    let unread_fut = async {
        if query.include_unread {
            let unread_filter = ItemFilter {
                status: Some(ItemStatusFilter::Unread),
                inbox_only: Some(true),
                include_content: Some(false),
                per_page: Some(20),
                ..ItemFilter::default()
            };
            items.list_page(&unread_filter).await.map(Some)
        } else {
            Ok(None)
        }
    };
    let (
        active_generators_res,
        unread_page_res,
        in_progress_res,
        want_to_read_page_res,
        unread_total_res,
        recent_diary_res,
        collections_res,
    ) = tokio::join!(
        catalog.list_collection_generators(true),
        unread_fut,
        service.list_in_progress(Some(6)),
        items.list_page(&wtr_filter),
        items_repo.count_unread(),
        catalog.list_diary(crate::db::DiaryQuery {
            status: Some(ConsumptionStatus::Consumed),
            limit: 8,
            ..crate::db::DiaryQuery::default()
        }),
        catalog.list_collections(true, false),
    );
    let mut active_generators = active_generators_res?;
    let unread_page = unread_page_res?;
    let in_progress_all = in_progress_res?;
    let want_to_read_page = want_to_read_page_res?;
    let unread_total = unread_total_res?;
    let mut recent_diary = recent_diary_res?;
    let collections = collections_res?;

    let mut in_progress: Vec<InProgressRow> = in_progress_all.into_iter().take(4).collect();
    let in_progress_ids: HashSet<String> =
        in_progress.iter().map(|r| r.entry_id().to_owned()).collect();
    let mut unread_items: Vec<Item> = unread_page.map_or_default(|page| {
        page.items.into_iter().filter(|i| !in_progress_ids.contains(i.id.as_str())).collect()
    });
    let mut want_to_read_items: Vec<Item> = want_to_read_page
        .items
        .into_iter()
        .filter(|i| !in_progress_ids.contains(i.id.as_str()))
        .take(6)
        .collect();

    let wtr_total = collections
        .iter()
        .find(|c| c.id == WANT_TO_READ_COLLECTION_ID)
        .map_or(want_to_read_items.len(), |c| c.member_count);
    let other_want_total: usize = collections
        .iter()
        .filter(|c| c.role == CollectionRole::Want && c.id != WANT_TO_READ_COLLECTION_ID)
        .map(|c| c.member_count)
        .sum();

    let mut hydration = ViewHydrationInput::default();
    for row in &in_progress {
        hydration.push_in_progress(row);
    }
    for item in &unread_items {
        hydration.push_title(&item.id, &item.title);
    }
    for item in &want_to_read_items {
        hydration.push_title(&item.id, &item.title);
    }
    let mut generator_external_links = HashMap::new();
    let mut generator_tags = HashMap::new();
    for g in &active_generators {
        if let Some(ref entry) = g.current_entry {
            hydration.push_entry(entry, false);
            generator_external_links
                .insert(entry.id.clone(), collect_web_external_links(entry, None));
            generator_tags.insert(entry.id.clone(), extract_entry_tags(entry));
        }
    }
    for d in &recent_diary {
        hydration.push_entry(&d.entry, false);
    }
    let diary_entries: Vec<CatalogEntry> = recent_diary.iter().map(|d| d.entry.clone()).collect();
    let (meta, diary_tiers) =
        tokio::join!(hydration.hydrate(&service), catalog.load_tiers_for_entries(&diary_entries));

    let mut favicon_candidates = HashMap::new();
    for row in &mut in_progress {
        if let InProgressRow::Item { item, .. } = row {
            favicon_candidates
                .entry(item.id.clone())
                .or_insert_with(|| resolve_item_favicon_candidates(item, sec.forwarded_https));
        }
        sanitize_in_progress_plain_fields(row);
    }
    collect_item_favicons_and_sanitize(
        &mut unread_items,
        sec.forwarded_https,
        true,
        &mut favicon_candidates,
    );
    collect_item_favicons_and_sanitize(
        &mut want_to_read_items,
        sec.forwarded_https,
        true,
        &mut favicon_candidates,
    );
    for g in &mut active_generators {
        sanitize_generator_plain_fields(g);
    }
    for d in &mut recent_diary {
        sanitize_catalog_creators(&mut d.entry);
    }

    Ok(Json(HomePayload {
        in_progress,
        unread_items,
        unread_total,
        want_to_read_items,
        want_to_read_total: wtr_total,
        other_want_total,
        active_generators,
        generator_external_links,
        generator_tags,
        recent_diary,
        artist_links: meta.artist_links,
        diary_tiers,
        reader_item_ids: meta.reader_item_ids,
        subscribed_feed_ids: meta.subscribed_feed_ids,
        title_html: meta.title_html,
        title_plain: meta.title_plain,
        favicon_candidates,
        is_refreshing: service.is_refreshing(),
    }))
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct RichSearchQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    q: String,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    limit: Option<usize>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct RichSearchPayload {
    results: WorkspaceSearchResults,
    artist_links: HashMap<String, String>,
    reader_item_ids: HashSet<String>,
    subscribed_feed_ids: HashSet<String>,
    title_html: HashMap<String, String>,
    title_plain: HashMap<String, String>,
    favicon_candidates: HashMap<String, Vec<String>>,
}

pub(in crate::api) async fn search_rich_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemQuery(q): ProblemQuery<RichSearchQuery>,
) -> Result<Json<RichSearchPayload>, ApiError> {
    let trimmed = q.q.trim();
    if trimmed.is_empty() {
        return Ok(Json(RichSearchPayload {
            results: WorkspaceSearchResults {
                query: String::new(),
                catalog_entries: Vec::new(),
                collections: Vec::new(),
                want_entries: Vec::new(),
                inbox_items: Vec::new(),
                diary_logs: Vec::new(),
            },
            artist_links: HashMap::new(),
            reader_item_ids: HashSet::new(),
            subscribed_feed_ids: HashSet::new(),
            title_html: HashMap::new(),
            title_plain: HashMap::new(),
            favicon_candidates: HashMap::new(),
        }));
    }
    let mut results = service.search_workspace(trimmed, q.limit.unwrap_or(24)).await?;
    let mut hydration = ViewHydrationInput::default();
    for e in &results.catalog_entries {
        hydration.push_entry(e, false);
    }
    for w in &results.want_entries {
        hydration.push_entry(&w.entry, true);
    }
    for i in &results.inbox_items {
        hydration.push_title(&i.id, &i.title);
    }
    for d in &results.diary_logs {
        hydration.push_entry(&d.entry, false);
    }
    let meta = hydration.hydrate(&service).await;

    let mut favicon_candidates = HashMap::with_capacity(results.inbox_items.len());
    collect_item_favicons_and_sanitize(
        &mut results.inbox_items,
        sec.forwarded_https,
        true,
        &mut favicon_candidates,
    );
    for col in &mut results.collections {
        sanitize_collection_plain_fields(col);
    }
    for w in &mut results.want_entries {
        w.queue_title = roche_core::math::strip_inline_math_delimiters(&w.queue_title);
        sanitize_catalog_creators(&mut w.entry);
    }
    for e in &mut results.catalog_entries {
        sanitize_catalog_creators(e);
    }
    for d in &mut results.diary_logs {
        sanitize_catalog_creators(&mut d.entry);
    }

    Ok(Json(RichSearchPayload {
        results,
        artist_links: meta.artist_links,
        reader_item_ids: meta.reader_item_ids,
        subscribed_feed_ids: meta.subscribed_feed_ids,
        title_html: meta.title_html,
        title_plain: meta.title_plain,
        favicon_candidates,
    }))
}
