use std::sync::Arc;

use axum::{Json, extract::State};
use serde::Deserialize;

use super::error::{ApiError, ProblemJson};
use crate::service::{BoardPreviewsResponse, RocheService};

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct BoardPreviewsRequest {
    urls: Vec<String>,
}

pub(super) async fn boards_previews_post(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<BoardPreviewsRequest>,
) -> Result<Json<BoardPreviewsResponse>, ApiError> {
    let response = service.link_previews().resolve_batch(&req.urls).await?;
    Ok(Json(response))
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use axum::{
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use tower::ServiceExt as _;
    use url::Url;

    use crate::{
        api::{
            ApiRoutes,
            http_auth::{CSRF_HEADER_NAME, SESSION_COOKIE_NAME},
        },
        db::Db,
        ingest::FeedFetcher,
        service::{MAX_BOARD_PREVIEW_BATCH_URLS, create_device_token},
        util::{clock::now_utc, hash::sha256_hex},
    };

    struct StaticPreviewFetcher;

    impl FeedFetcher for StaticPreviewFetcher {
        fn fetch_feed(
            &self,
            _url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            std::future::ready(Err(anyhow::anyhow!("unexpected fetch_feed")))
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
                "https://blog.example.com/story" => Ok(Some(mk(
                    r#"<html><head><meta property="og:image" content="https://cdn.example.com/story.webp"></head></html>"#,
                ))),
                "https://blog.example.com/empty" => {
                    Ok(Some(mk("<html><head><title>Plain</title></head></html>")))
                }
                _ => Err(crate::content::HttpFetchError::HttpStatus {
                    status: reqwest::StatusCode::SERVICE_UNAVAILABLE,
                }
                .into()),
            };
            std::future::ready(res)
        }
    }

    #[tokio::test]
    async fn boards_previews_route_requires_auth_and_resolves_thumbnails() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "previews-api-test", 32).await.unwrap();
        let app = ApiRoutes::router_with_fetcher(&db, StaticPreviewFetcher);

        let body = serde_json::json!({
            "urls": [
                "https://blog.example.com/story",
                "https://blog.example.com/empty",
                "https://youtu.be/dQw4w9WgXcQ",
                "http://127.0.0.1/private",
                "https://blog.example.com/flaky"
            ]
        })
        .to_string();

        let unauth_req = Request::builder()
            .method("POST")
            .uri("/api/v1/boards/previews")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(body.clone()))
            .unwrap();
        let unauth_resp = app.clone().oneshot(unauth_req).await.unwrap();
        assert_eq!(unauth_resp.status(), StatusCode::UNAUTHORIZED);

        let auth_req = Request::builder()
            .method("POST")
            .uri("/api/v1/boards/previews")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(body))
            .unwrap();
        let auth_resp = app.oneshot(auth_req).await.unwrap();
        assert_eq!(auth_resp.status(), StatusCode::OK);
        let bytes = to_bytes(auth_resp.into_body(), 64 * 1024).await.unwrap();
        let payload: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(
            payload["previews"]["https://blog.example.com/story"],
            "https://cdn.example.com/story.webp"
        );
        assert_eq!(payload["previews"]["https://blog.example.com/empty"], serde_json::Value::Null);
        assert_eq!(
            payload["previews"]["https://youtu.be/dQw4w9WgXcQ"],
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"
        );
        assert_eq!(payload["previews"]["http://127.0.0.1/private"], serde_json::Value::Null);
        assert_eq!(payload["failed_urls"], serde_json::json!(["https://blog.example.com/flaky"]));
    }

    #[tokio::test]
    async fn boards_previews_route_validates_limits_and_body_size() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "previews-api-test", 32).await.unwrap();
        let app = ApiRoutes::router_with_fetcher(&db, StaticPreviewFetcher);

        // Empty urls array succeeds cleanly.
        let empty_req = Request::builder()
            .method("POST")
            .uri("/api/v1/boards/previews")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(r#"{"urls":[]}"#))
            .unwrap();
        let empty_resp = app.clone().oneshot(empty_req).await.unwrap();
        assert_eq!(empty_resp.status(), StatusCode::OK);
        let empty_bytes = to_bytes(empty_resp.into_body(), 64 * 1024).await.unwrap();
        let empty_json: serde_json::Value = serde_json::from_slice(&empty_bytes).unwrap();
        assert_eq!(empty_json, serde_json::json!({ "previews": {}, "failed_urls": [] }));

        // >30 URLs rejected with 400 Bad Request.
        let too_many_urls: Vec<String> = (0..=MAX_BOARD_PREVIEW_BATCH_URLS)
            .map(|i| format!("https://example.com/{i}"))
            .collect();
        let too_many_req = Request::builder()
            .method("POST")
            .uri("/api/v1/boards/previews")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(serde_json::json!({ "urls": too_many_urls }).to_string()))
            .unwrap();
        let too_many_resp = app.clone().oneshot(too_many_req).await.unwrap();
        assert_eq!(too_many_resp.status(), StatusCode::BAD_REQUEST);

        // Missing field / malformed JSON rejected with 400 Bad Request.
        let bad_json_req = Request::builder()
            .method("POST")
            .uri("/api/v1/boards/previews")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(r#"{"wrong":[]}"#))
            .unwrap();
        let bad_json_resp = app.clone().oneshot(bad_json_req).await.unwrap();
        assert_eq!(bad_json_resp.status(), StatusCode::BAD_REQUEST);

        // Oversized request body (> 64 KiB standard JSON limit) rejected with 413.
        let huge_padding = "a".repeat(70 * 1024);
        let oversized_req = Request::builder()
            .method("POST")
            .uri("/api/v1/boards/previews")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(format!(r#"{{"urls":["https://example.com/{huge_padding}"]}}"#)))
            .unwrap();
        let oversized_resp = app.oneshot(oversized_req).await.unwrap();
        assert_eq!(oversized_resp.status(), StatusCode::PAYLOAD_TOO_LARGE);
    }

    #[tokio::test]
    async fn boards_previews_route_enforces_csrf_for_cookie_auth() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let app = ApiRoutes::router_with_fetcher(&db, StaticPreviewFetcher);

        // Browser cookie auth enforces X-Roche-Csrf header.
        let raw_session = "test-previews-web-session-token-123456";
        let expires_at = now_utc().saturating_add(roche_core::time::duration_days(7));
        db.auth()
            .create_web_session("sess-previews-1", "test", &sha256_hex(raw_session), expires_at)
            .await
            .unwrap();

        let no_csrf_req = Request::builder()
            .method("POST")
            .uri("/api/v1/boards/previews")
            .header(header::COOKIE, format!("{SESSION_COOKIE_NAME}={raw_session}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(r#"{"urls":["https://blog.example.com/story"]}"#))
            .unwrap();
        let no_csrf_resp = app.clone().oneshot(no_csrf_req).await.unwrap();
        assert_eq!(no_csrf_resp.status(), StatusCode::FORBIDDEN);

        let session_req = Request::builder()
            .method("GET")
            .uri("/api/v1/auth/session")
            .header(header::COOKIE, format!("{SESSION_COOKIE_NAME}={raw_session}"))
            .body(Body::empty())
            .unwrap();
        let session_resp = app.clone().oneshot(session_req).await.unwrap();
        assert_eq!(session_resp.status(), StatusCode::OK);
        let session_bytes = to_bytes(session_resp.into_body(), 64 * 1024).await.unwrap();
        let session_json: serde_json::Value = serde_json::from_slice(&session_bytes).unwrap();
        let csrf = session_json["csrf_token"].as_str().unwrap();

        let with_csrf_req = Request::builder()
            .method("POST")
            .uri("/api/v1/boards/previews")
            .header(header::COOKIE, format!("{SESSION_COOKIE_NAME}={raw_session}"))
            .header(CSRF_HEADER_NAME, csrf)
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(r#"{"urls":["https://blog.example.com/story"]}"#))
            .unwrap();
        let with_csrf_resp = app.oneshot(with_csrf_req).await.unwrap();
        assert_eq!(with_csrf_resp.status(), StatusCode::OK);
        let csrf_bytes = to_bytes(with_csrf_resp.into_body(), 64 * 1024).await.unwrap();
        let csrf_json: serde_json::Value = serde_json::from_slice(&csrf_bytes).unwrap();
        assert_eq!(
            csrf_json["previews"]["https://blog.example.com/story"],
            "https://cdn.example.com/story.webp"
        );
    }
}
