#[cfg(test)]
mod tests;

use std::{
    collections::HashMap,
    sync::{Arc, OnceLock},
};

use axum::{
    Router,
    extract::{Path, Query, Request, State, rejection::QueryRejection},
    http::{HeaderMap, HeaderName, HeaderValue, StatusCode, Uri, header},
    middleware::{self, Next},
    response::{Html, IntoResponse, Response},
    routing::get,
};
use axum_extra::TypedHeader;
use headers::{ETag, HeaderMapExt as _, IfNoneMatch};
use roche_core::html_escape::HtmlEscape;
use serde::Deserialize;

use crate::{
    api::http_auth::{
        HOST_SESSION_COOKIE_NAME, RequestSecurityContext, append_session_set_cookies,
        authenticate_request_session, extract_named_cookie, extract_theme_cookie,
        has_logged_out_cookie, is_navigational_tailscale_auto_login, redirect_see_other,
        safe_login_return_to, urlencode, verified_tailscale_login,
    },
    service::RocheService,
    util::hash::sha256_bytes_hex,
};

mod spa_assets {
    include!(concat!(env!("OUT_DIR"), "/spa_assets.rs"));
}

struct CompiledAsset {
    asset: &'static spa_assets::EmbeddedAsset,
    etag: ETag,
}

fn asset_index() -> &'static HashMap<&'static str, CompiledAsset> {
    static INDEX: OnceLock<HashMap<&'static str, CompiledAsset>> = OnceLock::new();
    INDEX.get_or_init(|| {
        let mut map = HashMap::with_capacity(spa_assets::EMBEDDED_ASSETS.len());
        for asset in spa_assets::EMBEDDED_ASSETS {
            let digest = sha256_bytes_hex(asset.bytes);
            let version = &digest[..12];
            // Weak ETag per RFC 9110 §8.8.3.3 because `CompressionLayer` may serve gzip/br/zstd or
            // identity representations for the same underlying asset.
            let etag_raw = format!("W/\"{version}\"");
            let etag = etag_raw
                .parse::<ETag>()
                .or_else(|_| "W/\"roche\"".parse::<ETag>())
                .expect("static weak ETag literal must parse");
            map.insert(asset.path, CompiledAsset { asset, etag });
        }
        map
    })
}

#[derive(Debug, Default, Deserialize)]
struct LoginQuery {
    #[serde(default)]
    return_to: Option<String>,
}

pub fn router(service: Arc<RocheService>) -> Router<Arc<RocheService>> {
    Router::new()
        // Embedded Vite static assets
        .route("/assets/{*path}", get(serve_vite_asset))
        .route("/favicon.svg", get(serve_favicon))
        // Public login SPA route (redirects away if already authenticated)
        .route("/login", get(spa_login_get))
        // Canonical redirects for legacy shortcuts
        .route("/inbox", get(spa_redirect_inbox))
        .route("/starred", get(spa_redirect_starred))
        .route("/rank", get(spa_redirect_rank))
        // Protected SPA routes
        .route("/", get(spa_shell_get))
        .route("/search", get(spa_shell_get))
        .route("/feeds", get(spa_shell_get))
        .route("/reader/{id}", get(spa_shell_get))
        .route("/boards", get(spa_shell_get))
        .route("/boards/{id}", get(spa_shell_get))
        .route("/boards/{id}/read/{external_id}", get(spa_shell_get))
        .route("/lists", get(spa_shell_get))
        .route("/lists/{slug}", get(spa_shell_get))
        .route("/entries/{id}", get(spa_shell_get))
        .route("/diary", get(spa_shell_get))
        .route("/queue", get(spa_shell_get))
        .route("/rank/{slug}", get(spa_shell_get))
        .route_layer(middleware::from_fn(attach_web_security_headers))
        .with_state(service)
}

fn serve_embedded_path(path: &str, headers: &HeaderMap) -> Response {
    let Some(entry) = asset_index().get(path) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let cache_control = if entry.asset.immutable {
        HeaderValue::from_static("public, max-age=31536000, immutable")
    } else {
        HeaderValue::from_static("public, max-age=3600")
    };
    let vary = HeaderValue::from_static("Accept-Encoding");
    if headers.typed_get::<IfNoneMatch>().is_some_and(|inm| !inm.precondition_passes(&entry.etag)) {
        return (
            StatusCode::NOT_MODIFIED,
            TypedHeader(entry.etag.clone()),
            [(header::CACHE_CONTROL, cache_control), (header::VARY, vary)],
        )
            .into_response();
    }
    (
        TypedHeader(entry.etag.clone()),
        [
            (header::CONTENT_TYPE, HeaderValue::from_static(entry.asset.content_type)),
            (header::CACHE_CONTROL, cache_control),
            (header::VARY, vary),
        ],
        entry.asset.bytes,
    )
        .into_response()
}

