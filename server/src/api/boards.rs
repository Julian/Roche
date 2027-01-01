use std::{collections::HashMap, sync::Arc};

use axum::{Json, extract::State, http::StatusCode};
use roche_core::{boards::BoardOrderMode, math::strip_inline_math_delimiters};
use serde::{Deserialize, Serialize};

use super::{
    BackgroundQuery,
    error::{ApiError, ProblemJson, ProblemPath, ProblemQuery},
    http_auth::RequestSecurityContext,
    views::{
        hydrate_board_item_for_web, render_title_plain_map, resolve_board_item_favicon_candidates,
    },
};
use crate::{
    db::{Board, BoardItemState},
    service::{BoardItemsPage, CreateBoardInput, ListBoardItemsParams, RocheService},
};

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct UpdateBoardRequest {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    title: Option<String>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    order_mode: Option<BoardOrderMode>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    poll_interval: Option<i64>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    is_active: Option<bool>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct BoardsListResponse {
    boards: Vec<Board>,
    title_plain: HashMap<String, String>,
}

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct BoardItemsPagePayload {
    #[serde(flatten)]
    page: BoardItemsPage,
    board_title_plain: String,
    title_plain: HashMap<String, String>,
    favicon_candidates: HashMap<String, Vec<String>>,
}

#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct BoardItemsQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    page: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    per_page: Option<usize>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    include_dismissed: Option<bool>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    dismissed_only: Option<bool>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    live_more: Option<bool>,
    #[serde(default)]
    #[cfg_attr(test, ts(optional = nullable))]
    live_offset: Option<usize>,
}

impl From<BoardItemsQuery> for ListBoardItemsParams {
    fn from(q: BoardItemsQuery) -> Self {
        Self {
            page: q.page,
            per_page: q.per_page,
            include_dismissed: q.include_dismissed.unwrap_or(false),
            dismissed_only: q.dismissed_only.unwrap_or(false),
            live_more: q.live_more.unwrap_or(false),
            live_offset: q.live_offset,
        }
    }
}

