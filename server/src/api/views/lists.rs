use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use axum::{Json, extract::State, http::StatusCode};
use roche_core::math::strip_inline_math_delimiters;
use serde::{Deserialize, Serialize};

use super::{
    LIST_PAGE_SIZE, ViewHydrationInput,
    links::{WebExternalLink, collect_web_external_links, extract_entry_tags},
    load_sanitized_collection_previews, sanitize_catalog_creators,
    sanitize_collection_plain_fields, sanitize_generator_plain_fields,
};
use crate::{
    api::error::{ApiError, ProblemJson, ProblemPath, ProblemQuery},
    db::{CatalogEntry, CatalogSearchOptions, CollectionGeneratorState, CollectionSummary},
    domain::{EntryKind, ListStatusFilter},
    service::{
        RankedCollectionFilter, RankedCollectionView, ResolveAddListEntryOutcome, RocheService,
    },
};

const CATALOG_SEARCH_LIMIT: usize = 80;

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ListsOverviewQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    q: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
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
    reader_item_ids: HashSet<String>,
    subscribed_feed_ids: HashSet<String>,
    artist_links: HashMap<String, String>,
    title_html: HashMap<String, String>,
    title_plain: HashMap<String, String>,
}

fn sanitize_lists_overview_plain(
    collections: &mut [CollectionSummary],
    generators: &mut HashMap<String, CollectionGeneratorState>,
    search_entries: Option<&mut [CatalogEntry]>,
) {
    for col in collections {
        sanitize_collection_plain_fields(col);
    }
    for gen_state in generators.values_mut() {
        sanitize_generator_plain_fields(gen_state);
    }
    if let Some(matched) = search_entries {
        for entry in matched {
            sanitize_catalog_creators(entry);
        }
    }
}

pub(in crate::api) async fn lists_overview_get(
    State(service): State<Arc<RocheService>>,
    ProblemQuery(query): ProblemQuery<ListsOverviewQuery>,
) -> Result<Json<ListsOverviewPayload>, ApiError> {
    let catalog_repo = service.db().catalog();
    let mut collections = catalog_repo.list_collections(false, false).await?;
    let clean_q = query.q.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let raw_kind = query.kind.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let (parsed_kind, invalid_kind) =
        raw_kind.map_or((None, None), |raw| match EntryKind::parse_flexible(raw) {
            Ok(k) if k != EntryKind::Collection => (Some(k), None),
            _ => (None, Some(raw.to_owned())),
        });
    let is_searching = clean_q.is_some() || parsed_kind.is_some() || invalid_kind.is_some();

    let (mut search_entries, search_truncated) = if invalid_kind.is_some() {
        (Some(Vec::new()), false)
    } else if is_searching {
        let mut matched = catalog_repo
            .search_entries_with_options(
                clean_q,
                parsed_kind,
                CATALOG_SEARCH_LIMIT + 1,
                CatalogSearchOptions { exclude_collections: true, exclude_subscribed_feeds: false },
            )
            .await?;
        let truncated = matched.len() > CATALOG_SEARCH_LIMIT;
        matched.truncate(CATALOG_SEARCH_LIMIT);
        (Some(matched), truncated)
    } else {
        (None, false)
    };

    let previews = load_sanitized_collection_previews(&service, &collections).await;

    let mut generators: HashMap<String, CollectionGeneratorState> =
        if collections.iter().any(|c| c.has_generator) {
            catalog_repo
                .list_collection_generators(false)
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
            hydration.push_entry(e, true);
        }
    }
    let mut generator_external_links = HashMap::new();
    for g in generators.values() {
        if let Some(ref e) = g.current_entry {
            hydration.push_entry(e, true);
            generator_external_links.insert(e.id.clone(), collect_web_external_links(e, None));
        }
    }
    let meta = hydration.hydrate(&service).await;

    let dynamic_collection_ids: HashSet<String> =
        collections.iter().filter(|c| c.is_dynamic()).map(|c| c.id.clone()).collect();
    sanitize_lists_overview_plain(&mut collections, &mut generators, search_entries.as_deref_mut());

    Ok(Json(ListsOverviewPayload {
        collections,
        dynamic_collection_ids,
        previews,
        generators,
        generator_external_links,
        search_entries,
        search_truncated,
        invalid_kind,
        reader_item_ids: meta.reader_item_ids,
        subscribed_feed_ids: meta.subscribed_feed_ids,
        artist_links: meta.artist_links,
        title_html: meta.title_html,
        title_plain: meta.title_plain,
    }))
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ListDetailQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    page: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    status: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    tier: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    kind: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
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
    subscribed_feed_ids: HashSet<String>,
    artist_links: HashMap<String, String>,
    generator: Option<CollectionGeneratorState>,
    generator_external_links: Vec<WebExternalLink>,
    generator_tags: Vec<String>,
    title_html: HashMap<String, String>,
    title_plain: HashMap<String, String>,
    entry_feed_titles: HashMap<String, String>,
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
    let mut page = service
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

    let mut generator = if page.view.collection.has_generator {
        let gen_key = page.view.collection.slug.as_deref().unwrap_or(&page.view.collection.id);
        service.db().catalog().get_collection_generator(gen_key).await.ok()
    } else {
        None
    };

    let mut hydration = ViewHydrationInput::default();
    let mut row_entry_ids = Vec::with_capacity(page.view.rows.len());
    for r in &page.view.rows {
        hydration.push_entry(&r.entry, true);
        row_entry_ids.push(r.entry.id.clone());
    }
    let (generator_external_links, generator_tags) =
        generator.as_ref().and_then(|gs| gs.current_entry.as_ref()).map_or_else(
            || (Vec::new(), Vec::new()),
            |drawn| {
                hydration.push_entry(drawn, false);
                (collect_web_external_links(drawn, None), extract_entry_tags(drawn))
            },
        );
    let catalog_repo = service.db().catalog();
    let (meta, entry_feed_titles_res) = tokio::join!(
        hydration.hydrate(&service),
        catalog_repo.load_primary_feed_titles_for_entries(&row_entry_ids),
    );
    let entry_feed_titles = entry_feed_titles_res?;

    let is_dynamic = page.view.collection.is_dynamic();
    sanitize_collection_plain_fields(&mut page.view.collection);
    for row in &mut page.view.rows {
        sanitize_catalog_creators(&mut row.entry);
    }
    if let Some(gen_state) = generator.as_mut() {
        sanitize_generator_plain_fields(gen_state);
    }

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
        subscribed_feed_ids: meta.subscribed_feed_ids,
        artist_links: meta.artist_links,
        generator,
        generator_external_links,
        generator_tags,
        title_html: meta.title_html,
        title_plain: meta.title_plain,
        entry_feed_titles,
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

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct ResolveAddListEntryResponse {
    #[serde(flatten)]
    outcome: ResolveAddListEntryOutcome,
    title_plain: String,
}