async fn serve_vite_asset(Path(path): Path<String>, headers: HeaderMap) -> Response {
    let full = format!("/assets/{path}");
    serve_embedded_path(&full, &headers)
}

async fn serve_favicon(headers: HeaderMap) -> Response {
    serve_embedded_path("/favicon.svg", &headers)
}

fn render_spa_index_html(theme: Option<&'static str>) -> Html<String> {
    let html = theme.map_or_else(
        || spa_assets::INDEX_HTML.to_owned(),
        |t| {
            let replacement = format!("<html lang=\"en\" data-theme=\"{t}\">");
            spa_assets::INDEX_HTML.replacen("<html lang=\"en\">", &replacement, 1)
        },
    );
    Html(html)
}

enum ShellAuthOutcome {
    Authenticated { newly_minted_token: Option<String>, secure: bool, had_host_session: bool },
    RedirectToLogin(Response),
}

async fn try_passive_tailscale_auto_login(
    service: &RocheService,
    sec: RequestSecurityContext,
    headers: &HeaderMap,
) -> Option<String> {
    if has_logged_out_cookie(headers, sec.forwarded_https)
        || !is_navigational_tailscale_auto_login(headers)
    {
        return None;
    }
    let ts_login = verified_tailscale_login(service, sec.peer_addr, headers)?;
    service.auth().mint_tailscale_web_session(&ts_login).await.ok()
}

async fn check_spa_shell_auth(
    service: &RocheService,
    sec: RequestSecurityContext,
    headers: &HeaderMap,
    uri: &Uri,
) -> ShellAuthOutcome {
    let secure = sec.forwarded_https;
    let had_host_session = extract_named_cookie(headers, HOST_SESSION_COOKIE_NAME).is_some();

    if authenticate_request_session(service, headers, secure).await.is_some() {
        return ShellAuthOutcome::Authenticated {
            newly_minted_token: None,
            secure,
            had_host_session,
        };
    }

    if let Some(minted) = try_passive_tailscale_auto_login(service, sec, headers).await {
        return ShellAuthOutcome::Authenticated {
            newly_minted_token: Some(minted),
            secure,
            had_host_session,
        };
    }

    let return_to =
        safe_login_return_to(uri.path_and_query().map(axum::http::uri::PathAndQuery::as_str));
    let dest = if return_to == "/" {
        "/login".to_owned()
    } else {
        format!("/login?return_to={}", urlencode(&return_to))
    };
    ShellAuthOutcome::RedirectToLogin(redirect_see_other(&dest))
}

async fn spa_login_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    headers: HeaderMap,
    query: Result<Query<LoginQuery>, QueryRejection>,
) -> Response {
    let return_to =
        safe_login_return_to(query.ok().as_ref().and_then(|Query(q)| q.return_to.as_deref()));
    let secure = sec.forwarded_https;
    let theme = extract_theme_cookie(&headers);

    if authenticate_request_session(&service, &headers, secure).await.is_some() {
        return redirect_see_other(&return_to);
    }

    if let Some(minted) = try_passive_tailscale_auto_login(&service, sec, &headers).await {
        let had_host_session = extract_named_cookie(&headers, HOST_SESSION_COOKIE_NAME).is_some();
        let mut resp = redirect_see_other(&return_to);
        append_session_set_cookies(&mut resp, &minted, secure, had_host_session);
        return resp;
    }

    render_spa_index_html(theme).into_response()
}

async fn spa_shell_get(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    headers: HeaderMap,
    uri: Uri,
) -> Response {
    let theme = extract_theme_cookie(&headers);
    match check_spa_shell_auth(&service, sec, &headers, &uri).await {
        ShellAuthOutcome::RedirectToLogin(resp) => resp,
        ShellAuthOutcome::Authenticated { newly_minted_token, secure, had_host_session } => {
            let mut resp = render_spa_index_html(theme).into_response();
            if let Some(minted) = newly_minted_token {
                append_session_set_cookies(&mut resp, &minted, secure, had_host_session);
            }
            resp
        }
    }
}

async fn spa_authenticated_redirect(
    service: &RocheService,
    sec: RequestSecurityContext,
    headers: &HeaderMap,
    uri: &Uri,
    dest: &str,
) -> Response {
    match check_spa_shell_auth(service, sec, headers, uri).await {
        ShellAuthOutcome::RedirectToLogin(resp) => resp,
        ShellAuthOutcome::Authenticated { newly_minted_token, secure, had_host_session } => {
            let mut resp = redirect_see_other(dest);
            if let Some(minted) = newly_minted_token {
                append_session_set_cookies(&mut resp, &minted, secure, had_host_session);
            }
            resp
        }
    }
}