pub(super) async fn boards_list(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<BoardsListResponse>, ApiError> {
    let boards = service.boards().list().await?;
    let title_plain =
        boards.iter().map(|b| (b.id.clone(), strip_inline_math_delimiters(&b.title))).collect();
    Ok(Json(BoardsListResponse { boards, title_plain }))
}

pub(super) async fn boards_create(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<CreateBoardInput>,
) -> Result<(StatusCode, Json<Board>), ApiError> {
    let board = service.boards().create(req).await?;
    Ok((StatusCode::CREATED, Json(board)))
}

pub(super) async fn boards_update(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemJson(req): ProblemJson<UpdateBoardRequest>,
) -> Result<Json<Board>, ApiError> {
    let updated = service
        .boards()
        .update(&id, req.title.as_deref(), req.order_mode, req.poll_interval, req.is_active)
        .await?;
    Ok(Json(updated))
}

pub(super) async fn boards_delete(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<StatusCode, ApiError> {
    service.boards().delete(&id).await?;
    Ok(StatusCode::NO_CONTENT)
}

pub(super) async fn boards_archive(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<Board>, ApiError> {
    let archived = service.boards().archive(&id).await?;
    Ok(Json(archived))
}

pub(super) async fn boards_unarchive(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
) -> Result<Json<Board>, ApiError> {
    let unarchived = service.boards().unarchive(&id).await?;
    Ok(Json(unarchived))
}

pub(super) async fn boards_refresh(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(q): ProblemQuery<BackgroundQuery>,
) -> Result<Json<Board>, ApiError> {
    if q.background {
        let board = service.boards().refresh_in_background(&id).await?;
        return Ok(Json(board));
    }
    let refreshed = service.boards().refresh(&id).await?;
    Ok(Json(refreshed))
}

pub(super) async fn boards_items(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    ProblemPath(id): ProblemPath<String>,
    ProblemQuery(query): ProblemQuery<BoardItemsQuery>,
) -> Result<Json<BoardItemsPagePayload>, ApiError> {
    let mut page = service.boards().list_items(&id, query.into()).await?;
    let board_title_plain = strip_inline_math_delimiters(&page.board.title);
    let title_plain = render_title_plain_map(
        page.items.iter().map(|i| (i.external_id.as_str(), i.title.as_str())),
    );
    let favicon_candidates = page
        .items
        .iter()
        .map(|i| {
            (i.external_id.clone(), resolve_board_item_favicon_candidates(i, sec.forwarded_https))
        })
        .collect();
    for item in &mut page.items {
        hydrate_board_item_for_web(item, true);
    }
    Ok(Json(BoardItemsPagePayload { page, board_title_plain, title_plain, favicon_candidates }))
}

pub(super) async fn boards_item_seen(
    State(service): State<Arc<RocheService>>,
    ProblemPath((id, external_id)): ProblemPath<(String, String)>,
) -> Result<Json<BoardItemState>, ApiError> {
    let state = service.boards().mark_seen(&id, &external_id).await?;
    Ok(Json(state))
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use axum::{
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use roche_core::boards::HackerNewsSection;
    use serde_json::{Value, json};
    use tower::ServiceExt;
    use url::Url;

    use crate::{api::ApiRoutes, db::Db, ingest::FeedFetcher, service::create_device_token};

    #[derive(Clone)]
    struct MockBoardApiFetcher;

    impl FeedFetcher for MockBoardApiFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let s = url.as_str().to_owned();
            async move {
                if s == HackerNewsSection::Top.api_stories_url() {
                    Ok("[201, 202, 203, 204]".to_owned())
                } else if s.ends_with("/item/201.json") {
                    Ok(r#"{"id":201,"type":"story","title":"Alpha Post","url":"https://example.com/alpha","by":"alice","score":210,"descendants":44,"time":1732300000}"#.to_owned())
                } else if s.ends_with("/item/202.json") {
                    Ok(r#"{"id":202,"type":"story","title":"Beta Post","url":"https://example.com/beta","by":"bob","score":180,"descendants":31,"time":1732300100}"#.to_owned())
                } else if s.ends_with("/item/203.json") {
                    Ok(r#"{"id":203,"type":"story","title":"Gamma Post","url":"https://example.com/gamma","by":"carol","score":140,"descendants":19,"time":1732300200}"#.to_owned())
                } else if s.ends_with("/item/204.json") {
                    Ok(r#"{"id":204,"type":"story","title":"Delta Post","url":"https://example.com/delta","by":"dave","score":110,"descendants":7,"time":1732300300}"#.to_owned())
                } else {
                    Err(anyhow::anyhow!("unexpected api test url: {s}"))
                }
            }
        }

        fn fetch_html(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send {
            let res = if url.as_str() == "https://example.com/alpha" {
                Some(
                    "<html><head><title>Alpha</title></head><body><article><p>Alpha full body</p></article></body></html>"
                        .to_owned(),
                )
            } else {
                None
            };
            std::future::ready(Ok(res))
        }
    }

    async fn send_json(
        app: &axum::Router,
        method: &str,
        uri: &str,
        auth: Option<&str>,
        payload: Option<Value>,
    ) -> (StatusCode, Value) {
        let mut builder = Request::builder().method(method).uri(uri);
        if let Some(bearer) = auth {
            builder = builder.header(header::AUTHORIZATION, bearer);
        }
        if payload.is_some() {
            builder = builder.header(header::CONTENT_TYPE, "application/json");
        }
        let body = payload.map_or_else(Body::empty, |v| Body::from(v.to_string()));
        let resp = app.clone().oneshot(builder.body(body).unwrap()).await.unwrap();
        let status = resp.status();
        let bytes = to_bytes(resp.into_body(), usize::MAX).await.unwrap();
        let json_val = if bytes.is_empty() {
            Value::Null
        } else {
            serde_json::from_slice(&bytes).unwrap_or(Value::Null)
        };
        (status, json_val)
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn test_boards_rest_api_full_lifecycle_reader_dismiss_and_promote() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "boards-api-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, MockBoardApiFetcher);

        // 1. Auth required
        let (status, _) = send_json(&app, "GET", "/api/v1/boards", None, None).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);

        // 2. SSRF URL rejected with 400
        let (status, problem) = send_json(
            &app,
            "POST",
            "/api/v1/boards",
            Some(&auth),
            Some(json!({ "url": "http://127.0.0.1/hn" })),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST);
        assert_eq!(problem["status"], 400);

        // 3. Create HN board (auto-detects section & auto-polls 4 stories)
        let (status, created) = send_json(
            &app,
            "POST",
            "/api/v1/boards",
            Some(&auth),
            Some(json!({ "url": "https://news.ycombinator.com/" })),
        )
        .await;
        assert_eq!(status, StatusCode::CREATED);
        let board_id = created["id"].as_str().unwrap().to_owned();
        assert_eq!(created["adapter_type"], "hacker_news");
        assert_eq!(created["source_key"], "top");
        assert_eq!(created["item_count"], 4);

        // Duplicate create returns 409 Conflict
        let (status, _) = send_json(
            &app,
            "POST",
            "/api/v1/boards",
            Some(&auth),
            Some(json!({ "section": "top" })),
        )
        .await;
        assert_eq!(status, StatusCode::CONFLICT);

        // 4. List, Get, Patch, Archive, Unarchive, Refresh, Refresh-All
        let (status, list_body) = send_json(&app, "GET", "/api/v1/boards", Some(&auth), None).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(list_body["boards"].as_array().unwrap().len(), 1);

        let (status, patched) = send_json(
            &app,
            "PATCH",
            &format!("/api/v1/boards/{board_id}"),
            Some(&auth),
            Some(json!({ "title": "HN Front Page", "order_mode": "chronological", "poll_interval": 45 })),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(patched["title"], "HN Front Page");
        assert_eq!(patched["order_mode"], "chronological");
        assert_eq!(patched["poll_interval"], 45);

        let (status, archived) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/archive"),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(archived["is_active"], false);

        let (status, unarchived) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/unarchive"),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(unarchived["is_active"], true);

        let (status, _) = send_json(
            &app,
            "PATCH",
            &format!("/api/v1/boards/{board_id}"),
            Some(&auth),
            Some(json!({ "order_mode": "ranked" })),
        )
        .await;
        assert_eq!(status, StatusCode::OK);

        let (status, refreshed) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/refresh"),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(refreshed["item_count"], 4);

        let (status, refresh_all) =
            send_json(&app, "POST", "/api/v1/refresh-all", Some(&auth), None).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(refresh_all["total"], 1);

        // 5. Buffered pagination & live_more lazy page
        let (status, page1) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{board_id}/items?page=1&per_page=2"),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(page1["items"].as_array().unwrap().len(), 2);
        assert_eq!(page1["items"][0]["external_id"], "201");
        assert_eq!(page1["has_more_buffered"], true);
        assert_eq!(page1["is_live_page"], false);

        let (status, live_page) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{board_id}/items?live_more=true&live_offset=2&per_page=2"),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(live_page["is_live_page"], true);
        assert_eq!(live_page["items"][0]["external_id"], "203");
        assert_eq!(live_page["items"][1]["external_id"], "204");

        // 6. On-demand Reader view (marks seen, returns HTML, does NOT insert into entries)
        let (status, reader) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{board_id}/items/201/reader-view"),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert!(reader["content_html"].as_str().unwrap().contains("Alpha full body"));
        assert_eq!(reader["view"]["item"]["is_seen"], true);
        assert!(db.items().list(None, None, None).await.unwrap().is_empty());

        // 7. Seen, Dismiss (empty body & JSON backfill), Undismiss
        let (status, seen) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/items/202/seen"),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert!(seen["seen_at"].is_string());

        let (status, dismissed_empty) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/items/202/dismiss-view"),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(dismissed_empty["outcome"]["external_id"], "202");

        let (status, dismissed_backfill) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/items/201/dismiss-view"),
            Some(&auth),
            Some(json!({ "backfill_offset": 1 })),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(dismissed_backfill["outcome"]["replacement_item"]["external_id"], "204");

        let (status, undismissed) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/items/201/undismiss-view"),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert!(undismissed["state"]["dismissed_at"].is_null());

        // 8. Promote across queue / star / finish (dedups on same canonical entry)
        let (status, p_queue) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/items/201/promote-view"),
            Some(&auth),
            Some(json!({ "action": "queue" })),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        let entry_id = p_queue["result"]["entry_id"].as_str().unwrap().to_owned();
        assert_eq!(p_queue["result"]["board_item"]["in_want_to_read"], true);
        assert_eq!(p_queue["result"]["item"]["discussions"][0]["external_id"], "201");

        let (status, p_star) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/items/201/promote-view"),
            Some(&auth),
            Some(json!({ "action": "star" })),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(p_star["result"]["entry_id"], entry_id);
        assert_eq!(p_star["result"]["board_item"]["is_favorite"], true);

        let (status, p_finish) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{board_id}/items/201/promote-view"),
            Some(&auth),
            Some(json!({ "action": "finish" })),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(p_finish["result"]["board_item"]["is_finished"], true);

        // Verify GET /api/v1/items/{entry_id} exposes discussions and Feed Inbox excludes promoted item.
        let (status, item_resp) =
            send_json(&app, "GET", &format!("/api/v1/items/{entry_id}"), Some(&auth), None).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(item_resp["discussions"][0]["source"], "hacker_news");
        assert_eq!(item_resp["inbox_state"], "none");

        let (status, inbox_resp) =
            send_json(&app, "GET", "/api/v1/items/inbox?inbox_only=true", Some(&auth), None).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(inbox_resp["items"].as_array().unwrap().len(), 0);

        // 9. Delete board -> 204, subsequent board list is empty and items -> 404
        let (status, _) =
            send_json(&app, "DELETE", &format!("/api/v1/boards/{board_id}"), Some(&auth), None)
                .await;
        assert_eq!(status, StatusCode::NO_CONTENT);

        let (status, _) =
            send_json(&app, "GET", &format!("/api/v1/boards/{board_id}/items"), Some(&auth), None)
                .await;
        assert_eq!(status, StatusCode::NOT_FOUND);
    }

    #[tokio::test]
    async fn test_regular_reader_exposes_live_hn_comments_for_feed_entry() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "boards-reader-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, MockBoardApiFetcher);

        let feed_url = Url::parse("https://notes.example.com/rss.xml").unwrap();
        let feed = db
            .feeds()
            .create(crate::db::FeedType::Rss, &feed_url, Some("Notes Blog"), None)
            .await
            .unwrap();
        let article_url =
            Url::parse("https://www.notes.example.com/essay/?utm_source=rss").unwrap();
        let feed_item = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: Some(&feed.id),
                title: "Essay on Systems",
                url: &article_url,
                author: Some("Bob"),
                published_at: None,
                summary: Some("An essay"),
                content_type: crate::db::ContentType::Article,
            })
            .await
            .unwrap();

        let spec = roche_core::boards::BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, None, None, 30).await.unwrap();
        db.boards()
            .record_poll_batch(
                &board.id,
                &crate::db::BoardPollBatch {
                    items: vec![crate::db::BoardPollCandidate {
                        external_id: "424242".to_owned(),
                        rank: 1,
                        title: "Essay on Systems".to_owned(),
                        url: "https://notes.example.com/essay".to_owned(),
                        discussion_url: Some(
                            "https://news.ycombinator.com/item?id=424242".to_owned(),
                        ),
                        author: Some("bob".to_owned()),
                        domain: Some("notes.example.com".to_owned()),
                        published_at: None,
                        score: Some(250),
                        comment_count: Some(87),
                        summary: None,
                        self_text_html: None,
                        metadata_json: "{}".to_owned(),
                    }],
                },
            )
            .await
            .unwrap();

        // Regular reader endpoint for the pure RSS feed entry surfaces live HN comments!
        let (status, reader_json) = send_json(
            &app,
            "GET",
            &format!("/api/v1/items/{}/reader", feed_item.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        let discussions = reader_json["discussions"].as_array().unwrap();
        assert_eq!(discussions.len(), 1);
        assert_eq!(discussions[0]["label"], "Hacker News (87 comments)");
        assert_eq!(discussions[0]["url"], "https://news.ycombinator.com/item?id=424242");

        // Board items endpoint returns feed badge fields for the matching board story.
        let (status, board_items_json) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        let first = &board_items_json["items"][0];
        assert_eq!(first["linked_entry_id"], feed_item.id);
        assert_eq!(first["linked_feed_id"], feed.id);
        assert_eq!(first["linked_feed_title"], "Notes Blog");
    }

    #[tokio::test]
    async fn boards_endpoints_preserve_raw_board_title_with_plain_sidecars() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "boards-sidecar-test", 32).await.expect("create token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, MockBoardApiFetcher);

        let raw_title = "HN $O(n)$ &amp; Rust";
        let spec = roche_core::boards::BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, Some(raw_title), None, 30).await.expect("create");

        let (list_status, list_json) =
            send_json(&app, "GET", "/api/v1/boards", Some(&auth), None).await;
        assert_eq!(list_status, StatusCode::OK);
        assert_eq!(list_json["boards"][0]["title"], raw_title);
        assert_eq!(list_json["title_plain"][&board.id], "HN O(n) & Rust");

        let (items_status, items_json) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(items_status, StatusCode::OK);
        assert_eq!(items_json["board"]["title"], raw_title);
        assert_eq!(items_json["board_title_plain"], "HN O(n) & Rust");
    }

    fn sample_board_candidate(
        external_id: &str,
        rank: i64,
        title: &str,
        url: &str,
        author: &str,
    ) -> crate::db::BoardPollCandidate {
        crate::db::BoardPollCandidate {
            external_id: external_id.to_owned(),
            rank,
            title: title.to_owned(),
            url: url.to_owned(),
            discussion_url: Some(format!("https://news.ycombinator.com/item?id={external_id}")),
            author: Some(author.to_owned()),
            domain: Some("example.com".to_owned()),
            published_at: None,
            score: Some(120),
            comment_count: Some(45),
            summary: None,
            self_text_html: None,
            metadata_json: "{}".to_owned(),
        }
    }

    #[tokio::test]
    async fn boards_items_populates_sanitized_title_html_at_api_boundary() {
        let db = Db::connect("sqlite::memory:").await.expect("connect sqlite");
        let token =
            create_device_token(db.auth(), "boards-title-html-test", 32).await.expect("token");
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, MockBoardApiFetcher);

        let spec = roche_core::boards::BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, Some("HN Top"), None, 30).await.expect("create");
        let raw_title = r#"Review in <i class="j">Nature</i> of $x^2$ and Vec<T>"#;
        let expected_title_html = "Review in <i>Nature</i> of <math><msup><mi>x</mi><mn>2</mn></msup></math> and Vec&lt;T&gt;";
        db.boards()
            .record_poll_batch(
                &board.id,
                &crate::db::BoardPollBatch {
                    items: vec![
                        sample_board_candidate(
                            "99001",
                            1,
                            raw_title,
                            "https://example.com/alpha",
                            "<i>alice</i>",
                        ),
                        sample_board_candidate(
                            "99002",
                            2,
                            raw_title,
                            "https://nature.example.com/99002",
                            "<i>bob</i>",
                        ),
                    ],
                },
            )
            .await
            .expect("record batch");

        let (status, items_json) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        let item = &items_json["items"][0];
        assert_eq!(item["title"], raw_title);
        assert_eq!(item["title_html"], expected_title_html);
        assert_eq!(item["author"], "alice");

        let (reader_status, reader_json) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items/99001/reader-view", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(reader_status, StatusCode::OK);
        assert_eq!(reader_json["title_html"], expected_title_html);
        assert_eq!(reader_json["view"]["item"]["title_html"], expected_title_html);
        assert_eq!(reader_json["view"]["item"]["author"], "alice");

        let (promote_status, promote_json) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{}/items/99001/promote-view", board.id),
            Some(&auth),
            Some(json!({ "action": "queue" })),
        )
        .await;
        assert_eq!(promote_status, StatusCode::OK);
        assert_eq!(promote_json["result"]["board_item"]["title_html"], expected_title_html);
        assert_eq!(promote_json["result"]["board_item"]["author"], "alice");

        let (dismiss_status, dismiss_json) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{}/items/99001/dismiss-view", board.id),
            Some(&auth),
            Some(json!({ "backfill_offset": 0 })),
        )
        .await;
        assert_eq!(dismiss_status, StatusCode::OK);
        assert_eq!(dismiss_json["outcome"]["replacement_item"]["external_id"], "99002");
        assert_eq!(dismiss_json["outcome"]["replacement_item"]["title_html"], expected_title_html);
        assert_eq!(dismiss_json["outcome"]["replacement_item"]["author"], "bob");
    }

    #[tokio::test]
    #[expect(clippy::too_many_lines)]
    async fn boards_tier1_and_tier2_thumbnails_flow_across_items_reader_dismiss_and_promote() {
        #[derive(Clone)]
        struct ThumbnailFlowFetcher;

        impl FeedFetcher for ThumbnailFlowFetcher {
            fn fetch_feed(
                &self,
                _url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
                std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed")))
            }

            fn fetch_html(
                &self,
                url: &Url,
            ) -> impl std::future::Future<Output = anyhow::Result<Option<String>>> + Send
            {
                let res = match url.as_str() {
                    "https://reader-warm.example.com/article" => Ok(Some(
                        concat!(
                            "<html><head><title>Warm Story</title>",
                            r#"<meta property="og:image" content="https://cdn.example.com/reader-warm.jpg">"#,
                            "</head><body><article><p>Substantial article body for reader extraction.</p></article></body></html>",
                        )
                        .to_owned(),
                    )),
                    "https://preview-only.example.com/blocked" => Err(
                        crate::content::HttpFetchError::BotChallenge {
                            status: reqwest::StatusCode::FORBIDDEN,
                            provider: Some("Cloudflare".to_owned()),
                        }
                        .into(),
                    ),
                    _ => Ok(None),
                };
                std::future::ready(res)
            }

            fn fetch_html_head_prefix(
                &self,
                url: &Url,
                _max_bytes: usize,
            ) -> impl std::future::Future<
                Output = anyhow::Result<Option<crate::content::HtmlHeadPrefix>>,
            > + Send {
                let mk = |html: &str| crate::content::HtmlHeadPrefix {
                    html: html.to_owned(),
                    final_url: url.clone(),
                };
                let res = match url.as_str() {
                    "https://preview-only.example.com/blocked" => Ok(Some(mk(
                        r#"<html><head><meta property="og:image" content="http://cdn.example.com/p.jpg"><meta property="og:image:secure_url" content="https://cdn.example.com/p.jpg"></head></html>"#,
                    ))),
                    "https://backfill.example.com/next" => Ok(Some(mk(
                        r#"<html><head><meta name="twitter:image:src" content="https://cdn.example.com/backfill.webp"></head></html>"#,
                    ))),
                    _ => Ok(None),
                };
                std::future::ready(res)
            }
        }

        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "boards-thumbs-test", 32).await.unwrap();
        let auth = format!("Bearer {token}");
        let app = ApiRoutes::router_with_fetcher(&db, ThumbnailFlowFetcher);

        // Seed two permanent library entries: one with a valid thumbnail, one with an unsafe private thumbnail
        let linked_good = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Linked Good Story",
                url: &Url::parse("https://linked.example.com/good").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: crate::db::ContentType::Article,
            })
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET thumbnail_url = ? WHERE id = ?")
            .bind("https://cdn.example.com/linked-good.jpg")
            .bind(&linked_good.id)
            .execute(db.pool())
            .await
            .unwrap();

        let linked_bad = db
            .items()
            .create(&crate::db::NewItem {
                feed_id: None,
                title: "Linked Unsafe Story",
                url: &Url::parse("https://linked.example.com/bad").unwrap(),
                author: None,
                published_at: None,
                summary: None,
                content_type: crate::db::ContentType::Article,
            })
            .await
            .unwrap();
        sqlx::query("UPDATE entries SET thumbnail_url = ? WHERE id = ?")
            .bind("http://127.0.0.1/internal.png")
            .bind(&linked_bad.id)
            .execute(db.pool())
            .await
            .unwrap();

        let spec = roche_core::boards::BoardSourceSpec::for_hacker_news(HackerNewsSection::Top);
        let board = db.boards().create(&spec, Some("HN Thumbs"), None, 30).await.unwrap();
        db.boards()
            .record_poll_batch(
                &board.id,
                &crate::db::BoardPollBatch {
                    items: vec![
                        sample_board_candidate(
                            "7001",
                            1,
                            "Linked Good Story",
                            "https://linked.example.com/good",
                            "alice",
                        ),
                        sample_board_candidate(
                            "7002",
                            2,
                            "Linked Unsafe Story",
                            "https://linked.example.com/bad",
                            "bob",
                        ),
                        sample_board_candidate(
                            "7003",
                            3,
                            "YouTube Talk",
                            "https://youtu.be/dQw4w9WgXcQ?t=12",
                            "carol",
                        ),
                        sample_board_candidate(
                            "7004",
                            4,
                            "Preview Only Story",
                            "https://preview-only.example.com/blocked",
                            "dave",
                        ),
                        sample_board_candidate(
                            "7005",
                            5,
                            "Reader Warm Story",
                            "https://reader-warm.example.com/article",
                            "erin",
                        ),
                        sample_board_candidate(
                            "7006",
                            6,
                            "Backfill Story",
                            "https://backfill.example.com/next",
                            "frank",
                        ),
                    ],
                },
            )
            .await
            .unwrap();

        // 1. Tier 1: initial board items list gets linked_good thumbnail, drops unsafe private
        //    thumbnail, and computes deterministic YouTube thumbnail with zero extra fetches.
        let (status, initial) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items?per_page=5", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        let items = initial["items"].as_array().unwrap();
        assert_eq!(items[0]["thumbnail_url"], "https://cdn.example.com/linked-good.jpg");
        assert!(items[1]["thumbnail_url"].is_null());
        assert_eq!(items[2]["thumbnail_url"], "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg");
        assert!(items[3]["thumbnail_url"].is_null());
        assert!(items[4]["thumbnail_url"].is_null());

        // 2. YouTube board item open_reader fallback still exposes deterministic thumbnail_url
        let (yt_reader_status, yt_reader) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items/7003/reader-view", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(yt_reader_status, StatusCode::OK);
        assert_eq!(yt_reader["view"]["fallback_reason"], "video");
        assert_eq!(
            yt_reader["view"]["thumbnail_url"],
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"
        );
        assert_eq!(
            yt_reader["view"]["item"]["thumbnail_url"],
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"
        );

        // 3. Tier 2: POST /api/v1/boards/previews resolves preview-only & backfill stories
        let (prev_status, prev_json) = send_json(
            &app,
            "POST",
            "/api/v1/boards/previews",
            Some(&auth),
            Some(json!({
                "urls": [
                    "https://preview-only.example.com/blocked",
                    "https://backfill.example.com/next"
                ]
            })),
        )
        .await;
        assert_eq!(prev_status, StatusCode::OK);
        assert_eq!(
            prev_json["previews"]["https://preview-only.example.com/blocked"],
            "https://cdn.example.com/p.jpg"
        );
        assert_eq!(
            prev_json["previews"]["https://backfill.example.com/next"],
            "https://cdn.example.com/backfill.webp"
        );

        // 4. Subsequent board list reads Tier 2 cache read-only, and reader fallback keeps cached thumb
        let (_, after_prev) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items?per_page=5", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(after_prev["items"][3]["thumbnail_url"], "https://cdn.example.com/p.jpg");

        let (blocked_reader_status, blocked_reader) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items/7004/reader-view", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(blocked_reader_status, StatusCode::OK);
        assert_eq!(blocked_reader["view"]["fallback_reason"], "bot_challenge");
        assert_eq!(blocked_reader["view"]["thumbnail_url"], "https://cdn.example.com/p.jpg");

        // 5. Opening full reader for 7005 warms caches so board items immediately show its thumbnail
        let (warm_status, warm_reader) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items/7005/reader-view", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(warm_status, StatusCode::OK);
        assert_eq!(warm_reader["view"]["thumbnail_url"], "https://cdn.example.com/reader-warm.jpg");

        let (_, after_warm) = send_json(
            &app,
            "GET",
            &format!("/api/v1/boards/{}/items?per_page=5", board.id),
            Some(&auth),
            None,
        )
        .await;
        assert_eq!(
            after_warm["items"][4]["thumbnail_url"],
            "https://cdn.example.com/reader-warm.jpg"
        );

        // 6. Promoting 7004 (never successfully extracted in reader, only in Tier 2 cache) inherits
        //    the cached preview thumbnail into the new permanent entry immediately!
        let (prom_status, prom_json) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{}/items/7004/promote-view", board.id),
            Some(&auth),
            Some(json!({ "action": "queue" })),
        )
        .await;
        assert_eq!(prom_status, StatusCode::OK);
        assert_eq!(prom_json["result"]["item"]["thumbnail_url"], "https://cdn.example.com/p.jpg");
        assert_eq!(
            prom_json["result"]["board_item"]["thumbnail_url"],
            "https://cdn.example.com/p.jpg"
        );

        // 7. Dismissing 7001 with backfill preserves Tier 2 cached thumbnail on replacement item 7006
        let (dismiss_status, dismiss_json) = send_json(
            &app,
            "POST",
            &format!("/api/v1/boards/{}/items/7001/dismiss-view", board.id),
            Some(&auth),
            Some(json!({ "backfill_offset": 4 })),
        )
        .await;
        assert_eq!(dismiss_status, StatusCode::OK);
        assert_eq!(dismiss_json["outcome"]["replacement_item"]["external_id"], "7006");
        assert_eq!(
            dismiss_json["outcome"]["replacement_item"]["thumbnail_url"],
            "https://cdn.example.com/backfill.webp"
        );
    }
}
