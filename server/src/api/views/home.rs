use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use axum::{Json, extract::State};
use roche_core::UtcDateTime;
use serde::{Deserialize, Serialize};

use super::{
    ReaderFoundInLink, ViewHydrationInput, collect_item_favicons_and_sanitize,
    links::{WebExternalLink, collect_web_external_links, extract_entry_tags},
    load_sanitized_collection_previews, render_title_maps, resolve_feed_favicon_candidates,
    resolve_found_in_links_batch, resolve_item_favicon_candidates, resolve_web_favicon_candidates,
    sanitize_catalog_creators, sanitize_collection_plain_fields, sanitize_generator_plain_fields,
    sanitize_in_progress_plain_fields, sanitize_opt_plain, sanitize_web_favicon_url,
};
use crate::{
    api::{
        error::{ApiError, ProblemQuery},
        http_auth::RequestSecurityContext,
    },
    db::{CatalogEntry, CollectionGeneratorState, ConsumptionLogView, ItemFilter, ItemPage},
    domain::ConsumptionStatus,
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
    total: usize,
}

pub(in crate::api) async fn refresh_all_sources(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<RefreshAllResponse>, ApiError> {
    let outcome = service.refresh_all_sources_in_background().await?;
    Ok(Json(RefreshAllResponse { total: outcome.total }))
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct HomeQueueItem {
    pub entry: CatalogEntry,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(test, ts(optional = nullable))]
    pub added_at: Option<UtcDateTime>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct HomePayload {
    in_progress: Vec<InProgressRow>,
    unread_total: i64,
    queue_items: Vec<HomeQueueItem>,
    queue_total: usize,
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
    entry_feed_titles: HashMap<String, String>,
    entry_durations: HashMap<String, i64>,
    #[serde(default, skip_serializing_if = "HashMap::is_empty")]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    found_in_by_entry_id: HashMap<String, Vec<ReaderFoundInLink>>,
    is_refreshing: bool,
}

#[expect(clippy::too_many_lines)]
pub(in crate::api) async fn home_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
) -> Result<Json<HomePayload>, ApiError> {
    let catalog = service.catalog();
    let catalog_repo = service.db().catalog();
    let items_repo = service.db().items();
    let (
        active_generators_res,
        in_progress_res,
        recent_queue_res,
        unread_total_res,
        recent_diary_res,
    ) = tokio::join!(
        catalog_repo.list_collection_generators(true),
        service.list_in_progress(Some(6)),
        catalog_repo.list_recent_queue_entries(12),
        items_repo.count_unread(),
        catalog_repo.list_diary(crate::db::DiaryQuery {
            status: Some(ConsumptionStatus::Consumed),
            limit: 8,
            ..crate::db::DiaryQuery::default()
        }),
    );
    let mut active_generators = active_generators_res?;
    let in_progress_all = in_progress_res?;
    let (recent_queue_entries, queue_total) = recent_queue_res?;
    let unread_total = unread_total_res?;
    let mut recent_diary = recent_diary_res?;

    let mut in_progress: Vec<InProgressRow> = in_progress_all.into_iter().take(4).collect();
    let in_progress_ids: HashSet<String> =
        in_progress.iter().map(|r| r.entry_id().to_owned()).collect();
    let mut queue_items: Vec<HomeQueueItem> = recent_queue_entries
        .into_iter()
        .filter(|(entry, _)| !in_progress_ids.contains(entry.id.as_str()))
        .take(6)
        .map(|(entry, added_at)| HomeQueueItem { entry, added_at: Some(added_at) })
        .collect();

    let mut hydration = ViewHydrationInput::default();
    let mut raw_found_in_by_entry: HashMap<String, Vec<roche_core::found_in::FoundInSource>> =
        HashMap::new();
    let mut found_in_item_ids: Vec<String> = Vec::with_capacity(in_progress.len());
    let mut queue_and_progress_ids: Vec<String> =
        Vec::with_capacity(in_progress.len().saturating_add(queue_items.len()));
    for row in &in_progress {
        hydration.push_in_progress(row);
        queue_and_progress_ids.push(row.entry_id().to_owned());
        match row {
            InProgressRow::Catalog { entry, .. } => {
                let sources =
                    roche_core::found_in::extract_found_in_from_value(Some(&entry.metadata));
                if !sources.is_empty() {
                    raw_found_in_by_entry.entry(entry.id.clone()).or_insert(sources);
                }
            }
            InProgressRow::Item { item, .. } => {
                found_in_item_ids.push(item.id.clone());
            }
        }
    }
    for item in &queue_items {
        hydration.push_entry(&item.entry, true);
        queue_and_progress_ids.push(item.entry.id.clone());
        let sources = roche_core::found_in::extract_found_in_from_value(Some(&item.entry.metadata));
        if !sources.is_empty() {
            raw_found_in_by_entry.entry(item.entry.id.clone()).or_insert(sources);
        }
    }
    let mut generator_external_links = HashMap::new();
    let mut generator_tags = HashMap::new();
    for g in &active_generators {
        if let Some(ref entry) = g.current_entry {
            hydration.push_entry(entry, true);
            generator_external_links
                .insert(entry.id.clone(), collect_web_external_links(entry, None));
            generator_tags.insert(entry.id.clone(), extract_entry_tags(entry));
        }
    }
    for d in &recent_diary {
        hydration.push_entry(&d.entry, true);
    }
    let diary_entries: Vec<CatalogEntry> = recent_diary.iter().map(|d| d.entry.clone()).collect();
    let found_in_fut = async {
        match items_repo.load_found_in_for_entry_ids(&found_in_item_ids).await {
            Ok(loaded) => {
                for (eid, sources) in loaded {
                    raw_found_in_by_entry.entry(eid).or_insert(sources);
                }
            }
            Err(err) => {
                tracing::warn!(error = %err, "Failed to load found_in provenance for home items");
            }
        }
        resolve_found_in_links_batch(&service, raw_found_in_by_entry).await
    };
    let (meta, diary_tiers, found_in_by_entry_id, entry_durations_res, entry_feed_titles_res) = tokio::join!(
        hydration.hydrate(&service),
        catalog.load_tiers_for_entries(&diary_entries),
        found_in_fut,
        service.load_entry_durations(&queue_and_progress_ids),
        catalog_repo.load_primary_feed_titles_for_entries(&queue_and_progress_ids),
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
    for q in &mut queue_items {
        if q.entry.url.is_some() {
            favicon_candidates.entry(q.entry.id.clone()).or_insert_with(|| {
                resolve_web_favicon_candidates(
                    None,
                    None,
                    None,
                    q.entry.url.as_deref(),
                    sec.forwarded_https,
                )
            });
        }
        sanitize_catalog_creators(&mut q.entry);
    }
    for g in &mut active_generators {
        sanitize_generator_plain_fields(g);
    }
    for d in &mut recent_diary {
        sanitize_catalog_creators(&mut d.entry);
    }

    Ok(Json(HomePayload {
        in_progress,
        unread_total,
        queue_items,
        queue_total,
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
        entry_feed_titles,
        entry_durations,
        found_in_by_entry_id,
        is_refreshing: service.is_refreshing(),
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
    collection_previews: HashMap<String, Vec<(String, String)>>,
    artist_links: HashMap<String, String>,
    reader_item_ids: HashSet<String>,
    subscribed_feed_ids: HashSet<String>,
    title_html: HashMap<String, String>,
    title_plain: HashMap<String, String>,
    favicon_candidates: HashMap<String, Vec<String>>,
    entry_feed_titles: HashMap<String, String>,
}

pub(in crate::api) async fn search_rich_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemQuery(q): ProblemQuery<RichSearchQuery>,
) -> Result<Json<RichSearchPayload>, ApiError> {
    let trimmed = q.q.trim();
    if trimmed.is_empty() {
        return Ok(Json(RichSearchPayload {
            results: WorkspaceSearchResults::default(),
            collection_previews: HashMap::new(),
            artist_links: HashMap::new(),
            reader_item_ids: HashSet::new(),
            subscribed_feed_ids: HashSet::new(),
            title_html: HashMap::new(),
            title_plain: HashMap::new(),
            favicon_candidates: HashMap::new(),
            entry_feed_titles: HashMap::new(),
        }));
    }
    let mut results = service.search_workspace(trimmed, q.limit.unwrap_or(24)).await?;
    let mut hydration = ViewHydrationInput::default();
    let mut feed_title_entry_ids = Vec::with_capacity(
        results.catalog_entries.len() + results.want_entries.len() + results.diary_logs.len(),
    );
    for f in &results.feeds {
        if let Some(title) = f.title.as_deref().map(str::trim).filter(|t| !t.is_empty()) {
            hydration.push_title(&f.id, title);
        }
    }
    for e in &results.catalog_entries {
        hydration.push_entry(e, true);
        feed_title_entry_ids.push(e.id.clone());
    }
    for w in &results.want_entries {
        hydration.push_entry(&w.entry, true);
        feed_title_entry_ids.push(w.entry.id.clone());
    }
    for i in &results.inbox_items {
        hydration.push_title(&i.id, &i.title);
    }
    for d in &results.diary_logs {
        hydration.push_entry(&d.entry, true);
        feed_title_entry_ids.push(d.entry.id.clone());
    }
    let catalog_repo = service.db().catalog();
    let (meta, collection_previews, entry_feed_titles_res) = tokio::join!(
        hydration.hydrate(&service),
        load_sanitized_collection_previews(&service, &results.collections),
        catalog_repo.load_primary_feed_titles_for_entries(&feed_title_entry_ids),
    );
    let entry_feed_titles = entry_feed_titles_res?;

    let mut subscribed_feed_ids = meta.subscribed_feed_ids;
    let mut favicon_candidates =
        HashMap::with_capacity(results.feeds.len() + results.inbox_items.len());
    sanitize_search_results_for_web(
        &mut results,
        sec.forwarded_https,
        &mut subscribed_feed_ids,
        &mut favicon_candidates,
    );

    Ok(Json(RichSearchPayload {
        results,
        collection_previews,
        artist_links: meta.artist_links,
        reader_item_ids: meta.reader_item_ids,
        subscribed_feed_ids,
        title_html: meta.title_html,
        title_plain: meta.title_plain,
        favicon_candidates,
        entry_feed_titles,
    }))
}

fn sanitize_search_results_for_web(
    results: &mut WorkspaceSearchResults,
    forwarded_https: bool,
    subscribed_feed_ids: &mut HashSet<String>,
    favicon_candidates: &mut HashMap<String, Vec<String>>,
) {
    for feed in &mut results.feeds {
        subscribed_feed_ids.insert(feed.id.clone());
        favicon_candidates
            .entry(feed.id.clone())
            .or_insert_with(|| resolve_feed_favicon_candidates(feed, forwarded_https));
        let base_hint = feed
            .site_url
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .or(Some(feed.url.as_str()));
        feed.thumbnail_url =
            sanitize_web_favicon_url(feed.thumbnail_url.as_deref(), base_hint, forwarded_https);
        sanitize_opt_plain(&mut feed.description);
    }
    collect_item_favicons_and_sanitize(
        &mut results.inbox_items,
        forwarded_https,
        true,
        favicon_candidates,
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
}