async fn spa_redirect_inbox(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    headers: HeaderMap,
    uri: Uri,
) -> Response {
    let dest =
        uri.query().filter(|q| !q.is_empty()).map_or_else(|| "/".to_owned(), |q| format!("/?{q}"));
    spa_authenticated_redirect(&service, sec, &headers, &uri, &dest).await
}

async fn spa_redirect_starred(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    headers: HeaderMap,
    uri: Uri,
) -> Response {
    spa_authenticated_redirect(&service, sec, &headers, &uri, "/lists/starred").await
}

async fn spa_redirect_rank(
    State(service): State<Arc<RocheService>>,
    sec: RequestSecurityContext,
    headers: HeaderMap,
    uri: Uri,
) -> Response {
    spa_authenticated_redirect(&service, sec, &headers, &uri, "/lists").await
}

const WEB_CONTENT_SECURITY_POLICY: &str = "default-src 'self'; script-src 'self' https://www.gstatic.com/cv/js/sender/v1/ https://www.gstatic.com/cast/sdk/libs/sender/ https://www.gstatic.com/eureka/clank/; style-src 'self'; img-src 'self' https: http: data:; media-src 'self' https: http:; connect-src 'self'; font-src 'self'; frame-src 'self' https://www.youtube-nocookie.com/embed/; object-src 'none'; base-uri 'self'; form-action 'self'; frame-ancestors 'self'";
const WEB_PERMISSIONS_POLICY: &str = "camera=(), microphone=(), geolocation=(), payment=(), usb=()";
const PERMISSIONS_POLICY_HEADER: HeaderName = HeaderName::from_static("permissions-policy");

/// Attaches browser-document security headers (`X-Frame-Options`, `Referrer-Policy`, CSP,
/// `Permissions-Policy`, and default `Cache-Control: private, no-store`).
/// Universal baseline headers (`X-Content-Type-Options: nosniff` and `Strict-Transport-Security`)
/// are applied once by the outer `ApiRoutes::attach_security_headers` middleware.
fn apply_web_security_headers(resp: &mut Response) {
    let headers = resp.headers_mut();
    headers.insert(header::X_FRAME_OPTIONS, HeaderValue::from_static("SAMEORIGIN"));
    if !headers.contains_key(header::REFERRER_POLICY) {
        headers.insert(header::REFERRER_POLICY, HeaderValue::from_static("same-origin"));
    }
    if !headers.contains_key(header::CONTENT_SECURITY_POLICY) {
        headers.insert(
            header::CONTENT_SECURITY_POLICY,
            HeaderValue::from_static(WEB_CONTENT_SECURITY_POLICY),
        );
    }
    if !headers.contains_key(&PERMISSIONS_POLICY_HEADER) {
        headers.insert(PERMISSIONS_POLICY_HEADER, HeaderValue::from_static(WEB_PERMISSIONS_POLICY));
    }
    if !headers.contains_key(header::CACHE_CONTROL) {
        headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("private, no-store"));
    }
}

/// Renders a browser-friendly HTML error page with full web security headers and zero inline CSS/JS.
#[must_use]
pub fn render_status_html(
    status: StatusCode,
    heading: &str,
    detail: &str,
    theme: Option<&'static str>,
) -> Response {
    let theme_attr = theme.map_or_else(String::new, |t| format!(" data-theme=\"{t}\""));
    let css_link = spa_assets::MAIN_CSS_HREF
        .map_or_default(|href| format!("<link rel=\"stylesheet\" href=\"{href}\" />"));
    let code = status.as_u16();
    let body = format!(
        "<!doctype html>\
         <html lang=\"en\"{theme_attr}>\
         <head>\
           <meta charset=\"utf-8\" />\
           <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\" />\
           <title>{heading} — Roche</title>\
           <link rel=\"icon\" type=\"image/svg+xml\" href=\"/favicon.svg\" />\
           {css_link}\
         </head>\
         <body>\
           <main class=\"page-shell\">\
             <section class=\"empty-state\">\
               <p class=\"eyebrow\">HTTP {code}</p>\
               <h1>{heading}</h1>\
               <p>{detail}</p>\
               <p><a class=\"btn btn-primary\" href=\"/\">Return to Roche</a></p>\
             </section>\
           </main>\
         </body>\
         </html>",
        heading = HtmlEscape(heading),
        detail = HtmlEscape(detail),
    );
    let mut resp = (status, Html(body)).into_response();
    apply_web_security_headers(&mut resp);
    resp
}

/// Renders a browser-friendly HTML 404 page with full web security headers.
#[must_use]
pub fn render_not_found_html(theme: Option<&'static str>) -> Response {
    render_status_html(
        StatusCode::NOT_FOUND,
        "Not Found",
        "The requested page could not be found.",
        theme,
    )
}

async fn attach_web_security_headers(req: Request, next: Next) -> Response {
    let mut resp = next.run(req).await;
    apply_web_security_headers(&mut resp);
    resp
}