pub(in crate::api) async fn list_add_resolved_entry(
    State(service): State<Arc<RocheService>>,
    ProblemPath(slug): ProblemPath<String>,
    ProblemJson(req): ProblemJson<ResolveAddListEntryRequest>,
) -> Result<(StatusCode, Json<ResolveAddListEntryResponse>), ApiError> {
    let mut outcome = service
        .catalog()
        .resolve_or_create_and_add_to_collection(
            &slug,
            &req.title_or_id,
            req.kind.as_deref(),
            req.creators,
            req.release_year,
        )
        .await?;
    let title_plain = strip_inline_math_delimiters(&outcome.entry.title);
    sanitize_catalog_creators(&mut outcome.entry);
    Ok((StatusCode::CREATED, Json(ResolveAddListEntryResponse { outcome, title_plain })))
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
        domain::{CollectionRole, EntryKind},
        ingest::FeedFetcher,
        service::create_device_token,
    };

    #[derive(Clone)]
    struct DummyListsFetcher;

    impl FeedFetcher for DummyListsFetcher {
        fn fetch_feed(
            &self,
            _url: &url::Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unused")))
        }
    }

    #[tokio::test]
    async fn lists_overview_sanitizes_preview_title_and_preserves_thumbnail_url() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "lists-overview-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyListsFetcher);

        let col = db
            .catalog()
            .create_manual_collection(
                "Favorite <i>Papers</i>",
                Some("fav-papers"),
                CollectionRole::List,
                None,
                None,
            )
            .await
            .expect("create collection");

        let raw_thumb = "https://cdn.example.com/cover.jpg?a=1&copy=2&price=$5";
        db.catalog()
            .upsert_entry(&UpsertEntryInput {
                id: Some("paper-preview-1".to_owned()),
                kind: Some(EntryKind::Paper),
                title: "<i>Bounds</i> for $O(n \\log n)$ &amp; $\\alpha \\le \\beta$".to_owned(),
                creators: vec!["Ada".to_owned()],
                url: None,
                published_at: None,
                release_year: Some(2025),
                summary: None,
                thumbnail_url: Some(raw_thumb.to_owned()),
                metadata: None,
                identifiers: Vec::new(),
                parent_collection_id: Some(col.id.clone()),
                parent_position: None,
            })
            .await
            .expect("upsert entry");

        let req = Request::builder()
            .method("GET")
            .uri("/api/v1/catalog/lists/overview")
            .header(header::AUTHORIZATION, &auth)
            .body(Body::empty())
            .expect("build request");
        let resp = app.oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = to_bytes(resp.into_body(), usize::MAX).await.expect("read body");
        let json: Value = serde_json::from_slice(&bytes).expect("parse json");

        let preview = json["previews"][&col.id]
            .as_array()
            .expect("collection previews array")
            .first()
            .and_then(Value::as_array)
            .expect("first preview tuple");
        assert_eq!(preview[0], "Bounds for O(n log n) & α ≤ β");
        assert_eq!(preview[1], raw_thumb);
    }

    async fn get_subscribed_feed_ids(app: axum::Router, auth: &str, uri: &str) -> Vec<String> {
        let resp = app
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri(uri)
                    .header(header::AUTHORIZATION, auth)
                    .body(Body::empty())
                    .expect("build req"),
            )
            .await
            .expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let json: Value =
            serde_json::from_slice(&to_bytes(resp.into_body(), usize::MAX).await.expect("body"))
                .expect("parse json");
        json["subscribed_feed_ids"]
            .as_array()
            .expect("subscribed_feed_ids array")
            .iter()
            .filter_map(|v| v.as_str().map(ToOwned::to_owned))
            .collect()
    }

    #[tokio::test]
    async fn list_detail_overview_and_search_expose_subscribed_podcast_feed_ids() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "podcast-nav-lists-test", 32).await.expect("token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyListsFetcher);

        let feed_url = url::Url::parse("https://pod.example.com/rss.xml").expect("url");
        let subscribed_feed = db
            .feeds()
            .create(crate::domain::FeedType::Podcast, &feed_url, Some("Subscribed Pod"), None)
            .await
            .expect("create podcast feed");

        let manual_pod = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                id: Some("manual-pod-1".to_owned()),
                kind: Some(EntryKind::Podcast),
                title: "Manual Pod".to_owned(),
                creators: vec!["Host".to_owned()],
                url: Some("https://manual-pod.example.com".to_owned()),
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                parent_collection_id: None,
                parent_position: None,
            })
            .await
            .expect("upsert manual podcast");

        let expected = vec![subscribed_feed.id.clone()];
        let detail_ids = get_subscribed_feed_ids(
            app.clone(),
            &auth,
            "/api/v1/catalog/lists/podcasts/detail?status=all",
        )
        .await;
        assert_eq!(detail_ids, expected);
        assert!(!detail_ids.contains(&manual_pod.id));

        let overview_ids = get_subscribed_feed_ids(
            app.clone(),
            &auth,
            "/api/v1/catalog/lists/overview?kind=podcast",
        )
        .await;
        assert_eq!(overview_ids, expected);

        let search_ids = get_subscribed_feed_ids(app, &auth, "/api/v1/search/rich?q=Pod").await;
        assert_eq!(search_ids, expected);
    }

    #[tokio::test]
    async fn search_rich_populates_sanitized_collection_previews_and_filters_unsafe_thumbs() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "search-previews-test", 32).await.expect("token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, crate::ingest::OfflineFeedFetcher);

        let col = db
            .catalog()
            .create_manual_collection("Cosmic Cinema", None, CollectionRole::List, None, None)
            .await
            .expect("create collection");
        db.catalog()
            .upsert_entry(&UpsertEntryInput {
                id: Some("movie-ok-1".to_owned()),
                kind: Some(EntryKind::Movie),
                title: "<i>Solaris</i> $O(1)$".to_owned(),
                creators: vec!["Tarkovsky".to_owned()],
                thumbnail_url: Some("https://cdn.example.com/solaris.jpg".to_owned()),
                parent_collection_id: Some(col.id.clone()),
                parent_position: Some(1.0),
                ..UpsertEntryInput::default()
            })
            .await
            .expect("upsert valid movie");
        db.catalog()
            .upsert_entry(&UpsertEntryInput {
                id: Some("movie-ssrf-2".to_owned()),
                kind: Some(EntryKind::Movie),
                title: "Private Cover".to_owned(),
                creators: vec![],
                thumbnail_url: Some("http://127.0.0.1/secret.jpg".to_owned()),
                parent_collection_id: Some(col.id.clone()),
                parent_position: Some(2.0),
                ..UpsertEntryInput::default()
            })
            .await
            .expect("upsert private movie");

        let req = Request::builder()
            .method("GET")
            .uri("/api/v1/search/rich?q=Cosmic")
            .header(header::AUTHORIZATION, &auth)
            .body(Body::empty())
            .expect("req");
        let resp = app.clone().oneshot(req).await.expect("oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let bytes = to_bytes(resp.into_body(), usize::MAX).await.expect("body");
        let json: Value = serde_json::from_slice(&bytes).expect("json");
        let col_previews = json["collection_previews"][&col.id]
            .as_array()
            .expect("collection_previews for Cosmic Cinema");
        assert_eq!(col_previews.len(), 1);
        assert_eq!(col_previews[0][0], "Solaris O(1)");
        assert_eq!(col_previews[0][1], "https://cdn.example.com/solaris.jpg");

        // Blank query returns empty collection_previews map
        let empty_req = Request::builder()
            .method("GET")
            .uri("/api/v1/search/rich?q=")
            .header(header::AUTHORIZATION, &auth)
            .body(Body::empty())
            .expect("req");
        let empty_resp = app.oneshot(empty_req).await.expect("oneshot");
        assert_eq!(empty_resp.status(), StatusCode::OK);
        let empty_bytes = to_bytes(empty_resp.into_body(), usize::MAX).await.expect("body");
        let empty_json: Value = serde_json::from_slice(&empty_bytes).expect("json");
        assert_eq!(empty_json["collection_previews"], serde_json::json!({}));
    }
}
