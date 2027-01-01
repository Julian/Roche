use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};

use axum::{Json, extract::State};
use roche_core::{
    discography::normalize_album_match_key,
    math::{render_inline_math_html, strip_inline_math_delimiters},
};
use serde::{Deserialize, Serialize};

use super::{
    links::{
        WebExternalLink, collect_web_external_links, extract_entry_tags,
        load_artist_id_by_lower_name,
    },
    render_title_maps, resolve_web_favicon_candidates, sanitize_catalog_creators,
    sanitize_collection_plain_fields, sanitize_opt_plain,
};
use crate::{
    api::{
        error::{ApiError, OptionalProblemJson, ProblemJson, ProblemPath, ProblemQuery},
        http_auth::RequestSecurityContext,
    },
    content::render_summary_paragraphs_html,
    db::{CollectionSummary, ConsumptionLogView, EntryDetailView},
    domain::{CollectionRole, ConsumptionStatus, EntryKind},
    service::{
        AppError, EntryListAppearance, EntryQueueToggleOutcome, RocheService,
        enrich::{
            AlbumTrack, DiscographyAlbum, EnrichService, extract_album_tracks,
            extract_artist_discography, infer_album_release_type,
        },
    },
};

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryDetailRichQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    merge_preview: Option<String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryParentListLink {
    id: String,
    slug: String,
    title: String,
    has_generator: bool,
    is_editable_manual: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
#[expect(clippy::struct_excessive_bools)]
pub(in crate::api) struct EntryDetailRichPayload {
    detail: EntryDetailView,
    needs_enrich: bool,
    can_refresh: bool,
    appearances: Vec<EntryListAppearance>,
    #[cfg_attr(test, ts(type = "Record<string, TierLetter>"))]
    child_tiers: HashMap<String, char>,
    child_release_types: HashMap<String, String>,
    artist_subtitle: Option<String>,
    has_reader_item: bool,
    is_subscribed_feed: bool,
    child_reader_item_ids: HashSet<String>,
    artist_links: HashMap<String, String>,
    external_links: Vec<WebExternalLink>,
    tags: Vec<String>,
    tracks: Vec<AlbumTrack>,
    external_discography: Vec<DiscographyAlbum>,
    external_discography_title_plain: Vec<String>,
    want_queue_slug: Option<String>,
    parent_lists: Vec<EntryParentListLink>,
    available_manual_lists: Vec<CollectionSummary>,
    title_html: String,
    title_plain: String,
    creators_plain: Vec<String>,
    summary_html: Option<String>,
    child_title_html: HashMap<String, String>,
    child_title_plain: HashMap<String, String>,
    favicon_candidates: Vec<String>,
    merge_preview: Option<EntryDetailView>,
    merge_preview_error: Option<String>,
}

#[expect(clippy::too_many_lines)]
pub(in crate::api) async fn entry_detail_rich_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<EntryDetailRichQuery>,
) -> Result<Json<EntryDetailRichPayload>, ApiError> {
    let catalog = service.catalog();
    let catalog_repo = catalog.repo();
    let mut detail = catalog_repo
        .get_entry_detail(&id)
        .await?
        .ok_or_else(|| ApiError::not_found(format!("Entry '{id}' not found")))?;

    let needs_enrich = service.enrich().needs_enrichment(&detail);
    let can_refresh = EnrichService::can_manual_refresh(&detail);

    // Artist pages load a bounded sample of Song children internally for Spotify artist-URI
    // discovery; exclude songs from the UI payload so they never pollute tracks or discography.
    if detail.entry.kind == EntryKind::Artist {
        detail.children.retain(|c| c.kind != EntryKind::Song);
    }

    let mut relevant_creators: Vec<String> = detail.entry.creators.clone();
    relevant_creators.extend(detail.children.iter().flat_map(|c| c.creators.iter().cloned()));
    relevant_creators.extend(detail.parents.iter().flat_map(|p| p.creators.iter().cloned()));

    let items_repo = service.db().items();
    let feeds_repo = service.db().feeds();
    let mut reader_check_ids = Vec::with_capacity(detail.children.len() + 1);
    reader_check_ids.push(detail.entry.id.clone());
    for child in &detail.children {
        if child.kind.is_reader_openable() || child.kind == EntryKind::Book {
            reader_check_ids.push(child.id.clone());
        }
    }
    let (
        artist_links,
        mut appearances,
        collections_res,
        reader_ids_res,
        is_subscribed_feed_res,
        child_tiers,
    ) = tokio::join!(
        load_artist_id_by_lower_name(&service, &relevant_creators),
        catalog.load_entry_ranked_appearances(&detail),
        catalog_repo.list_collections(true, false),
        items_repo.reader_openable_ids(&reader_check_ids),
        feeds_repo.is_subscribed_feed(&detail.entry.id),
        catalog.load_tiers_for_entries(&detail.children),
    );
    let all_lists = collections_res.unwrap_or_default();
    let list_by_id: HashMap<&str, &CollectionSummary> =
        all_lists.iter().map(|c| (c.id.as_str(), c)).collect();

    let want_queue_slug =
        detail.parents.iter().filter(|p| p.kind == EntryKind::Collection).find_map(|p| {
            let col = list_by_id.get(p.id.as_str())?;
            (col.role == CollectionRole::Want)
                .then(|| col.slug.clone().unwrap_or_else(|| col.id.clone()))
        });

    let mut parent_lists: Vec<EntryParentListLink> = detail
        .parents
        .iter()
        .filter(|p| p.kind == EntryKind::Collection)
        .filter_map(|p| {
            let col = list_by_id.get(p.id.as_str())?;
            if !matches!(col.role, CollectionRole::List | CollectionRole::System) {
                return None;
            }
            Some(EntryParentListLink {
                id: col.id.clone(),
                slug: col.slug.clone().unwrap_or_else(|| col.id.clone()),
                title: col.title.clone(),
                has_generator: col.has_generator,
                is_editable_manual: col.is_manual()
                    && !col.has_generator
                    && col.role == CollectionRole::List,
            })
        })
        .collect();
    let joined_list_ids: HashSet<&str> = parent_lists.iter().map(|p| p.id.as_str()).collect();
    let mut available_manual_lists: Vec<CollectionSummary> = all_lists
        .into_iter()
        .filter(|c| {
            c.is_manual()
                && !c.has_generator
                && c.role == CollectionRole::List
                && !joined_list_ids.contains(c.id.as_str())
        })
        .collect();

    let (mut merge_preview, merge_preview_error) = if let Some(raw_target) =
        q.merge_preview.as_deref().map(str::trim).filter(|s| !s.is_empty())
    {
        match catalog_repo.resolve_entry(raw_target, None, None).await.map_err(AppError::from) {
            Ok(target) if target.id == detail.entry.id => {
                (None, Some("Cannot merge an entry into itself.".to_owned()))
            }
            Ok(target) => match catalog_repo.get_entry_detail(&target.id).await {
                Ok(Some(td)) => (Some(td), None),
                _ => (None, Some(format!("Could not load canonical target '{}'.", target.title))),
            },
            Err(app_err) => {
                let safe_err = match &app_err {
                    AppError::NotFound(m) | AppError::BadRequest(m) => {
                        format!("Could not find target '{raw_target}': {m}")
                    }
                    AppError::AmbiguousLookup { detail, .. } => detail.clone(),
                    _ => {
                        tracing::error!(error = %app_err, target = %raw_target, "merge preview lookup failed");
                        "Unable to resolve merge target right now.".to_owned()
                    }
                };
                (None, Some(safe_err))
            }
        }
    } else {
        (None, None)
    };

    let reader_ids = reader_ids_res.unwrap_or_default();
    let has_reader_item = reader_ids.contains(&detail.entry.id);
    let is_subscribed_feed = is_subscribed_feed_res.unwrap_or(false);
    let child_reader_item_ids: HashSet<String> = detail
        .children
        .iter()
        .filter(|c| reader_ids.contains(&c.id))
        .map(|c| c.id.clone())
        .collect();
    let mut tracks =
        if detail.entry.kind == EntryKind::Album { extract_album_tracks(&detail) } else { vec![] };
    let external_links = collect_web_external_links(&detail.entry, None);
    let tags = extract_entry_tags(&detail.entry);

    let mut artist_subtitle = if detail.entry.kind == EntryKind::Artist {
        detail
            .entry
            .metadata
            .get("subtitle")
            .and_then(serde_json::Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToOwned::to_owned)
    } else {
        None
    };

    let child_release_types: HashMap<String, String> = if detail.entry.kind == EntryKind::Artist {
        detail.children.iter().map(|c| (c.id.clone(), infer_album_release_type(c))).collect()
    } else {
        HashMap::new()
    };

    // Filter external iTunes discography against already-owned Album children using
    // Apple Music ID first, then folded (title_key, release_type) so a Single, Book, or
    // title-track Song never suppresses a Studio Album (and vice versa).
    let owned_apple_ids: HashSet<String> = detail
        .children
        .iter()
        .filter(|c| c.kind == EntryKind::Album)
        .filter_map(|c| c.identifier("apple_music").map(|s| s.trim().to_owned()))
        .filter(|s| !s.is_empty())
        .collect();
    let owned_typed_keys: HashSet<(String, String)> = detail
        .children
        .iter()
        .filter(|c| c.kind == EntryKind::Album)
        .filter_map(|c| {
            let key = normalize_album_match_key(&c.title);
            (!key.is_empty()).then(|| (key, infer_album_release_type(c)))
        })
        .collect();
    let external_discography: Vec<DiscographyAlbum> = if detail.entry.kind == EntryKind::Artist {
        extract_artist_discography(&detail.entry)
            .into_iter()
            .filter(|a| {
                let id_match =
                    a.apple_music_id.as_deref().is_some_and(|am| owned_apple_ids.contains(am));
                let title_key = normalize_album_match_key(&a.title);
                let typed_match = owned_typed_keys.contains(&(title_key, a.release_type.clone()));
                !id_match && !typed_match
            })
            .collect()
    } else {
        Vec::new()
    };

    let title_html = render_inline_math_html(&detail.entry.title);
    let title_plain = strip_inline_math_delimiters(&detail.entry.title);
    let creators_plain: Vec<String> =
        detail.entry.creators.iter().map(|c| strip_inline_math_delimiters(c)).collect();
    let external_discography_title_plain: Vec<String> =
        external_discography.iter().map(|a| strip_inline_math_delimiters(&a.title)).collect();
    let summary_html = detail.entry.summary.as_deref().and_then(render_summary_paragraphs_html);
    let (child_title_html, mut child_title_plain) =
        render_title_maps(detail.children.iter().map(|c| (c.id.as_str(), c.title.as_str())));
    for parent in &detail.parents {
        child_title_plain
            .entry(parent.id.clone())
            .or_insert_with(|| strip_inline_math_delimiters(&parent.title));
    }
    if let Some(ref mut preview) = merge_preview {
        child_title_plain
            .entry(preview.entry.id.clone())
            .or_insert_with(|| strip_inline_math_delimiters(&preview.entry.title));
        sanitize_catalog_creators(&mut preview.entry);
    }
    let favicon_candidates = resolve_web_favicon_candidates(
        detail.entry.thumbnail_url.as_deref(),
        None,
        detail.entry.url.as_deref(),
        None,
        sec.forwarded_https,
    );

    sanitize_opt_plain(&mut artist_subtitle);
    for track in &mut tracks {
        track.title = strip_inline_math_delimiters(&track.title);
        for artist in &mut track.artists {
            *artist = strip_inline_math_delimiters(artist);
        }
    }
    for app in &mut appearances {
        app.title = strip_inline_math_delimiters(&app.title);
    }
    for list in &mut parent_lists {
        list.title = strip_inline_math_delimiters(&list.title);
    }
    for list in &mut available_manual_lists {
        sanitize_collection_plain_fields(list);
    }
    for child in &mut detail.children {
        sanitize_catalog_creators(child);
    }
    for parent in &mut detail.parents {
        sanitize_catalog_creators(parent);
    }

    Ok(Json(EntryDetailRichPayload {
        detail,
        needs_enrich,
        can_refresh,
        appearances,
        child_tiers,
        child_release_types,
        artist_subtitle,
        has_reader_item,
        is_subscribed_feed,
        child_reader_item_ids,
        artist_links,
        external_links,
        tags,
        tracks,
        external_discography,
        external_discography_title_plain,
        want_queue_slug,
        parent_lists,
        available_manual_lists,
        title_html,
        title_plain,
        creators_plain,
        summary_html,
        child_title_html,
        child_title_plain,
        favicon_candidates,
        merge_preview,
        merge_preview_error,
    }))
}

