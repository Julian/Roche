use std::sync::Arc;

use axum::{Json, extract::State};
use serde::Deserialize;

use super::error::{ApiError, ProblemJson};
use crate::service::{DeArrowBrandingResponse, RocheService};

#[derive(Debug, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct DeArrowBrandingRequest {
    video_ids: Vec<String>,
}

pub(super) async fn dearrow_branding_post(
    State(service): State<Arc<RocheService>>,
    ProblemJson(req): ProblemJson<DeArrowBrandingRequest>,
) -> Result<Json<DeArrowBrandingResponse>, ApiError> {
    let response = service.dearrow().lookup_branding(&req.video_ids).await?;
    Ok(Json(response))
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use axum::{
        body::{Body, to_bytes},
        http::{Request, StatusCode, header},
    };
    use roche_core::dearrow::{MAX_DEARROW_BATCH_VIDEO_IDS, dearrow_hash_prefix};
    use tower::ServiceExt as _;
    use url::Url;

    use crate::{
        api::{
            ApiRoutes,
            http_auth::{CSRF_HEADER_NAME, SESSION_COOKIE_NAME},
        },
        db::Db,
        ingest::FeedFetcher,
        service::create_device_token,
        util::{clock::now_utc, hash::sha256_hex},
    };

    struct StaticDeArrowFetcher {
        expected_prefix: String,
        body: String,
    }

    impl FeedFetcher for StaticDeArrowFetcher {
        fn fetch_feed(
            &self,
            url: &Url,
        ) -> impl std::future::Future<Output = anyhow::Result<String>> + Send {
            let res = if url.path().ends_with(&format!("/{}", self.expected_prefix)) {
                Ok(self.body.clone())
            } else {
                Err(crate::content::HttpFetchError::HttpStatus {
                    status: reqwest::StatusCode::NOT_FOUND,
                }
                .into())
            };
            std::future::ready(res)
        }
    }

    #[tokio::test]
    async fn dearrow_branding_route_requires_auth_and_returns_parsed_entries() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "dearrow-api-test", 32).await.unwrap();
        let vid = "dQw4w9WgXcQ";
        let prefix = dearrow_hash_prefix(vid).unwrap();
        let app = ApiRoutes::router_with_fetcher(
            &db,
            StaticDeArrowFetcher {
                expected_prefix: prefix,
                body: format!(
                    r#"{{"{vid}": {{"titles": [{{"title": "Clean API Title", "original": false, "votes": 4, "locked": false}}], "thumbnails": [{{"timestamp": 18.25, "original": false, "votes": 5, "locked": false}}]}}}}"#
                ),
            },
        );

        let unauth_request = Request::builder()
            .method("POST")
            .uri("/api/v1/dearrow/branding")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(format!(r#"{{"video_ids":["{vid}"]}}"#)))
            .unwrap();
        let unauth_response = app.clone().oneshot(unauth_request).await.unwrap();
        assert_eq!(unauth_response.status(), StatusCode::UNAUTHORIZED);

        let auth_request = Request::builder()
            .method("POST")
            .uri("/api/v1/dearrow/branding")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(format!(r#"{{"video_ids":["{vid}"]}}"#)))
            .unwrap();
        let auth_response = app.oneshot(auth_request).await.unwrap();
        assert_eq!(auth_response.status(), StatusCode::OK);
        let bytes = to_bytes(auth_response.into_body(), 64 * 1024).await.unwrap();
        let payload: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(payload["entries"][vid]["title"], "Clean API Title");
        assert_eq!(
            payload["entries"][vid]["thumbnail_url"],
            "https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=18.25"
        );
        assert_eq!(payload["failed_ids"], serde_json::json!([]));
    }

    #[tokio::test]
    async fn dearrow_branding_route_validates_payload_limits_and_csrf_cookie_auth() {
        let db = Db::connect("sqlite::memory:").await.unwrap();
        let token = create_device_token(db.auth(), "dearrow-api-test", 32).await.unwrap();
        let vid = "dQw4w9WgXcQ";
        let prefix = dearrow_hash_prefix(vid).unwrap();
        let app = ApiRoutes::router_with_fetcher(
            &db,
            StaticDeArrowFetcher {
                expected_prefix: prefix,
                body: format!(
                    r#"{{"{vid}": {{"titles": [{{"title": "CSRF Verified Title", "original": false, "votes": 2, "locked": false}}], "thumbnails": []}}}}"#
                ),
            },
        );

        // Empty video_ids array succeeds cleanly.
        let empty_req = Request::builder()
            .method("POST")
            .uri("/api/v1/dearrow/branding")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(r#"{"video_ids":[]}"#))
            .unwrap();
        let empty_resp = app.clone().oneshot(empty_req).await.unwrap();
        assert_eq!(empty_resp.status(), StatusCode::OK);
        let empty_bytes = to_bytes(empty_resp.into_body(), 64 * 1024).await.unwrap();
        let empty_json: serde_json::Value = serde_json::from_slice(&empty_bytes).unwrap();
        assert_eq!(empty_json, serde_json::json!({ "entries": {}, "failed_ids": [] }));

        // >100 video IDs rejected with 400 Bad Request.
        let too_many_ids: Vec<String> =
            (0..=MAX_DEARROW_BATCH_VIDEO_IDS).map(|i| format!("vid{i:08}")).collect();
        let too_many_req = Request::builder()
            .method("POST")
            .uri("/api/v1/dearrow/branding")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(serde_json::json!({ "video_ids": too_many_ids }).to_string()))
            .unwrap();
        let too_many_resp = app.clone().oneshot(too_many_req).await.unwrap();
        assert_eq!(too_many_resp.status(), StatusCode::BAD_REQUEST);

        // Missing field / malformed JSON rejected with 400 Bad Request.
        let bad_json_req = Request::builder()
            .method("POST")
            .uri("/api/v1/dearrow/branding")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(r#"{"wrong_field":[]}"#))
            .unwrap();
        let bad_json_resp = app.clone().oneshot(bad_json_req).await.unwrap();
        assert_eq!(bad_json_resp.status(), StatusCode::BAD_REQUEST);

        // Oversized request body (> 64 KiB standard JSON limit) rejected with 413.
        let huge_padding = "a".repeat(70 * 1024);
        let oversized_req = Request::builder()
            .method("POST")
            .uri("/api/v1/dearrow/branding")
            .header(header::AUTHORIZATION, format!("Bearer {token}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(format!(r#"{{"video_ids":["{huge_padding}"]}}"#)))
            .unwrap();
        let oversized_resp = app.clone().oneshot(oversized_req).await.unwrap();
        assert_eq!(oversized_resp.status(), StatusCode::PAYLOAD_TOO_LARGE);

        // Browser cookie auth enforces X-Roche-Csrf header.
        let raw_session = "test-dearrow-web-session-token-123456";
        let expires_at = now_utc().saturating_add(roche_core::time::duration_days(7));
        db.auth()
            .create_web_session("sess-dearrow-1", "test", &sha256_hex(raw_session), expires_at)
            .await
            .unwrap();

        let no_csrf_req = Request::builder()
            .method("POST")
            .uri("/api/v1/dearrow/branding")
            .header(header::COOKIE, format!("{SESSION_COOKIE_NAME}={raw_session}"))
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(format!(r#"{{"video_ids":["{vid}"]}}"#)))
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
            .uri("/api/v1/dearrow/branding")
            .header(header::COOKIE, format!("{SESSION_COOKIE_NAME}={raw_session}"))
            .header(CSRF_HEADER_NAME, csrf)
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(format!(r#"{{"video_ids":["{vid}"]}}"#)))
            .unwrap();
        let with_csrf_resp = app.oneshot(with_csrf_req).await.unwrap();
        assert_eq!(with_csrf_resp.status(), StatusCode::OK);
        let csrf_bytes = to_bytes(with_csrf_resp.into_body(), 64 * 1024).await.unwrap();
        let csrf_json: serde_json::Value = serde_json::from_slice(&csrf_bytes).unwrap();
        assert_eq!(csrf_json["entries"][vid]["title"], "CSRF Verified Title");
    }
}
