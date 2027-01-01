mod audio_queue;
mod auth;
mod boards;
mod catalog;
mod dearrow;
mod documents;
#[cfg(test)]
pub use documents::test_zip;
mod error;
mod feeds;
#[cfg(test)]
mod found_in_tests;
pub mod http_auth;
mod http_media;
mod items;
mod media;
mod previews;
mod rebroadcast;
mod simulcast;
mod sync;
mod tags;
#[cfg(test)]
mod tests;
#[cfg(test)]
mod ts_bindings;
mod tv;
pub mod views;

use std::{sync::Arc, time::Duration};

use axum::{
    Extension, Json, Router,
    extract::{DefaultBodyLimit, Request, State},
    http::{HeaderMap, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{delete, get, patch, post, put},
};
use axum_extra::{TypedHeader, typed_header::TypedHeaderRejection};
use headers::{Authorization, authorization::Bearer};
use serde::Deserialize;
use tokio::sync::Semaphore;
use tower_http::{
    compression::{
        CompressionLayer,
        predicate::{DefaultPredicate, NotForContentType, Predicate},
    },
    trace::TraceLayer,
};

use self::error::{ApiError, RouteBodyLimit};
#[cfg(test)]
use crate::ingest::FeedFetcher;
use crate::service::RocheService;

const API_PAIR_BODY_LIMIT: usize = 16 * 1024;
const API_STANDARD_BODY_LIMIT: usize = 64 * 1024;
const API_REPAIR_BODY_LIMIT: usize = 256 * 1024;
const API_BATCH_BODY_LIMIT: usize = 512 * 1024;
const API_OPML_BODY_LIMIT: usize = 16 * 1024 * 1024;
const API_LARGE_BODY_LIMIT: usize = 64 * 1024 * 1024;
const API_DOCUMENT_UPLOAD_BODY_LIMIT: usize = roche_core::epub::MAX_EPUB_ARCHIVE_BYTES;
const API_ANTENNAPOD_BODY_LIMIT: usize = 512 * 1024 * 1024;
const MAX_CONCURRENT_REQUESTS: usize = 256;
const STANDARD_REQUEST_TIMEOUT: Duration = Duration::from_secs(60);
const LONG_REQUEST_TIMEOUT: Duration = Duration::from_secs(180);

/// Shared `?background=true` query parameter for async feed and board refresh endpoints.
#[derive(Debug, Default, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
struct BackgroundQuery {
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    background: bool,
}

/// Request extension populated by `ApiRoutes::require_auth` with the authenticated device token ID.
#[derive(Debug, Clone)]
pub struct AuthenticatedDevice {
    pub token_id: String,
}

#[cfg(test)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct AppliedRequestTimeout(Duration);

pub struct ApiRoutes;

impl ApiRoutes {
    fn with_body_limit<S: Clone + Send + Sync + 'static>(
        router: Router<S>,
        max_bytes: usize,
    ) -> Router<S> {
        router
            .layer(DefaultBodyLimit::max(max_bytes))
            .route_layer(Extension(RouteBodyLimit(u64::try_from(max_bytes).unwrap_or(u64::MAX))))
    }

    fn with_request_timeout<S: Clone + Send + Sync + 'static>(
        router: Router<S>,
        timeout: Duration,
    ) -> Router<S> {
        router.route_layer(middleware::from_fn_with_state(timeout, Self::enforce_request_timeout))
    }

    fn with_auth<S: Clone + Send + Sync + 'static>(
        router: Router<S>,
        service: Arc<RocheService>,
    ) -> Router<S> {
        router.route_layer(middleware::from_fn_with_state(service, Self::require_auth))
    }

    #[cfg(test)]
    pub fn router_with_fetcher<F: FeedFetcher>(db: &crate::db::Db, fetcher: F) -> Router {
        let service = RocheService::new(db.clone(), fetcher, crate::config::Config::default());
        Self::router_with_service(service)
    }

    pub fn router_with_service(service: RocheService) -> Router {
        let service = Arc::new(service);

        let long_timeout_protected = Self::with_request_timeout(
            Self::with_auth(Self::long_timeout_routes(), Arc::clone(&service)),
            LONG_REQUEST_TIMEOUT,
        );

        // Media & audio streaming endpoints are timeout-exempt on GET/HEAD.
        let auth_layer = middleware::from_fn_with_state(Arc::clone(&service), Self::require_auth);
        let streaming_protected = Self::with_body_limit(
            Router::new()
                .route(
                    "/api/v1/items/{id}/audio",
                    get(views::item_audio_get).layer(auth_layer.clone()),
                )
                .route("/api/v1/media/{id}", get(media::media_get).layer(auth_layer.clone()))
                .route(
                    "/api/v1/media/{id}/epub-asset/{*path}",
                    get(documents::media_epub_asset_get).layer(auth_layer),
                ),
            API_STANDARD_BODY_LIMIT,
        );

        let batch_routes = Self::with_body_limit(
            Router::new()
                .route("/api/v1/items/dismiss-batch", post(items::items_archive_batch))
                .route("/api/v1/items/restore-batch", post(items::items_restore_batch)),
            API_BATCH_BODY_LIMIT,
        );

        let standard_protected = Self::with_request_timeout(
            Self::with_auth(
                Self::with_body_limit(Self::standard_protected_routes(), API_STANDARD_BODY_LIMIT)
                    .merge(batch_routes),
                Arc::clone(&service),
            ),
            STANDARD_REQUEST_TIMEOUT,
        );

        let protected = Router::new()
            .merge(standard_protected)
            .merge(long_timeout_protected)
            .merge(streaming_protected);

        let public_pair = Self::with_request_timeout(
            Self::with_body_limit(
                Router::new()
                    .route("/auth/pair", post(auth::auth_pair))
                    .route("/api/v1/auth/session", get(auth::auth_session_get))
                    .route("/api/v1/auth/login", post(auth::auth_login_post))
                    .route("/api/v1/auth/login/tailscale", post(auth::auth_login_tailscale_post)),
                API_PAIR_BODY_LIMIT,
            ),
            STANDARD_REQUEST_TIMEOUT,
        );

        let health_and_web = Self::with_request_timeout(
            Router::new()
                .route("/health", get(Self::health))
                .merge(crate::web::router(Arc::clone(&service))),
            STANDARD_REQUEST_TIMEOUT,
        );

        let compression = CompressionLayer::new().compress_when(
            DefaultPredicate::new()
                .and(NotForContentType::new("text/html"))
                .and(NotForContentType::new("video/"))
                .and(NotForContentType::new("audio/"))
                .and(NotForContentType::new("application/pdf"))
                .and(NotForContentType::new("application/epub+zip")),
        );

        let request_permits = Arc::new(Semaphore::new(MAX_CONCURRENT_REQUESTS));

        Router::new()
            .merge(health_and_web)
            .merge(public_pair)
            .merge(protected)
            .fallback(Self::handle_not_found)
            .method_not_allowed_fallback(Self::handle_method_not_allowed)
            .layer(middleware::from_fn_with_state(request_permits, Self::enforce_concurrency_limit))
            .layer(middleware::from_fn(Self::attach_security_headers))
            .layer(TraceLayer::new_for_http())
            .layer(compression)
            .with_state(service)
    }

    fn long_timeout_routes() -> Router<Arc<RocheService>> {
        let opml_routes = Self::with_body_limit(
            Router::new().route("/api/v1/import/opml", post(feeds::import_opml)),
            API_OPML_BODY_LIMIT,
        );

        let large_body_routes = Self::with_body_limit(
            Router::new().route("/api/v1/sync/peer", post(sync::sync_peer)),
            API_LARGE_BODY_LIMIT,
        );

        let document_upload_routes = Self::with_body_limit(
            Router::new().route("/api/v1/documents/upload", post(documents::documents_upload)),
            API_DOCUMENT_UPLOAD_BODY_LIMIT,
        );

        let antennapod_routes = Self::with_body_limit(
            Router::new().route("/api/v1/import/antennapod", post(feeds::import_antennapod)),
            API_ANTENNAPOD_BODY_LIMIT,
        );

        let repair_routes = Self::with_body_limit(
            Router::new().route(
                "/api/v1/sync/collection-memberships/repair",
                post(sync::sync_collection_memberships_repair),
            ),
            API_REPAIR_BODY_LIMIT,
        );

        Self::with_body_limit(
            Router::new()
                // Global & source refreshes
                .route("/api/v1/refresh-all", post(views::refresh_all_sources))
                .route("/api/v1/feeds/{id}/refresh", post(feeds::feeds_refresh))
                .route("/api/v1/feeds/{id}/backfill", post(feeds::feeds_backfill))
                .route("/api/v1/boards/{id}/refresh", post(boards::boards_refresh))
                .route("/api/v1/simulcast/scan", post(simulcast::simulcast_scan_post))
                .route("/api/v1/rebroadcast/scan", post(rebroadcast::rebroadcast_scan_post))
                // Exports & sync snapshots
                .route("/api/v1/export/feeds", get(feeds::export_feeds_opml))
                .route(
                    "/api/v1/sync/collection-memberships",
                    get(sync::sync_collection_memberships),
                )
                // Reader extraction, EPUB rendering & catalog enrichment
                .route("/api/v1/items/{id}/reader", get(views::item_reader_get))
                .route("/api/v1/items/{id}/epub/package", get(documents::item_epub_package_get))
                .route(
                    "/api/v1/items/{id}/epub/chapters/{spine_index}",
                    get(documents::item_epub_chapter_get),
                )
                .route("/api/v1/items/{id}/epub/search", get(documents::item_epub_search_get))
                .route(
                    "/api/v1/items/{id}/fetch-full-content",
                    post(views::item_fetch_full_content_post),
                )
                .route(
                    "/api/v1/boards/{id}/items/{external_id}/reader-view",
                    get(views::board_reader_view_get),
                )
                .route("/api/v1/catalog/entries/{id}/enrich", post(catalog::catalog_entry_enrich))
                .route(
                    "/api/v1/catalog/entries/{id}/refresh-metadata",
                    post(views::entry_refresh_metadata_post),
                ),
            API_STANDARD_BODY_LIMIT,
        )
        .merge(repair_routes)
        .merge(opml_routes)
        .merge(large_body_routes)
        .merge(document_upload_routes)
        .merge(antennapod_routes)
    }

    fn standard_protected_routes() -> Router<Arc<RocheService>> {
        Router::new()
            // Browser Logout
            .route("/api/v1/auth/logout", post(auth::auth_logout_post))
            // Dashboard & Rich Search
            .route("/api/v1/home", get(views::home_get))
            .route("/api/v1/search/rich", get(views::search_rich_get))
            // Feeds
            .route("/api/v1/feeds", get(feeds::feeds_list).post(feeds::feeds_create))
            .route("/api/v1/feeds/{id}", patch(feeds::feeds_update).delete(feeds::feeds_delete))
            .route("/api/v1/feeds/{id}/archive", post(feeds::feeds_archive))
            .route("/api/v1/feeds/{id}/unarchive", post(feeds::feeds_unarchive))
            // Simulcast Feed & Entry Links
            .route(
                "/api/v1/feed-links",
                get(simulcast::feed_links_list)
                    .post(simulcast::feed_links_create)
                    .patch(simulcast::feed_links_update),
            )
            .route(
                "/api/v1/feed-links/{feed_a_id}/{feed_b_id}",
                delete(simulcast::feed_links_delete),
            )
            .route("/api/v1/entries/{id}/links", post(simulcast::entry_links_create))
            .route("/api/v1/entries/{id}/links/{target_id}", delete(simulcast::entry_links_delete))
            .route("/api/v1/entries/{id}/split", post(simulcast::entry_split_post))
            .route(
                "/api/v1/entries/{id}/link-candidates",
                get(simulcast::entry_link_candidates_get),
            )
            // Same-Feed Rebroadcast Edition Links & Standalone Cues
            .route(
                "/api/v1/entries/{id}/rebroadcasts",
                post(rebroadcast::entry_rebroadcasts_create),
            )
            .route(
                "/api/v1/entries/{id}/rebroadcasts/unlink",
                post(rebroadcast::entry_rebroadcasts_unlink_post),
            )
            .route(
                "/api/v1/entries/{id}/rebroadcasts/{target_id}",
                delete(rebroadcast::entry_rebroadcasts_delete),
            )
            .route(
                "/api/v1/entries/{id}/rebroadcast-cue",
                delete(rebroadcast::entry_rebroadcast_cue_delete),
            )
            .route(
                "/api/v1/entries/{id}/rebroadcast-candidates",
                get(rebroadcast::entry_rebroadcast_candidates_get),
            )
            // Items
            .route("/api/v1/items/inbox", get(views::inbox_page_get))
            .route("/api/v1/items/lookup", get(items::items_lookup))
            .route("/api/v1/items/save", post(items::items_save))
            .route("/api/v1/items/{id}", get(items::items_get).patch(items::items_update))
            .route("/api/v1/items/{id}/found-in", post(items::items_attach_found_in))
            .route("/api/v1/items/{id}/undo-queue", post(items::items_undo_queue))
            .route("/api/v1/items/{id}/finish", post(views::item_finish_post))
            .route("/api/v1/items/{id}/unfinish", post(views::item_unfinish_post))
            .route("/api/v1/items/{id}/dismiss", post(items::items_dismiss))
            .route("/api/v1/items/{id}/mark-new", post(items::items_unarchive))
            .route("/api/v1/items/{id}/tags", post(items::items_add_tag))
            .route("/api/v1/items/{id}/tags/{tag_id}", delete(items::items_remove_tag))
            .route("/api/v1/items/{id}/media", get(items::items_media_list))
            // Synced Audio Queue (Up Next)
            .route(
                "/api/v1/audio-queue",
                get(audio_queue::audio_queue_get).delete(audio_queue::audio_queue_clear),
            )
            .route("/api/v1/audio-queue/items", post(audio_queue::audio_queue_add_item))
            .route("/api/v1/audio-queue/order", put(audio_queue::audio_queue_reorder))
            .route(
                "/api/v1/audio-queue/items/{entry_id}",
                delete(audio_queue::audio_queue_remove_item),
            )
            // Tags
            .route("/api/v1/tags", get(tags::tags_list))
            // Sync
            .route("/api/v1/sync/status", get(sync::sync_status))
            // DeArrow YouTube branding proxy/cache
            .route("/api/v1/dearrow/branding", post(dearrow::dearrow_branding_post))
            // SmartTube / TV casting
            .route("/api/v1/tv/devices", get(tv::tv_devices_list))
            .route("/api/v1/tv/devices/pair", post(tv::tv_devices_pair))
            .route("/api/v1/tv/devices/{id}", delete(tv::tv_devices_delete))
            .route("/api/v1/tv/devices/{id}/status", get(tv::tv_devices_status))
            .route("/api/v1/tv/devices/{id}/play", post(tv::tv_devices_play))
            .route("/api/v1/tv/devices/{id}/queue", post(tv::tv_devices_queue))
            .route("/api/v1/tv/devices/{id}/control", post(tv::tv_devices_control))
            .merge(Self::board_routes())
            .merge(Self::catalog_routes())
    }

    fn board_routes() -> Router<Arc<RocheService>> {
        Router::new()
            .route("/api/v1/boards", get(boards::boards_list).post(boards::boards_create))
            .route("/api/v1/boards/previews", post(previews::boards_previews_post))
            .route(
                "/api/v1/boards/{id}",
                patch(boards::boards_update).delete(boards::boards_delete),
            )
            .route("/api/v1/boards/{id}/archive", post(boards::boards_archive))
            .route("/api/v1/boards/{id}/unarchive", post(boards::boards_unarchive))
            .route("/api/v1/boards/{id}/items", get(boards::boards_items))
            .route("/api/v1/boards/{id}/items/{external_id}/seen", post(boards::boards_item_seen))
            .route(
                "/api/v1/boards/{id}/items/{external_id}/dismiss-view",
                post(views::board_dismiss_view_post),
            )
            .route(
                "/api/v1/boards/{id}/items/{external_id}/undismiss-view",
                post(views::board_undismiss_view_post),
            )
            .route(
                "/api/v1/boards/{id}/items/{external_id}/promote-view",
                post(views::board_promote_view_post),
            )
    }

    fn catalog_routes() -> Router<Arc<RocheService>> {
        Router::new()
            .route("/api/v1/catalog/lists", post(catalog::catalog_lists_create))
            .route("/api/v1/catalog/lists/overview", get(views::lists_overview_get))
            .route("/api/v1/catalog/lists/{slug_or_id}/detail", get(views::list_detail_get))
            .route(
                "/api/v1/catalog/lists/{slug_or_id}/entries",
                post(catalog::catalog_list_add_entry),
            )
            .route(
                "/api/v1/catalog/lists/{slug_or_id}/entries/resolve",
                post(views::list_add_resolved_entry),
            )
            .route(
                "/api/v1/catalog/lists/{slug_or_id}/entries/{entry_id}",
                delete(catalog::catalog_list_remove_entry),
            )
            .route("/api/v1/catalog/entries", post(catalog::catalog_entries_upsert))
            .route("/api/v1/catalog/entries/{id}", patch(catalog::catalog_entry_update))
            .route("/api/v1/catalog/entries/{id}/detail", get(views::entry_detail_rich_get))
            .route(
                "/api/v1/catalog/entries/{id}/queue-toggle",
                post(views::entry_queue_toggle_post),
            )
            .route("/api/v1/catalog/entries/{id}/log", post(views::entry_log_post))
            .route("/api/v1/catalog/entries/{id}/merge", post(catalog::catalog_entry_merge))
            .route("/api/v1/catalog/diary/page", get(views::diary_page_get))
            .route(
                "/api/v1/catalog/diary/{id}",
                patch(catalog::catalog_diary_update).delete(catalog::catalog_diary_delete),
            )
            .route("/api/v1/catalog/quick-log", post(views::quick_log_post))
            .route("/api/v1/catalog/queues", get(views::queues_get))
            .route(
                "/api/v1/catalog/want/{queue}/complete/{entry_id}",
                post(views::want_complete_post),
            )
            .route("/api/v1/catalog/want/{queue}/{entry_id}", delete(catalog::catalog_want_remove))
            .route("/api/v1/catalog/rank/{slug_or_id}/session", get(views::rank_session_get))
            .route("/api/v1/catalog/rank/{slug_or_id}/submit", post(views::rank_session_submit))
            .route("/api/v1/catalog/comparisons/{id}/undo", post(views::comparison_undo_post))
            .route(
                "/api/v1/catalog/lists/{slug_or_id}/generator",
                patch(catalog::catalog_list_generator_patch),
            )
            .route(
                "/api/v1/catalog/lists/{slug_or_id}/generator/finish",
                post(catalog::catalog_list_generator_finish),
            )
            .route(
                "/api/v1/catalog/lists/{slug_or_id}/generator/abandon",
                post(catalog::catalog_list_generator_abandon),
            )
    }

    fn accepts_html(headers: &HeaderMap) -> bool {
        headers.get_all(header::ACCEPT).iter().filter_map(|v| v.to_str().ok()).any(|raw| {
            raw.split(',').any(|item| {
                let mut parts = item.split(';');
                let Some(media_type) = parts.next().map(str::trim) else {
                    return false;
                };
                if !media_type.eq_ignore_ascii_case("text/html") {
                    return false;
                }
                !parts.any(|param| {
                    param.trim().split_once('=').is_some_and(|(k, v)| {
                        k.trim().eq_ignore_ascii_case("q")
                            && v.trim().parse::<f32>().is_ok_and(|q| q <= 0.0)
                    })
                })
            })
        })
    }

    fn handle_not_found(req: Request) -> std::future::Ready<Response> {
        let (parts, _body) = req.into_parts();
        let resp = if Self::is_html_browser_request(parts.uri.path(), &parts.headers) {
            crate::web::render_not_found_html(http_auth::extract_theme_cookie(&parts.headers))
        } else {
            ApiError::not_found("The requested endpoint does not exist").into_response()
        };
        std::future::ready(resp)
    }

    fn handle_method_not_allowed() -> std::future::Ready<ApiError> {
        std::future::ready(ApiError::method_not_allowed(
            "HTTP method is not allowed for this endpoint",
        ))
    }

    fn is_html_browser_request(path: &str, headers: &HeaderMap) -> bool {
        !(path == "/api" || path.starts_with("/api/")) && Self::accepts_html(headers)
    }

    async fn enforce_concurrency_limit(
        State(permits): State<Arc<Semaphore>>,
        req: Request,
        next: Next,
    ) -> Response {
        let Ok(_permit) = permits.try_acquire_owned() else {
            let mut resp = if Self::is_html_browser_request(req.uri().path(), req.headers()) {
                crate::web::render_status_html(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "Server Busy",
                    "Too many concurrent requests are in flight. Please retry in a moment.",
                    http_auth::extract_theme_cookie(req.headers()),
                )
            } else {
                ApiError::service_unavailable(
                    "Too many concurrent requests in flight; please retry shortly",
                )
                .into_response()
            };
            resp.headers_mut().insert(header::RETRY_AFTER, HeaderValue::from_static("5"));
            return resp;
        };

        next.run(req).await
    }

    async fn enforce_request_timeout(
        State(timeout_dur): State<Duration>,
        req: Request,
        next: Next,
    ) -> Response {
        let is_html_browser = Self::is_html_browser_request(req.uri().path(), req.headers());
        let theme =
            is_html_browser.then(|| http_auth::extract_theme_cookie(req.headers())).flatten();

        let resp = tokio::time::timeout(timeout_dur, next.run(req)).await.unwrap_or_else(|_| {
            if is_html_browser {
                crate::web::render_status_html(
                    StatusCode::REQUEST_TIMEOUT,
                    "Request Timed Out",
                    "The server took too long to complete this request. Please try again.",
                    theme,
                )
            } else {
                ApiError::request_timeout("The request exceeded the server execution timeout")
                    .into_response()
            }
        });
        #[cfg(test)]
        {
            let mut resp = resp;
            resp.extensions_mut().insert(AppliedRequestTimeout(timeout_dur));
            resp
        }
        #[cfg(not(test))]
        resp
    }

    async fn attach_security_headers(mut req: Request, next: Next) -> Response {
        let sec = http_auth::RequestSecurityContext::from_request(&req);
        req.extensions_mut().insert(sec);
        let mut resp = next.run(req).await;
        let headers = resp.headers_mut();
        headers.insert(header::X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
        if !headers.contains_key(header::CACHE_CONTROL) {
            headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
        }
        if sec.forwarded_https && !headers.contains_key(header::STRICT_TRANSPORT_SECURITY) {
            headers.insert(
                header::STRICT_TRANSPORT_SECURITY,
                HeaderValue::from_static("max-age=31536000"),
            );
        }
        resp
    }

    async fn require_auth(
        State(service): State<Arc<RocheService>>,
        auth: Result<TypedHeader<Authorization<Bearer>>, TypedHeaderRejection>,
        mut req: Request,
        next: Next,
    ) -> Result<Response, ApiError> {
        // Strict precedence: if an `Authorization` header is present at all, authenticate
        // exclusively against `device_tokens` and never fall back to ambient session cookies.
        if req.headers().contains_key(header::AUTHORIZATION) {
            let TypedHeader(Authorization(bearer)) = auth
                .map_err(|_| ApiError::unauthorized("Missing or invalid Authorization header"))?;
            let token_id = service.auth().authenticate_device(bearer.token()).await?;
            req.extensions_mut().insert(AuthenticatedDevice { token_id });
            return Ok(next.run(req).await);
        }

        // Otherwise accept a scoped browser `web_sessions` cookie (with strict CSRF verification
        // on all state-changing methods).
        let sec = http_auth::RequestSecurityContext::from_request(&req);
        let Some(raw_token) =
            http_auth::authenticate_request_session(&service, req.headers(), sec.forwarded_https)
                .await
        else {
            return Err(ApiError::unauthorized("Missing or invalid Authorization header"));
        };

        let is_safe = matches!(
            *req.method(),
            axum::http::Method::GET | axum::http::Method::HEAD | axum::http::Method::OPTIONS
        );
        if !is_safe {
            if !http_auth::is_valid_same_origin_fetch_metadata(req.headers()) {
                return Err(ApiError::forbidden("Cross-site state-changing request blocked"));
            }
            let valid_csrf = req
                .headers()
                .get(http_auth::CSRF_HEADER_NAME)
                .and_then(|v| v.to_str().ok())
                .is_some_and(|hdr| service.auth().verify_csrf_token(&raw_token, hdr));
            if !valid_csrf {
                return Err(ApiError::forbidden("Missing or invalid CSRF token"));
            }
        }

        req.extensions_mut().insert(http_auth::AuthenticatedWebSession { raw_token });
        Ok(next.run(req).await)
    }

    fn health(
        State(service): State<Arc<RocheService>>,
    ) -> std::future::Ready<Json<serde_json::Value>> {
        std::future::ready(Json(service.health_payload()))
    }
}