pub(in crate::api) async fn entry_refresh_metadata_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<EntryDetailView>, ApiError> {
    let updated = service.enrich().refresh_entry_metadata_now(&id).await?;
    Ok(Json(updated))
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryQueueToggleRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    queue: Option<String>,
}

pub(in crate::api) async fn entry_queue_toggle_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    OptionalProblemJson(req): OptionalProblemJson<EntryQueueToggleRequest>,
) -> Result<Json<EntryQueueToggleOutcome>, ApiError> {
    let mut outcome = service.catalog().toggle_entry_want_queue(&id, req.queue.as_deref()).await?;
    outcome.queue_title = strip_inline_math_delimiters(&outcome.queue_title);
    Ok(Json(outcome))
}

fn deserialize_consumption_status<'de, D>(deserializer: D) -> Result<ConsumptionStatus, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let raw = String::deserialize(deserializer)?;
    raw.parse::<ConsumptionStatus>().map_err(serde::de::Error::custom)
}

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryLogRequest {
    #[serde(deserialize_with = "deserialize_consumption_status")]
    status: ConsumptionStatus,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    notes: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    rank_after: bool,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(in crate::api) struct EntryLogResponse {
    logged: ConsumptionLogView,
    rank_slug: Option<String>,
}

pub(in crate::api) async fn entry_log_post(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<EntryLogRequest>,
) -> Result<Json<EntryLogResponse>, ApiError> {
    let (logged, rank_slug) = service
        .log_entry_and_resolve_rank_target(&id, req.status, req.notes.as_deref(), req.rank_after)
        .await?;
    Ok(Json(EntryLogResponse { logged, rank_slug }))
}

#[cfg(test)]
mod tests {
    use axum::{
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use serde_json::{Value, json};
    use tower::ServiceExt as _;

    use super::*;
    use crate::{
        api::ApiRoutes,
        db::{Db, UpsertEntryInput},
        ingest::FeedFetcher,
        service::create_device_token,
    };

    #[derive(Clone)]
    struct DummyEntryFetcher;

    impl FeedFetcher for DummyEntryFetcher {
        fn fetch_feed(
            &self,
            _url: &url::Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unused")))
        }
    }

    #[test]
    fn entry_log_request_accepts_consumption_status_aliases_and_rejects_invalid() {
        let finished: EntryLogRequest =
            serde_json::from_str(r#"{"status":" Finished "}"#).expect("finished alias");
        assert_eq!(finished.status, ConsumptionStatus::Consumed);

        let skipped: EntryLogRequest =
            serde_json::from_str(r#"{"status":"SKIPPED"}"#).expect("skipped alias");
        assert_eq!(skipped.status, ConsumptionStatus::Abandoned);

        let err = serde_json::from_str::<EntryLogRequest>(r#"{"status":"paused"}"#)
            .expect_err("invalid status should fail");
        assert!(err.to_string().contains("Unknown consumption status 'paused'"));
    }

    #[tokio::test]
    async fn entry_detail_preserves_raw_editable_creators_with_plain_sidecar() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "entry-creators-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyEntryFetcher);

        let album = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                id: Some("album-raw-creators".to_owned()),
                kind: Some(EntryKind::Album),
                title: "Album $O(n)$".to_owned(),
                creators: vec![
                    "$uicideboy$".to_owned(),
                    "A$AP Rocky & A$AP Ferg".to_owned(),
                    "<i>Ada</i> &amp; Bob".to_owned(),
                ],
                url: None,
                published_at: None,
                release_year: Some(2024),
                summary: None,
                thumbnail_url: None,
                metadata: None,
                identifiers: Vec::new(),
                parent_collection_id: None,
                parent_position: None,
            })
            .await
            .expect("upsert album");

        let resp = app
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri(format!("/api/v1/catalog/entries/{}/detail", album.id))
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("build album req"),
            )
            .await
            .expect("album oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let json: Value = serde_json::from_slice(
            &to_bytes(resp.into_body(), usize::MAX).await.expect("album body"),
        )
        .expect("parse album json");

        assert_eq!(json["detail"]["entry"]["title"], "Album $O(n)$");
        assert_eq!(json["title_plain"], "Album O(n)");
        assert_eq!(json["detail"]["entry"]["creators"][0], "$uicideboy$");
        assert_eq!(json["detail"]["entry"]["creators"][1], "A$AP Rocky & A$AP Ferg");
        assert_eq!(json["detail"]["entry"]["creators"][2], "<i>Ada</i> &amp; Bob");
        assert_eq!(json["creators_plain"][0], "uicideboy");
        assert_eq!(
            json["creators_plain"][1],
            strip_inline_math_delimiters("A$AP Rocky & A$AP Ferg")
        );
        assert_eq!(json["creators_plain"][2], "Ada & Bob");
    }

    #[tokio::test]
    async fn entry_detail_preserves_raw_external_discography_with_plain_sidecar() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "entry-discog-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyEntryFetcher);

        let artist = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                id: Some("artist-raw-discog".to_owned()),
                kind: Some(EntryKind::Artist),
                title: "$uicideboy$".to_owned(),
                creators: Vec::new(),
                url: None,
                published_at: None,
                release_year: None,
                summary: None,
                thumbnail_url: None,
                metadata: Some(json!({
                    "discography": [
                        {
                            "title": "<i>Live</i> $O(n)$ &amp; Tape",
                            "release_year": 2024,
                            "release_type": "album"
                        }
                    ]
                })),
                identifiers: Vec::new(),
                parent_collection_id: None,
                parent_position: None,
            })
            .await
            .expect("upsert artist");

        let resp = app
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri(format!("/api/v1/catalog/entries/{}/detail", artist.id))
                    .header(header::AUTHORIZATION, &auth)
                    .body(Body::empty())
                    .expect("build artist req"),
            )
            .await
            .expect("artist oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        let json: Value = serde_json::from_slice(
            &to_bytes(resp.into_body(), usize::MAX).await.expect("artist body"),
        )
        .expect("parse artist json");

        assert_eq!(json["detail"]["entry"]["title"], "$uicideboy$");
        assert_eq!(json["external_discography"][0]["title"], "<i>Live</i> $O(n)$ &amp; Tape");
        assert_eq!(json["external_discography_title_plain"][0], "Live O(n) & Tape");
    }

    async fn fetch_detail_json(app: axum::Router, auth: &str, entry_id: &str) -> Value {
        let resp = app
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri(format!("/api/v1/catalog/entries/{entry_id}/detail"))
                    .header(header::AUTHORIZATION, auth)
                    .body(Body::empty())
                    .expect("build detail req"),
            )
            .await
            .expect("detail oneshot");
        assert_eq!(resp.status(), StatusCode::OK);
        serde_json::from_slice(&to_bytes(resp.into_body(), usize::MAX).await.expect("detail body"))
            .expect("parse detail json")
    }

    #[tokio::test]
    async fn entry_detail_exposes_is_subscribed_feed_and_child_reader_item_ids() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "entry-podcast-detail-test", 32).await.expect("token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, DummyEntryFetcher);

        let pod_url = url::Url::parse("https://show.example.com/feed.xml").expect("url");
        let pod_feed = db
            .feeds()
            .create(crate::domain::FeedType::Podcast, &pod_url, Some("Show Notes Pod"), None)
            .await
            .expect("create podcast feed");
        let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
        <channel>
            <title>Show Notes Pod</title>
            <item>
                <title>Episode One</title>
                <guid>ep-one-1</guid>
                <link>https://show.example.com/ep/1</link>
                <enclosure url="https://cdn.show.example.com/ep1.mp3" length="1200000" type="audio/mpeg"/>
                <itunes:duration>10:00</itunes:duration>
            </item>
        </channel>
        </rss>"#;
        let batch =
            crate::ingest::FeedIngester::parse_feed_content(crate::domain::FeedType::Podcast, xml)
                .expect("parse podcast xml");
        let ep_id =
            db.feeds().record_poll_batch(&pod_feed.id, &batch).await.expect("record poll batch")[0]
                .0
                .clone();

        let sub_json = fetch_detail_json(app.clone(), &auth, &pod_feed.id).await;
        assert_eq!(sub_json["is_subscribed_feed"].as_bool(), Some(true));
        let child_reader_ids: Vec<&str> = sub_json["child_reader_item_ids"]
            .as_array()
            .expect("child_reader_item_ids array")
            .iter()
            .filter_map(Value::as_str)
            .collect();
        assert_eq!(child_reader_ids, vec![ep_id.as_str()]);

        let manual_pod = db
            .catalog()
            .upsert_entry(&UpsertEntryInput {
                id: Some("unsub-pod-1".to_owned()),
                kind: Some(EntryKind::Podcast),
                title: "Unsubscribed Podcast".to_owned(),
                creators: vec!["Host".to_owned()],
                url: Some("https://unsub.example.com".to_owned()),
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
            .expect("upsert unsub pod");

        let unsub_json = fetch_detail_json(app, &auth, &manual_pod.id).await;
        assert_eq!(unsub_json["is_subscribed_feed"].as_bool(), Some(false));
        assert_eq!(
            unsub_json["child_reader_item_ids"].as_array().expect("empty array").as_slice(),
            &[] as &[serde_json::Value]
        );
    }
}
