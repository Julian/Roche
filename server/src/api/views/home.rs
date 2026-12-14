use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use axum::{Json, extract::State};
use roche_core::identity::WANT_TO_READ_COLLECTION_ID;
use serde::{Deserialize, Serialize};

use super::{ViewHydrationInput, render_title_html_map};
use crate::{
    api::error::{ApiError, ProblemQuery},
    db::{CatalogEntry, CollectionGeneratorState, ConsumptionLogView, Item, ItemFilter, ItemPage},
    domain::{
        CollectionRole, ConsumptionStatus, ContentType, ItemSortField, ItemStatusFilter, SortOrder,
    },
    service::{InProgressRow, RocheService, WorkspaceSearchResults},
    web::links::{WebExternalLink, collect_web_external_links, extract_entry_tags},
};

#[derive(Debug, Default, Deserialize)]
pub(in crate::api) struct InboxPageQuery {
    status: Option<ItemStatusFilter>,
    feed_id: Option<String>,
    tag_id: Option<String>,
    #[serde(default)]
    collection_id: Option<String>,
    #[serde(default)]
    inbox_only: Option<bool>,
    #[serde(default)]
    in_progress_only: Option<bool>,
    content_type: Option<ContentType>,
    #[serde(default)]
    has_audio: Option<bool>,
    #[serde(default)]
    podcast_only: Option<bool>,
    is_favorite: Option<bool>,
    is_read: Option<bool>,
    include_content: Option<bool>,
    search: Option<String>,
    sort: Option<ItemSortField>,
    order: Option<SortOrder>,
    page: Option<usize>,
    per_page: Option<usize>,
}

impl From<InboxPageQuery> for ItemFilter {
    fn from(q: InboxPageQuery) -> Self {
        Self {
            status: q.status,
            feed_id: q.feed_id,
            tag_id: q.tag_id,
            collection_id: q.collection_id,
            inbox_only: q.inbox_only,
            in_progress_only: q.in_progress_only,
            content_type: q.content_type,
            has_audio: q.has_audio,
            podcast_only: q.podcast_only,
            is_favorite: q.is_favorite,
            is_read: q.is_read,
            include_content: q.include_content,
            search: q.search,
            sort: q.sort,
            order: q.order,
            page: q.page,
            per_page: q.per_page,
        }
    }
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct InboxPagePayload {
    #[serde(flatten)]
    page: ItemPage,
    title_html: HashMap<String, String>,
}

pub(in crate::api) async fn inbox_page_get(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(query): ProblemQuery<InboxPageQuery>,
) -> Result<Json<InboxPagePayload>, ApiError> {
    let page = service.items().list_page(&ItemFilter::from(query)).await?;
    let title_html =
        render_title_html_map(page.items.iter().map(|i| (i.id.as_str(), i.title.as_str())));
    Ok(Json(InboxPagePayload { page, title_html }))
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
pub(in crate::api) struct HomeQuery {
    #[serde(default = "crate::util::default_true")]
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
    title_html: HashMap<String, String>,
    is_refreshing: bool,
}

#[allow(clippy::too_many_lines)]
pub(in crate::api) async fn home_get(
    State(service): State<Arc<RocheService>>,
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
    let repo = catalog.repo();
    let items = service.items();
    let sync = service.sync();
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
        sync_status_res,
        recent_diary_res,
        collections_res,
    ) = tokio::join!(
        repo.list_collection_generators(true),
        unread_fut,
        service.list_in_progress(Some(6)),
        items.list_page(&wtr_filter),
        sync.status(),
        repo.list_diary(crate::db::DiaryQuery {
            status: Some(ConsumptionStatus::Consumed),
            limit: 8,
            ..crate::db::DiaryQuery::default()
        }),
        repo.list_collections(true, false),
    );
    let active_generators = active_generators_res?;
    let unread_page = unread_page_res?;
    let in_progress_all = in_progress_res?;
    let want_to_read_page = want_to_read_page_res?;
    let sync_status = sync_status_res?;
    let recent_diary = recent_diary_res?;
    let collections = collections_res?;

    let in_progress: Vec<InProgressRow> = in_progress_all.into_iter().take(4).collect();
    let in_progress_ids: HashSet<&str> = in_progress.iter().map(InProgressRow::entry_id).collect();
    let unread_items: Vec<Item> = unread_page.map_or_default(|page| {
        page.items.into_iter().filter(|i| !in_progress_ids.contains(i.id.as_str())).collect()
    });
    let want_to_read_items: Vec<Item> = want_to_read_page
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

    Ok(Json(HomePayload {
        in_progress,
        unread_items,
        unread_total: sync_status.unread_items_count,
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
        title_html: meta.title_html,
        is_refreshing: sync_status.is_refreshing,
    }))
}

#[derive(Debug, Default, Deserialize)]
pub(in crate::api) struct RichSearchQuery {
    #[serde(default)]
    q: String,
    #[serde(default)]
    limit: Option<usize>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct RichSearchPayload {
    results: WorkspaceSearchResults,
    artist_links: HashMap<String, String>,
    reader_item_ids: HashSet<String>,
    title_html: HashMap<String, String>,
}

pub(in crate::api) async fn search_rich_get(
    State(service): State<Arc<RocheService>>,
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
            title_html: HashMap::new(),
        }));
    }
    let results = service.search_workspace(trimmed, q.limit.unwrap_or(24)).await?;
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
    Ok(Json(RichSearchPayload {
        results,
        artist_links: meta.artist_links,
        reader_item_ids: meta.reader_item_ids,
        title_html: meta.title_html,
    }))
}
