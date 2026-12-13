mod audio_queue;
mod auth;
mod boards;
mod catalog;
mod error;
mod feeds;
mod http_media;
mod items;
mod media;
mod sync;
mod tags;
#[cfg(test)]
mod tests;
mod tv;
mod views;

use std::{net::SocketAddr, sync::Arc, time::Duration};

use axum::{
    Extension, Json, Router,
    extract::{ConnectInfo, DefaultBodyLimit, Request, State},
    http::{HeaderMap, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{delete, get, patch, post, put},
};
use axum_extra::{TypedHeader, typed_header::TypedHeaderRejection};
use headers::{Authorization, authorization::Bearer};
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
const API_OPML_BODY_LIMIT: usize = 16 * 1024 * 1024;
const API_LARGE_BODY_LIMIT: usize = 64 * 1024 * 1024;
const MAX_CONCURRENT_REQUESTS: usize = 256;
const STANDARD_REQUEST_TIMEOUT: Duration = Duration::from_secs(60);
const LONG_REQUEST_TIMEOUT: Duration = Duration::from_secs(180);

/// Deserializes a JSON PATCH field distinguishing omitted (`None`), explicit `null` (`Some(None)`),
/// and explicit value (`Some(Some(val))`) when paired with `#[serde(default)]`.
#[allow(clippy::option_option)]
fn deserialize_optional_nullable<'de, T, D>(deserializer: D) -> Result<Option<Option<T>>, D::Error>
where
    T: serde::Deserialize<'de>,
    D: serde::Deserializer<'de>,
{
    <Option<T> as serde::Deserialize>::deserialize(deserializer).map(Some)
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

        // Media & audio streaming endpoints are timeout-exempt on GET/HEAD, while DELETE /media/{id}
        // layers `require_auth` inside `enforce_request_timeout` so auth DB lookups stay bounded by
        // the route timeout on all timed endpoints.
        let auth_layer = middleware::from_fn_with_state(Arc::clone(&service), Self::require_auth);
        let std_timeout_layer =
            middleware::from_fn_with_state(STANDARD_REQUEST_TIMEOUT, Self::enforce_request_timeout);
        let streaming_protected = Self::with_body_limit(
            Router::new()
                .route(
                    "/api/v1/items/{id}/audio",
                    get(views::item_audio_get).layer(auth_layer.clone()),
                )
                .route(
                    "/api/v1/media/{id}",
                    get(media::media_get).layer(auth_layer.clone()).merge(
                        delete(media::media_delete).layer(auth_layer).layer(std_timeout_layer),
                    ),
                ),
            API_STANDARD_BODY_LIMIT,
        );

        let standard_protected = Self::with_request_timeout(
            Self::with_auth(
                Self::with_body_limit(Self::standard_protected_routes(), API_STANDARD_BODY_LIMIT),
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
                    .route("/api/v1/auth/pair", post(auth::auth_pair))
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
                .and(NotForContentType::new("application/pdf")),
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
            Router::new()
                .route("/api/v1/sync/peer", post(sync::sync_peer))
                .route("/api/v1/catalog/batch", post(catalog::catalog_batch_apply)),
            API_LARGE_BODY_LIMIT,
        );

        Self::with_body_limit(
            Router::new()
                // Global & source refreshes
                .route("/api/v1/refresh-all", post(views::refresh_all_sources))
                .route("/api/v1/feeds/refresh-all", post(feeds::feeds_refresh_all))
                .route("/api/v1/feeds/{id}/refresh", post(feeds::feeds_refresh))
                .route("/api/v1/feeds/{id}/backfill", post(feeds::feeds_backfill))
                .route("/api/v1/boards/refresh-all", post(boards::boards_refresh_all))
                .route("/api/v1/boards/{id}/refresh", post(boards::boards_refresh))
                // Exports & sync snapshots
                .route("/api/v1/export/feeds", get(feeds::export_feeds_opml))
                .route("/api/v1/export/data", get(feeds::export_data))
                .route(
                    "/api/v1/sync/collection-memberships",
                    get(sync::sync_collection_memberships),
                )
                // Reader extraction & catalog enrichment
                .route("/api/v1/items/{id}/reader", get(views::item_reader_get))
                .route(
                    "/api/v1/items/{id}/fetch-full-content",
                    post(views::item_fetch_full_content_post),
                )
                .route(
                    "/api/v1/boards/{id}/items/{external_id}/reader",
                    get(boards::boards_item_reader),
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
        .merge(opml_routes)
        .merge(large_body_routes)
    }

    fn standard_protected_routes() -> Router<Arc<RocheService>> {
        Router::new()
            // Auth Devices & Browser Logout
            .route("/api/v1/auth/devices", get(auth::devices_list))
            .route("/api/v1/auth/devices/{id}", delete(auth::devices_revoke))
            .route("/api/v1/auth/logout", post(auth::auth_logout_post))
            // Dashboard & Rich Search
            .route("/api/v1/home", get(views::home_get))
            .route("/api/v1/search/rich", get(views::search_rich_get))
            // Feeds
            .route("/api/v1/feeds", get(feeds::feeds_list).post(feeds::feeds_create))
            .route(
                "/api/v1/feeds/{id}",
                get(feeds::feeds_get).patch(feeds::feeds_update).delete(feeds::feeds_delete),
            )
            .route("/api/v1/feeds/{id}/archive", post(feeds::feeds_archive))
            .route("/api/v1/feeds/{id}/unarchive", post(feeds::feeds_unarchive))
            .route("/api/v1/feeds/{id}/items", get(feeds::feeds_items))
            // Items
            .route("/api/v1/items", get(items::items_list))
            .route("/api/v1/items/inbox", get(views::inbox_page_get))
            .route("/api/v1/items/save", post(items::items_save))
            .route("/api/v1/items/archive-batch", post(items::items_archive_batch))
            .route("/api/v1/items/dismiss-batch", post(items::items_archive_batch))
            .route(
                "/api/v1/items/{id}",
                get(items::items_get).patch(items::items_update).delete(items::items_delete),
            )
            .route("/api/v1/items/{id}/finish", post(views::item_finish_post))
            .route("/api/v1/items/{id}/unfinish", post(views::item_unfinish_post))
            .route("/api/v1/items/{id}/archive", post(items::items_archive))
            .route("/api/v1/items/{id}/dismiss", post(items::items_archive))
            .route("/api/v1/items/{id}/unarchive", post(items::items_unarchive))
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
            .route("/api/v1/tags", get(tags::tags_list).post(tags::tags_create))
            .route("/api/v1/tags/{id}", patch(tags::tags_update).delete(tags::tags_delete))
            // Sync
            .route("/api/v1/sync/status", get(sync::sync_status))
            .route("/api/v1/sync/changes", get(sync::sync_changes))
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
            .route(
                "/api/v1/boards/{id}",
                get(boards::boards_get).patch(boards::boards_update).delete(boards::boards_delete),
            )
            .route("/api/v1/boards/{id}/archive", post(boards::boards_archive))
            .route("/api/v1/boards/{id}/unarchive", post(boards::boards_unarchive))
            .route("/api/v1/boards/{id}/items", get(boards::boards_items))
            .route("/api/v1/boards/{id}/items/{external_id}/seen", post(boards::boards_item_seen))
            .route(
                "/api/v1/boards/{id}/items/{external_id}/dismiss",
                post(boards::boards_item_dismiss),
            )
            .route(
                "/api/v1/boards/{id}/items/{external_id}/dismiss-view",
                post(views::board_dismiss_view_post),
            )
            .route(
                "/api/v1/boards/{id}/items/{external_id}/undismiss",
                post(boards::boards_item_undismiss),
            )
            .route(
                "/api/v1/boards/{id}/items/{external_id}/undismiss-view",
                post(views::board_undismiss_view_post),
            )
            .route(
                "/api/v1/boards/{id}/items/{external_id}/promote",
                post(boards::boards_item_promote),
            )
            .route(
                "/api/v1/boards/{id}/items/{external_id}/promote-view",
                post(views::board_promote_view_post),
            )
    }

    fn catalog_routes() -> Router<Arc<RocheService>> {
        Router::new()
            .route("/api/v1/search", get(catalog::workspace_search))
            .route(
                "/api/v1/catalog/lists",
                get(catalog::catalog_lists).post(catalog::catalog_lists_create),
            )
            .route("/api/v1/catalog/lists/overview", get(views::lists_overview_get))
            .route("/api/v1/catalog/lists/{slug_or_id}", get(catalog::catalog_list_get))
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
            .route(
                "/api/v1/catalog/entries",
                get(catalog::catalog_entries_search).post(catalog::catalog_entries_upsert),
            )
            .route(
                "/api/v1/catalog/entries/{id}",
                get(catalog::catalog_entry_get).patch(catalog::catalog_entry_update),
            )
            .route("/api/v1/catalog/entries/{id}/detail", get(views::entry_detail_rich_get))
            .route(
                "/api/v1/catalog/entries/{id}/queue-toggle",
                post(views::entry_queue_toggle_post),
            )
            .route("/api/v1/catalog/entries/{id}/log", post(views::entry_log_post))
            .route("/api/v1/catalog/entries/{id}/merge", post(catalog::catalog_entry_merge))
            .route("/api/v1/catalog/diary", get(catalog::catalog_diary_list))
            .route("/api/v1/catalog/diary/page", get(views::diary_page_get))
            .route(
                "/api/v1/catalog/diary/{id}",
                patch(catalog::catalog_diary_update).delete(catalog::catalog_diary_delete),
            )
            .route("/api/v1/catalog/log", post(catalog::catalog_log_create))
            .route("/api/v1/catalog/quick-log", post(views::quick_log_post))
            .route("/api/v1/catalog/queues", get(views::queues_get))
            .route("/api/v1/catalog/want", post(catalog::catalog_want_add))
            .route(
                "/api/v1/catalog/want/{queue}/complete/{entry_id}",
                post(views::want_complete_post),
            )
            .route("/api/v1/catalog/want/{queue}/{entry_id}", delete(catalog::catalog_want_remove))
            .route("/api/v1/catalog/rank/{slug_or_id}/cluster", get(catalog::catalog_rank_cluster))
            .route("/api/v1/catalog/rank/{slug_or_id}/session", get(views::rank_session_get))
            .route("/api/v1/catalog/rank/{slug_or_id}/submit", post(views::rank_session_submit))
            .route("/api/v1/catalog/comparisons", post(catalog::catalog_comparisons_create))
            .route("/api/v1/catalog/comparisons/{id}/undo", post(views::comparison_undo_post))
            .route("/api/v1/catalog/generators", get(catalog::catalog_generators_list))
            .route(
                "/api/v1/catalog/lists/{slug_or_id}/generator",
                get(catalog::catalog_list_generator_get)
                    .patch(catalog::catalog_list_generator_patch)
                    .delete(catalog::catalog_list_generator_delete),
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
        let path = parts.uri.path();
        let is_api_path = path == "/api" || path.starts_with("/api/");
        let resp = if !is_api_path && Self::accepts_html(&parts.headers) {
            crate::web::render_not_found_html(&parts.headers)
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
        let path = req.uri().path().to_owned();
        let headers = req.headers().clone();
        let is_html_browser = Self::is_html_browser_request(&path, &headers);

        let Ok(_permit) = permits.try_acquire_owned() else {
            let mut resp = if is_html_browser {
                crate::web::render_status_html(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "Server Busy",
                    "Too many concurrent requests are in flight. Please retry in a moment.",
                    &headers,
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
        let path = req.uri().path().to_owned();
        let headers = req.headers().clone();
        let is_html_browser = Self::is_html_browser_request(&path, &headers);

        let resp = tokio::time::timeout(timeout_dur, next.run(req)).await.unwrap_or_else(|_| {
            if is_html_browser {
                crate::web::render_status_html(
                    StatusCode::REQUEST_TIMEOUT,
                    "Request Timed Out",
                    "The server took too long to complete this request. Please try again.",
                    &headers,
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

    async fn attach_security_headers(req: Request, next: Next) -> Response {
        let peer_addr = req.extensions().get::<ConnectInfo<SocketAddr>>().map(|ci| ci.0);
        let forwarded_https = crate::web::auth::is_forwarded_https(peer_addr, req.headers());
        let mut resp = next.run(req).await;
        let headers = resp.headers_mut();
        headers.insert(header::X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
        if !headers.contains_key(header::CACHE_CONTROL) {
            headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
        }
        if forwarded_https && !headers.contains_key(header::STRICT_TRANSPORT_SECURITY) {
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
        let peer_addr = req.extensions().get::<ConnectInfo<SocketAddr>>().map(|ci| ci.0);
        let secure = crate::web::auth::is_forwarded_https(peer_addr, req.headers());
        let Some(raw_token) =
            crate::web::auth::authenticate_request_session(&service, req.headers(), secure).await
        else {
            return Err(ApiError::unauthorized("Missing or invalid Authorization header"));
        };

        let is_safe = matches!(
            *req.method(),
            axum::http::Method::GET | axum::http::Method::HEAD | axum::http::Method::OPTIONS
        );
        if !is_safe {
            if !crate::web::auth::is_valid_same_origin_fetch_metadata(req.headers()) {
                return Err(ApiError::forbidden("Cross-site state-changing request blocked"));
            }
            let valid_csrf = req
                .headers()
                .get(crate::web::auth::CSRF_HEADER_NAME)
                .and_then(|v| v.to_str().ok())
                .is_some_and(|hdr| service.auth().verify_csrf_token(&raw_token, hdr));
            if !valid_csrf {
                return Err(ApiError::forbidden("Missing or invalid CSRF token"));
            }
        }

        req.extensions_mut().insert(crate::web::auth::AuthenticatedWebSession { raw_token });
        Ok(next.run(req).await)
    }

    fn health(
        State(service): State<Arc<RocheService>>,
    ) -> std::future::Ready<Json<serde_json::Value>> {
        std::future::ready(Json(service.health_payload()))
    }
}
