use std::{
    error::Error as _,
    future::Future,
    net::SocketAddr,
    pin::Pin,
    sync::{Arc, OnceLock},
    time::Duration,
};

use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use roche_core::http_body::{HeadEndScanner, HttpBodyError, looks_like_binary_payload};
use thiserror::Error;
use url::Url;

use super::classify::is_valid_pdf_bytes;
use crate::util::{
    media_urls::{is_youtube_feed_url, is_youtube_host},
    url_guard::{SsrfBlockedError, is_global_resolved_ip, validate_public_url},
};

/// Consent cookie sent exclusively to `YouTube` HTML/watch hosts during channel discovery and
/// lightweight watch-page metadata fetches so EU/EEA deployments bypass the consent interstitial.
pub const YOUTUBE_CONSENT_COOKIE: &str = "SOCS=CAESEwgDEgk0ODE3Nzk3MjQaAmVuIAEaBgiA_LyaBg";

/// Returns `true` when `url` is a `YouTube` HTML/watch page (not `/feeds/videos.xml` and never
/// a non-`YouTube` host) that should receive [`YOUTUBE_CONSENT_COOKIE`].
#[must_use]
pub fn should_send_youtube_consent_cookie(url: &Url) -> bool {
    is_youtube_host(url.host_str()) && !is_youtube_feed_url(url)
}

/// Typed error returned by [`SafeHttpClient`] operations so callers can classify retryability,
/// SSRF rejections, and disallowed content types without string-matching error messages.
#[derive(Debug, Error)]
pub enum HttpFetchError {
    #[error("{0}")]
    BlockedUrl(#[from] SsrfBlockedError),

    #[error("{0}")]
    Transport(#[from] reqwest::Error),

    #[error("Upstream server returned HTTP {status}")]
    HttpStatus { status: reqwest::StatusCode },

    #[error("{}", roche_core::fetch_error::format_bot_challenge_message(provider.as_deref()))]
    BotChallenge { status: reqwest::StatusCode, provider: Option<String> },

    #[error("Disallowed HTML Content-Type '{mime}' from {url}")]
    DisallowedContentType { url: String, mime: String },

    #[error("Response content-length ({actual} bytes) exceeds limit ({max_bytes} bytes)")]
    ContentLengthExceeded { actual: u64, max_bytes: usize },

    #[error("Response body exceeded maximum size of {max_bytes} bytes")]
    BodyLimitExceeded { max_bytes: usize },

    #[error("Upstream response from {url} does not start with %PDF- magic header")]
    InvalidPdfMagic { url: String },

    #[error("Upstream response from {url} is binary, not HTML")]
    BinaryHtmlResponse { url: String },

    #[error("Upstream response from {url} is not a valid EPUB archive")]
    InvalidEpubMagic { url: String },

    #[error("Outbound HTTP request to {url} blocked in offline mode")]
    OfflineModeBlocked { url: String },

    #[error("Invalid outbound HTTP header '{name}'")]
    InvalidHeader { name: String },

    #[error("Unsupported HTTP Content-Encoding: {encoding}")]
    UnsupportedContentEncoding { encoding: String },

    #[error("Failed to decompress HTTP response body: {reason}")]
    DecompressionFailed { reason: String },

    #[error("HTTP redirect failed: {reason}")]
    RedirectFailed { reason: String },

    #[error("Upstream request timed out")]
    TimedOut,
}

impl HttpFetchError {
    /// Classifies this HTTP fetch failure into a [`TextFetchError`] for metadata/text consumers.
    #[must_use]
    pub fn to_text_fetch_error(&self) -> TextFetchError {
        match self {
            Self::HttpStatus { status } if *status == reqwest::StatusCode::NOT_FOUND => {
                TextFetchError::NotFound
            }
            err if err.is_retryable() => TextFetchError::Retryable,
            _ => TextFetchError::Failed,
        }
    }

    /// Returns `true` when retrying the request after backoff is likely to succeed (e.g. HTTP 429,
    /// HTTP 408, 5xx responses, or transient transport errors that are not redirect/DNS-SSRF/TLS-cert
    /// or permanent decode failures).
    #[must_use]
    pub fn is_retryable(&self) -> bool {
        match self {
            Self::HttpStatus { status } => {
                status.is_server_error()
                    || matches!(
                        *status,
                        reqwest::StatusCode::TOO_MANY_REQUESTS
                            | reqwest::StatusCode::REQUEST_TIMEOUT
                    )
            }
            Self::Transport(err) => {
                if err.is_redirect() || err.is_builder() {
                    return false;
                }
                let is_decode = err.is_decode();
                let mut cur: Option<&(dyn std::error::Error + 'static)> = err.source();
                while let Some(source) = cur {
                    if source.is::<SsrfBlockedError>() {
                        return false;
                    }
                    if let Some(io_err) = source.downcast_ref::<std::io::Error>() {
                        if io_err.kind() == std::io::ErrorKind::PermissionDenied {
                            return false;
                        }
                        if is_decode
                            && matches!(
                                io_err.kind(),
                                std::io::ErrorKind::InvalidData | std::io::ErrorKind::InvalidInput
                            )
                        {
                            return false;
                        }
                    }
                    if is_tls_certificate_error_message(&source.to_string().to_ascii_lowercase()) {
                        return false;
                    }
                    cur = source.source();
                }
                true
            }
            Self::TimedOut => true,
            Self::BlockedUrl(_)
            | Self::BotChallenge { .. }
            | Self::DisallowedContentType { .. }
            | Self::ContentLengthExceeded { .. }
            | Self::BodyLimitExceeded { .. }
            | Self::InvalidPdfMagic { .. }
            | Self::InvalidEpubMagic { .. }
            | Self::BinaryHtmlResponse { .. }
            | Self::OfflineModeBlocked { .. }
            | Self::InvalidHeader { .. }
            | Self::UnsupportedContentEncoding { .. }
            | Self::DecompressionFailed { .. }
            | Self::RedirectFailed { .. } => false,
        }
    }

    /// Returns `true` when an HTML fetch was rejected specifically because the upstream responded
    /// with `application/pdf`.
    #[must_use]
    pub fn is_pdf_content_type(&self) -> bool {
        matches!(self, Self::DisallowedContentType { mime, .. } if mime.eq_ignore_ascii_case("application/pdf"))
    }

    /// Returns `true` when an HTML fetch was rejected specifically because the upstream responded
    /// with `application/epub+zip`.
    #[must_use]
    pub fn is_epub_content_type(&self) -> bool {
        matches!(self, Self::DisallowedContentType { mime, .. } if mime.eq_ignore_ascii_case("application/epub+zip"))
    }
}

/// Custom DNS resolver for `reqwest` that validates every resolved IP address against
/// [`is_global_resolved_ip`] at socket connection time.
///
/// This eliminates both DNS-rebinding TOCTOU windows and redirect-target DNS-rebinding bypasses.
#[derive(Debug, Default, Clone, Copy)]
pub struct SafeDnsResolver;

fn validate_resolved_addrs(
    host: &str,
    addrs: Vec<SocketAddr>,
) -> Result<Addrs, Box<dyn std::error::Error + Send + Sync>> {
    if addrs.is_empty() {
        return Err(Box::new(std::io::Error::new(
            std::io::ErrorKind::NotFound,
            format!("Host '{host}' did not resolve to any IP address"),
        )));
    }
    for addr in &addrs {
        if !is_global_resolved_ip(addr.ip()) {
            return Err(Box::new(std::io::Error::new(
                std::io::ErrorKind::PermissionDenied,
                format!("Host '{host}' resolved to disallowed IP address {}", addr.ip()),
            )));
        }
    }
    let iter: Addrs = Box::new(addrs.into_iter());
    Ok(iter)
}

impl Resolve for SafeDnsResolver {
    fn resolve(&self, name: Name) -> Resolving {
        Box::pin(async move {
            let host = name.as_str().to_owned();
            #[cfg(test)]
            {
                Err(Box::new(std::io::Error::new(
                    std::io::ErrorKind::PermissionDenied,
                    format!("Refused live DNS resolution for '{host}' during unit tests"),
                )) as Box<dyn std::error::Error + Send + Sync>)
            }
            #[cfg(not(test))]
            {
                let addrs: Vec<SocketAddr> =
                    tokio::net::lookup_host((host.as_str(), 0)).await?.collect();
                validate_resolved_addrs(&host, addrs)
            }
        })
    }
}

/// Coarse retry/status classification returned by [`TextFetcher::fetch_text_classified`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextFetchError {
    NotFound,
    Retryable,
    Failed,
}

/// Pure async text-fetching capability used by document, bibliographic, artist/album, and
/// canonical-song resolvers without coupling lower layers to `service::*` or `ingest::*`.
pub trait TextFetcher: Send + Sync {
    fn fetch_text_classified<'a>(
        &'a self,
        url: &'a Url,
        max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = Result<String, TextFetchError>> + Send + 'a>>;

    fn fetch_text<'a>(
        &'a self,
        url: &'a Url,
        max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = Option<String>> + Send + 'a>> {
        Box::pin(async move { self.fetch_text_classified(url, max_bytes).await.ok() })
    }
}

#[derive(Debug, Clone)]
struct LegacyTlsConfig {
    timeout: Duration,
    user_agent: String,
    default_headers: reqwest::header::HeaderMap,
    redirects_enabled: bool,
}

#[derive(Debug)]
struct FallbackClients {
    legacy_tls_client: OnceLock<Result<reqwest::Client, String>>,
    no_redirect_client: OnceLock<Result<reqwest::Client, String>>,
    no_redirect_legacy_tls_client: OnceLock<Result<reqwest::Client, String>>,
    config: LegacyTlsConfig,
}

/// Shared SSRF-hardened HTTP client enforcing [`SafeDnsResolver`], redirect validation,
/// per-request timeouts, bounded decompression via `roche_core::http_body`, and response body
/// size limits over a primary `rustls` pool plus a lazily initialized, strictly scoped TLS 1.2
/// `native-tls` fallback pool for legacy public GET endpoints.
#[derive(Debug, Clone)]
pub struct SafeHttpClient {
    client: reqwest::Client,
    fallback_clients: Option<Arc<FallbackClients>>,
    timeout: Duration,
    redirects_enabled: bool,
}

impl TextFetcher for SafeHttpClient {
    fn fetch_text_classified<'a>(
        &'a self,
        url: &'a Url,
        max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = Result<String, TextFetchError>> + Send + 'a>> {
        Box::pin(async move {
            self.fetch_text(url, max_bytes).await.map_err(|err| err.to_text_fetch_error())
        })
    }
}

#[cfg(test)]
impl<T> TextFetcher for T
where
    T: Fn(&Url) -> Option<String> + Send + Sync,
{
    fn fetch_text_classified<'a>(
        &'a self,
        url: &'a Url,
        _max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = Result<String, TextFetchError>> + Send + 'a>> {
        let res = self(url).ok_or(TextFetchError::NotFound);
        Box::pin(async move { res })
    }
}

/// Result of a conditional HTTP GET (`If-None-Match` / `If-Modified-Since`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ConditionalTextResponse {
    NotModified,
    Modified {
        text: String,
        etag: Option<String>,
        last_modified: Option<String>,
        permanent_redirect_url: Option<Url>,
    },
}

/// Bounded HTML `<head>` prefix returned by [`SafeHttpClient::fetch_html_head_prefix`],
/// preserving the post-redirect final URL so relative `<meta>` image URLs resolve accurately.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HtmlHeadPrefix {
    pub html: String,
    pub final_url: Url,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FetchValidation {
    Raw,
    JsonText,
    HtmlText,
    PdfMagic,
    EpubMagic,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum TlsBackendChoice {
    Rustls,
    LegacyNativeTls,
}

#[derive(Debug)]
struct FetchedResponseBody {
    bytes: Vec<u8>,
    content_type: Option<String>,
}

const DEFAULT_USER_AGENT: &str = "Mozilla/5.0 (compatible; Roche/0.1)";
const DEFAULT_ACCEPT: &str = "application/rss+xml, application/atom+xml, application/feed+json, application/xml, text/xml, text/html, application/xhtml+xml, */*;q=0.8";
const MAX_REDIRECT_HOPS: usize = 5;
const JSON_ACCEPT: &str = "application/json, */*;q=0.5";
const HTML_ACCEPT: &str = "text/html, application/xhtml+xml, application/xml;q=0.9, */*;q=0.8";
const HTML_HEAD_PREFIX_ACCEPT: &str = "text/html, application/xhtml+xml;q=0.9, */*;q=0.1";
const FAVICON_PROBE_ACCEPT: &str =
    "image/avif, image/webp, image/apng, image/svg+xml, image/*, */*;q=0.5";
const DEFAULT_ACCEPT_ENCODING: &str = "gzip, deflate, br";

fn is_tls_certificate_error_message(lower: &str) -> bool {
    lower.contains("invalid peer certificate")
        || lower.contains("certificate")
        || lower.contains("unknown issuer")
        || lower.contains("unknown ca")
        || lower.contains("unknownca")
        || lower.contains("not valid for name")
        || lower.contains("not valid yet")
        || lower.contains("expired")
        || lower.contains("self-signed")
        || lower.contains("bad signature")
        || lower.contains("ca used as end entity")
        || lower.contains("revoked")
        || lower.contains("unknown revocation")
        || lower.contains("bad encoding")
}

fn is_tls_handshake_error_message(lower: &str) -> bool {
    lower.contains("tls handshake")
        || lower.contains("handshake failure")
        || lower.contains("handshakefailure")
        || lower.contains("received fatal alert")
        || lower.contains("protocol version")
        || lower.contains("protocolversion")
        || lower.contains("no shared cipher")
        || lower.contains("insufficient security")
        || lower.contains("insufficientsecurity")
        || lower.contains("received corrupt message")
        || lower.contains("invalid peer message")
        || lower.contains("inappropriate handshake")
        || lower.contains("unsolicited extension")
        || lower.contains("unexpected message")
}

fn classify_tls_error_chain(
    targets_https: bool,
    mut cur: Option<&(dyn std::error::Error + 'static)>,
) -> bool {
    let mut has_explicit_tls_error = false;
    let mut has_socket_drop = false;
    let mut saw_tls_io_other_wrapper = false;
    let mut has_wrapped_tls_socket_drop = false;

    while let Some(source) = cur {
        if source.is::<SsrfBlockedError>() {
            return false;
        }
        if let Some(io_err) = source.downcast_ref::<std::io::Error>() {
            match io_err.kind() {
                std::io::ErrorKind::PermissionDenied
                | std::io::ErrorKind::NotFound
                | std::io::ErrorKind::ConnectionRefused
                | std::io::ErrorKind::HostUnreachable
                | std::io::ErrorKind::NetworkUnreachable
                | std::io::ErrorKind::AddrNotAvailable
                | std::io::ErrorKind::TimedOut => return false,
                std::io::ErrorKind::ConnectionReset
                | std::io::ErrorKind::ConnectionAborted
                | std::io::ErrorKind::UnexpectedEof
                | std::io::ErrorKind::BrokenPipe => {
                    has_socket_drop = true;
                    if saw_tls_io_other_wrapper {
                        has_wrapped_tls_socket_drop = true;
                    }
                }
                std::io::ErrorKind::Other
                    if io_err
                        .source()
                        .is_some_and(<dyn std::error::Error + 'static>::is::<std::io::Error>) =>
                {
                    // `hyper-rustls` wraps `tokio_rustls::TlsConnector::connect` I/O errors via
                    // `io::Error::other`, distinguishing HTTPS TLS handshake resets from plain
                    // HTTP connects even when `reqwest`'s `FollowRedirect` retains the initial
                    // `http://` URL on `err.url()`.
                    saw_tls_io_other_wrapper = true;
                }
                _ => {}
            }
        }

        let msg = source.to_string().to_ascii_lowercase();
        if is_tls_certificate_error_message(&msg) {
            return false;
        }
        if is_tls_handshake_error_message(&msg) {
            has_explicit_tls_error = true;
        } else if msg.contains("unexpected eof") || msg.contains("connection reset") {
            has_socket_drop = true;
        }

        cur = source.source();
    }

    has_explicit_tls_error || has_wrapped_tls_socket_drop || (targets_https && has_socket_drop)
}

/// Returns `true` when a primary `rustls` connect failure on a public HTTPS GET looks like a
/// legacy TLS 1.2 handshake incompatibility (e.g. IIS 8.5 CBC-only reset or fatal handshake alert)
/// and is safe to retry once via `legacy_tls_client` (`native-tls`, TLS 1.2+).
///
/// Never triggers on certificate verification failures, SSRF/DNS blocks, redirects, timeouts,
/// HTTP status errors, DNS NXDOMAIN, connection refused, unreachable host/network, or non-HTTPS
/// requests.
#[must_use]
fn should_retry_with_legacy_tls(url: &Url, err: &reqwest::Error) -> bool {
    if err.is_redirect()
        || err.is_builder()
        || err.is_timeout()
        || err.is_dns()
        || err.status().is_some()
        || !err.is_connect()
    {
        return false;
    }

    let targets_https = url.scheme().eq_ignore_ascii_case("https")
        || err.url().is_some_and(|u| u.scheme().eq_ignore_ascii_case("https"));

    classify_tls_error_chain(targets_https, err.source())
}

fn extract_content_type(headers: &reqwest::header::HeaderMap) -> Option<String> {
    headers
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

/// Joins all HTTP `Content-Encoding` response headers in wire order per RFC 9110 §5.3, trimming
/// entries and skipping blank values. Preserves non-UTF-8 bytes lossily so malformed headers are
/// never silently treated as `identity`.
#[must_use]
pub fn extract_content_encoding(headers: &reqwest::header::HeaderMap) -> Option<String> {
    let mut joined = String::new();
    for value in headers.get_all(reqwest::header::CONTENT_ENCODING) {
        if let Ok(raw) = value.to_str() {
            let trimmed = raw.trim();
            if trimmed.is_empty() {
                continue;
            }
            if !joined.is_empty() {
                joined.push_str(", ");
            }
            joined.push_str(trimmed);
        } else {
            if !joined.is_empty() {
                joined.push_str(", ");
            }
            joined.push_str(&String::from_utf8_lossy(value.as_bytes()));
        }
    }
    (!joined.is_empty()).then_some(joined)
}

fn has_non_identity_content_encoding(content_encoding: Option<&str>) -> bool {
    content_encoding.is_some_and(|raw| {
        raw.split(',')
            .map(str::trim)
            .any(|token| !token.is_empty() && !token.eq_ignore_ascii_case("identity"))
    })
}

fn map_http_body_error(err: HttpBodyError) -> HttpFetchError {
    match err {
        HttpBodyError::ResponseTooLarge { max_bytes } => {
            HttpFetchError::BodyLimitExceeded { max_bytes }
        }
        HttpBodyError::UnsupportedEncoding { encoding } => {
            HttpFetchError::UnsupportedContentEncoding { encoding }
        }
        HttpBodyError::TooManyEncodings { .. } | HttpBodyError::InvalidCompressedStream { .. } => {
            HttpFetchError::DecompressionFailed { reason: err.to_string() }
        }
    }
}

fn validate_content_encoding_header(content_encoding: Option<&str>) -> Result<(), HttpFetchError> {
    roche_core::http_body::validate_content_encoding(content_encoding).map_err(map_http_body_error)
}

impl SafeHttpClient {
    pub fn new(timeout: Duration) -> Result<Self, HttpFetchError> {
        Self::build_client(timeout, DEFAULT_USER_AGENT, DEFAULT_ACCEPT, true)
    }

    pub fn new_no_redirect(timeout: Duration) -> Result<Self, HttpFetchError> {
        Self::build_client(timeout, DEFAULT_USER_AGENT, DEFAULT_ACCEPT, false)
    }

    pub fn new_json_api(timeout: Duration, user_agent: &str) -> Result<Self, HttpFetchError> {
        Self::build_client(timeout, user_agent, "application/json", true)
    }

    /// Returns a lightweight clone sharing the same underlying `reqwest` connection pools (and
    /// lazy legacy-TLS initializer) with a different per-request timeout.
    #[must_use]
    pub fn with_timeout(&self, timeout: Duration) -> Self {
        Self {
            client: self.client.clone(),
            fallback_clients: self.fallback_clients.clone(),
            timeout,
            redirects_enabled: self.redirects_enabled,
        }
    }

    fn build_client(
        timeout: Duration,
        user_agent: &str,
        accept: &'static str,
        redirects_enabled: bool,
    ) -> Result<Self, HttpFetchError> {
        let mut default_headers = reqwest::header::HeaderMap::new();
        default_headers
            .insert(reqwest::header::ACCEPT, reqwest::header::HeaderValue::from_static(accept));
        default_headers.insert(
            reqwest::header::ACCEPT_ENCODING,
            reqwest::header::HeaderValue::from_static(DEFAULT_ACCEPT_ENCODING),
        );
        default_headers.insert(
            reqwest::header::ACCEPT_LANGUAGE,
            reqwest::header::HeaderValue::from_static("en-US,en;q=0.9"),
        );

        let client = Self::build_reqwest_client(
            timeout,
            user_agent,
            default_headers.clone(),
            redirects_enabled,
            TlsBackendChoice::Rustls,
        )?;
        let fallback_clients = redirects_enabled.then(|| {
            Arc::new(FallbackClients {
                legacy_tls_client: OnceLock::new(),
                no_redirect_client: OnceLock::new(),
                no_redirect_legacy_tls_client: OnceLock::new(),
                config: LegacyTlsConfig {
                    timeout,
                    user_agent: user_agent.to_owned(),
                    default_headers,
                    redirects_enabled,
                },
            })
        });
        Ok(Self { client, fallback_clients, timeout, redirects_enabled })
    }

    fn build_reqwest_client(
        timeout: Duration,
        user_agent: &str,
        default_headers: reqwest::header::HeaderMap,
        redirects_enabled: bool,
        tls_backend: TlsBackendChoice,
    ) -> Result<reqwest::Client, HttpFetchError> {
        let redirect_policy = if redirects_enabled {
            Self::redirect_policy()
        } else {
            reqwest::redirect::Policy::none()
        };
        let builder = reqwest::Client::builder();
        let builder = match tls_backend {
            TlsBackendChoice::Rustls => builder.tls_backend_rustls(),
            TlsBackendChoice::LegacyNativeTls => builder.tls_backend_native(),
        };
        let client = builder
            .tls_version_min(reqwest::tls::Version::TLS_1_2)
            .no_proxy()
            .timeout(timeout)
            .dns_resolver(Arc::new(SafeDnsResolver))
            .redirect(redirect_policy)
            .default_headers(default_headers)
            .user_agent(user_agent)
            .build()?;
        Ok(client)
    }

    fn get_or_init_legacy_tls_client(&self) -> Option<reqwest::Client> {
        let fb = self.fallback_clients.as_ref()?;
        let cfg = &fb.config;
        let res = fb.legacy_tls_client.get_or_init(|| {
            Self::build_reqwest_client(
                cfg.timeout,
                &cfg.user_agent,
                cfg.default_headers.clone(),
                cfg.redirects_enabled,
                TlsBackendChoice::LegacyNativeTls,
            )
            .map_err(|err| err.to_string())
        });
        match res {
            Ok(client) => Some(client.clone()),
            Err(reason) => {
                tracing::warn!(
                    error = %reason,
                    "Failed to initialize legacy TLS 1.2 fallback client; keeping primary rustls error"
                );
                None
            }
        }
    }

    async fn send_public_get_with_legacy_tls_fallback<F>(
        &self,
        url: &Url,
        build_req: F,
    ) -> Result<reqwest::Response, HttpFetchError>
    where
        F: Fn(&reqwest::Client) -> reqwest::RequestBuilder,
    {
        match build_req(&self.client).send().await {
            Ok(response) => Ok(response),
            Err(err) if should_retry_with_legacy_tls(url, &err) => {
                let Some(legacy_client) = self.get_or_init_legacy_tls_client() else {
                    return Err(err.into());
                };
                tracing::debug!(
                    url = %url,
                    error = %err,
                    "Primary rustls TLS handshake failed; retrying public GET via legacy TLS 1.2 fallback"
                );
                Ok(build_req(&legacy_client).send().await?)
            }
            Err(err) => Err(err.into()),
        }
    }

    #[cfg(test)]
    fn reject_live_test_ip_literal(url: &Url) -> Result<(), HttpFetchError> {
        if matches!(url.host(), Some(url::Host::Ipv4(_) | url::Host::Ipv6(_))) {
            return Err(HttpFetchError::OfflineModeBlocked { url: url.to_string() });
        }
        Ok(())
    }

    pub async fn fetch_pdf_bytes(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<Vec<u8>, HttpFetchError> {
        Ok(self.fetch_bytes_with_validation(url, max_bytes, FetchValidation::PdfMagic).await?.bytes)
    }

    pub async fn fetch_epub_bytes(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<Vec<u8>, HttpFetchError> {
        Ok(self
            .fetch_bytes_with_validation(url, max_bytes, FetchValidation::EpubMagic)
            .await?
            .bytes)
    }

    pub async fn fetch_text(&self, url: &Url, max_bytes: usize) -> Result<String, HttpFetchError> {
        let body = self.fetch_bytes_with_validation(url, max_bytes, FetchValidation::Raw).await?;
        Ok(roche_core::http_body::decode_xml_or_text_owned(
            body.bytes,
            body.content_type.as_deref(),
        ))
    }

    pub async fn fetch_json_text(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<String, HttpFetchError> {
        let body =
            self.fetch_bytes_with_validation(url, max_bytes, FetchValidation::JsonText).await?;
        Ok(String::from_utf8(body.bytes)
            .unwrap_or_else(|err| String::from_utf8_lossy(err.as_bytes()).into_owned()))
    }

    fn get_or_init_no_redirect_client(&self) -> Result<reqwest::Client, HttpFetchError> {
        if !self.redirects_enabled {
            return Ok(self.client.clone());
        }
        let Some(fb) = self.fallback_clients.as_ref() else {
            return Ok(self.client.clone());
        };
        let cfg = &fb.config;
        let res = fb.no_redirect_client.get_or_init(|| {
            Self::build_reqwest_client(
                cfg.timeout,
                &cfg.user_agent,
                cfg.default_headers.clone(),
                false,
                TlsBackendChoice::Rustls,
            )
            .map_err(|err| err.to_string())
        });
        match res {
            Ok(client) => Ok(client.clone()),
            Err(reason) => Err(HttpFetchError::RedirectFailed { reason: reason.clone() }),
        }
    }

    fn get_or_init_no_redirect_legacy_tls_client(&self) -> Option<reqwest::Client> {
        let fb = self.fallback_clients.as_ref()?;
        let cfg = &fb.config;
        let res = fb.no_redirect_legacy_tls_client.get_or_init(|| {
            Self::build_reqwest_client(
                cfg.timeout,
                &cfg.user_agent,
                cfg.default_headers.clone(),
                false,
                TlsBackendChoice::LegacyNativeTls,
            )
            .map_err(|err| err.to_string())
        });
        match res {
            Ok(client) => Some(client.clone()),
            Err(reason) => {
                tracing::warn!(
                    error = %reason,
                    "Failed to initialize no-redirect legacy TLS 1.2 fallback client; keeping primary rustls error"
                );
                None
            }
        }
    }

    async fn send_public_get_no_redirect_with_legacy_tls_fallback<F>(
        &self,
        primary_client: &reqwest::Client,
        url: &Url,
        build_req: F,
    ) -> Result<reqwest::Response, HttpFetchError>
    where
        F: Fn(&reqwest::Client) -> reqwest::RequestBuilder,
    {
        match build_req(primary_client).send().await {
            Ok(response) => Ok(response),
            Err(err) if should_retry_with_legacy_tls(url, &err) => {
                let Some(legacy_client) = self.get_or_init_no_redirect_legacy_tls_client() else {
                    return Err(err.into());
                };
                tracing::debug!(
                    url = %url,
                    error = %err,
                    "Primary rustls TLS handshake failed; retrying public GET hop via legacy TLS 1.2 fallback"
                );
                Ok(build_req(&legacy_client).send().await?)
            }
            Err(err) => Err(err.into()),
        }
    }

    pub async fn fetch_text_conditional(
        &self,
        url: &Url,
        max_bytes: usize,
        etag: Option<&str>,
        last_modified: Option<&str>,
    ) -> Result<ConditionalTextResponse, HttpFetchError> {
        validate_public_url(url)?;
        #[cfg(test)]
        Self::reject_live_test_ip_literal(url)?;
        let no_redirect_client = self.get_or_init_no_redirect_client()?;
        self.execute_conditional_text_fetch(
            &no_redirect_client,
            url,
            max_bytes,
            etag,
            last_modified,
            |next_url| {
                validate_public_url(next_url)?;
                #[cfg(test)]
                Self::reject_live_test_ip_literal(next_url)?;
                Ok(())
            },
        )
        .await
    }

    async fn execute_conditional_text_fetch<ValidateFn>(
        &self,
        no_redirect_client: &reqwest::Client,
        url: &Url,
        max_bytes: usize,
        etag: Option<&str>,
        last_modified: Option<&str>,
        validate_hop: ValidateFn,
    ) -> Result<ConditionalTextResponse, HttpFetchError>
    where
        ValidateFn: FnMut(&Url) -> Result<(), HttpFetchError>,
    {
        let mut conditional_headers = Vec::new();
        for (header_name, raw_val) in [
            (reqwest::header::IF_NONE_MATCH, etag),
            (reqwest::header::IF_MODIFIED_SINCE, last_modified),
        ] {
            if let Some(clean) = raw_val.map(str::trim).filter(|s| !s.is_empty())
                && let Ok(val) = reqwest::header::HeaderValue::from_str(clean)
            {
                conditional_headers.push((header_name, val));
            }
        }
        let sent_conditional = !conditional_headers.is_empty();
        let tracked = follow_get_redirects_tracking_permanent(
            url,
            self.redirects_enabled,
            self.timeout,
            |hop_url, hop_idx, hop_timeout| {
                let no_redirect_client = no_redirect_client.clone();
                let conditional_headers = conditional_headers.clone();
                async move {
                    self.send_public_get_no_redirect_with_legacy_tls_fallback(
                        &no_redirect_client,
                        &hop_url,
                        |client| {
                            let mut req = client.get(hop_url.clone()).timeout(hop_timeout);
                            if should_send_youtube_consent_cookie(&hop_url) {
                                req = req.header(
                                    reqwest::header::COOKIE,
                                    reqwest::header::HeaderValue::from_static(
                                        YOUTUBE_CONSENT_COOKIE,
                                    ),
                                );
                            }
                            // Only send conditional validators on the initial hop: never leak
                            // origin validators across hosts and never allow a `301 -> 304` to
                            // short-circuit without validating the redirected feed body.
                            if hop_idx == 0 {
                                for (name, val) in &conditional_headers {
                                    req = req.header(name.clone(), val.clone());
                                }
                            }
                            req
                        },
                    )
                    .await
                }
            },
            validate_hop,
        )
        .await?;
        let sent_conditional_on_final_hop = sent_conditional && tracked.redirect_count == 0;
        if sent_conditional_on_final_hop
            && tracked.response.status() == reqwest::StatusCode::NOT_MODIFIED
        {
            return Ok(ConditionalTextResponse::NotModified);
        }
        let resp_etag = tracked
            .response
            .headers()
            .get(reqwest::header::ETAG)
            .and_then(|v| v.to_str().ok())
            .map(|s| s.trim().to_owned())
            .filter(|s| !s.is_empty() && s.len() <= 256);
        let resp_last_modified = tracked
            .response
            .headers()
            .get(reqwest::header::LAST_MODIFIED)
            .and_then(|v| v.to_str().ok())
            .map(|s| s.trim().to_owned())
            .filter(|s| !s.is_empty() && s.len() <= 256);
        let body = Self::read_validated_response_bytes(
            &tracked.final_url,
            tracked.response,
            max_bytes,
            FetchValidation::Raw,
        )
        .await?;
        Ok(ConditionalTextResponse::Modified {
            text: roche_core::http_body::decode_xml_or_text_owned(
                body.bytes,
                body.content_type.as_deref(),
            ),
            etag: resp_etag,
            last_modified: resp_last_modified,
            permanent_redirect_url: tracked.permanent_redirect_url,
        })
    }

    pub async fn fetch_html_text(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<String, HttpFetchError> {
        let body =
            self.fetch_bytes_with_validation(url, max_bytes, FetchValidation::HtmlText).await?;
        if is_valid_pdf_bytes(&body.bytes) || body.bytes.contains(&0) {
            return Err(HttpFetchError::BinaryHtmlResponse { url: url.to_string() });
        }
        Ok(roche_core::http_body::decode_xml_or_text_owned(
            body.bytes,
            body.content_type.as_deref(),
        ))
    }

    fn build_identity_get_request(
        &self,
        client: &reqwest::Client,
        url: &Url,
        accept: &'static str,
    ) -> reqwest::RequestBuilder {
        client
            .get(url.clone())
            .timeout(self.timeout)
            .header(reqwest::header::ACCEPT, reqwest::header::HeaderValue::from_static(accept))
            .header(
                reqwest::header::ACCEPT_ENCODING,
                reqwest::header::HeaderValue::from_static("identity"),
            )
    }

    fn build_html_head_prefix_request(
        &self,
        client: &reqwest::Client,
        url: &Url,
    ) -> reqwest::RequestBuilder {
        self.build_identity_get_request(client, url, HTML_HEAD_PREFIX_ACCEPT)
    }

    async fn read_html_head_prefix_response(
        mut response: reqwest::Response,
        max_bytes: usize,
    ) -> Result<Option<HtmlHeadPrefix>, HttpFetchError> {
        Self::check_response_status(&response)?;

        let final_url = response.url().clone();
        let content_type = extract_content_type(response.headers());
        let mime_essence = content_type
            .as_deref()
            .map(|ct| ct.split(';').next().unwrap_or("").trim().to_ascii_lowercase())
            .filter(|m| !m.is_empty());
        let missing_content_type = mime_essence.is_none();
        if let Some(mime) = mime_essence.as_deref()
            && !matches!(mime, "text/html" | "application/xhtml+xml")
        {
            return Ok(None);
        }

        let content_encoding = extract_content_encoding(response.headers());
        validate_content_encoding_header(content_encoding.as_deref())?;
        if max_bytes == 0 {
            return Ok(None);
        }

        let is_identity = !has_non_identity_content_encoding(content_encoding.as_deref());
        let mut wire_bytes = Vec::with_capacity(max_bytes.min(16 * 1024));
        let mut head_scanner = HeadEndScanner::default();
        while wire_bytes.len() < max_bytes {
            let Some(chunk) = response.chunk().await? else {
                break;
            };
            let remaining = max_bytes - wire_bytes.len();
            let take = chunk.len().min(remaining);
            let prev_len = wire_bytes.len();
            wire_bytes.extend_from_slice(&chunk[..take]);
            if is_identity {
                if wire_bytes.len() >= 5 && is_valid_pdf_bytes(&wire_bytes) {
                    return Ok(None);
                }
                if missing_content_type && prev_len < 12 && looks_like_binary_payload(&wire_bytes) {
                    return Ok(None);
                }
                if head_scanner.feed(&chunk[..take]).is_some() {
                    break;
                }
            }
        }

        if wire_bytes.is_empty() {
            return Ok(None);
        }

        let html = if missing_content_type && !is_identity {
            let decoded_bytes = roche_core::http_body::decompress_http_body_prefix(
                &wire_bytes,
                content_encoding.as_deref(),
                max_bytes,
            )
            .map_err(map_http_body_error)?;
            if looks_like_binary_payload(&decoded_bytes) {
                return Ok(None);
            }
            roche_core::http_body::decode_http_text_prefix(
                &decoded_bytes,
                None,
                content_type.as_deref(),
                max_bytes,
            )
            .map_err(map_http_body_error)?
        } else {
            roche_core::http_body::decode_http_text_prefix(
                &wire_bytes,
                content_encoding.as_deref(),
                content_type.as_deref(),
                max_bytes,
            )
            .map_err(map_http_body_error)?
        };
        if html.trim().is_empty() || is_valid_pdf_bytes(html.as_bytes()) {
            return Ok(None);
        }
        Ok(Some(HtmlHeadPrefix { html, final_url }))
    }

    /// Streams at most `max_bytes` of an HTML page's leading `<head>` prefix with full SSRF,
    /// DNS-pinning, redirect, no-cookie, and legacy-TLS-fallback protections.
    ///
    /// Returns `Ok(None)` without reading the body when the upstream responds with a non-HTML
    /// `Content-Type` (e.g. `application/pdf`, `image/*`, `application/json`) or an obvious binary
    /// payload when `Content-Type` is omitted. Stops reading early as soon as `</head>` is
    /// observed on uncompressed responses and decodes truncated compressed prefixes gracefully
    /// when origins ignore `Accept-Encoding: identity`.
    pub async fn fetch_html_head_prefix(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<Option<HtmlHeadPrefix>, HttpFetchError> {
        validate_public_url(url)?;
        #[cfg(test)]
        Self::reject_live_test_ip_literal(url)?;
        let response = self
            .send_public_get_with_legacy_tls_fallback(url, |client| {
                self.build_html_head_prefix_request(client, url)
            })
            .await?;
        Self::read_html_head_prefix_response(response, max_bytes).await
    }

    fn build_favicon_probe_request(
        &self,
        client: &reqwest::Client,
        url: &Url,
    ) -> reqwest::RequestBuilder {
        self.build_identity_get_request(client, url, FAVICON_PROBE_ACCEPT)
    }

    async fn inspect_favicon_response(
        mut response: reqwest::Response,
    ) -> Result<bool, HttpFetchError> {
        const FAVICON_SNIFF_BYTES: usize = 4_096;

        if !response.status().is_success() {
            return Ok(false);
        }
        let content_encoding = extract_content_encoding(response.headers());
        if has_non_identity_content_encoding(content_encoding.as_deref()) {
            return Ok(false);
        }
        let content_type = extract_content_type(response.headers());
        let mut prefix = Vec::with_capacity(FAVICON_SNIFF_BYTES.min(1024));
        while prefix.len() < FAVICON_SNIFF_BYTES {
            let Some(chunk) = response.chunk().await? else {
                break;
            };
            let remaining = FAVICON_SNIFF_BYTES - prefix.len();
            let take = chunk.len().min(remaining);
            prefix.extend_from_slice(&chunk[..take]);
        }
        Ok(is_valid_favicon_response(content_type.as_deref(), &prefix))
    }

    /// Probes a candidate favicon URL using SSRF-safe GET, verifying an HTTP 2xx response
    /// with a valid image/SVG Content-Type and non-empty image magic bytes (reading only a small
    /// prefix so large PNGs do not consume memory or fail size limits).
    pub async fn probe_favicon_image(&self, url: &Url) -> Result<bool, HttpFetchError> {
        validate_public_url(url)?;
        #[cfg(test)]
        Self::reject_live_test_ip_literal(url)?;
        let response = self
            .send_public_get_with_legacy_tls_fallback(url, |client| {
                self.build_favicon_probe_request(client, url)
            })
            .await?;
        Self::inspect_favicon_response(response).await
    }

    pub async fn post_json_text(
        &self,
        url: &Url,
        json_body: &str,
        max_bytes: usize,
    ) -> Result<String, HttpFetchError> {
        validate_public_url(url)?;
        #[cfg(test)]
        Self::reject_live_test_ip_literal(url)?;
        let mut req = self
            .client
            .post(url.clone())
            .timeout(self.timeout)
            .header(
                reqwest::header::CONTENT_TYPE,
                reqwest::header::HeaderValue::from_static("application/json"),
            )
            .header(
                reqwest::header::ACCEPT,
                reqwest::header::HeaderValue::from_static("application/json"),
            );
        if should_send_youtube_consent_cookie(url) {
            req = req.header(
                reqwest::header::COOKIE,
                reqwest::header::HeaderValue::from_static(YOUTUBE_CONSENT_COOKIE),
            );
        }
        let response = req.body(json_body.to_owned()).send().await?;
        let body =
            Self::read_validated_response_bytes(url, response, max_bytes, FetchValidation::Raw)
                .await?;
        Ok(String::from_utf8(body.bytes)
            .unwrap_or_else(|err| String::from_utf8_lossy(err.as_bytes()).into_owned()))
    }

    pub async fn post_form_text_with_status(
        &self,
        url: &str,
        form: &[(&str, &str)],
        extra_headers: &[(&str, &str)],
    ) -> Result<(u16, String), HttpFetchError> {
        const MAX_FORM_RESPONSE_BYTES: usize = 1024 * 1024;

        if self.redirects_enabled {
            return Err(HttpFetchError::BlockedUrl(SsrfBlockedError(
                "Form POST requires a no-redirect SafeHttpClient".to_owned(),
            )));
        }

        let parsed = Url::parse(url.trim()).map_err(|err| {
            HttpFetchError::BlockedUrl(SsrfBlockedError(format!("Invalid URL: {err}")))
        })?;
        validate_public_url(&parsed)?;
        #[cfg(test)]
        Self::reject_live_test_ip_literal(&parsed)?;

        let encoded_body = url::form_urlencoded::Serializer::new(String::new())
            .extend_pairs(form.iter().copied())
            .finish();

        let mut req = self
            .client
            .post(parsed)
            .timeout(self.timeout)
            .header(
                reqwest::header::CONTENT_TYPE,
                reqwest::header::HeaderValue::from_static("application/x-www-form-urlencoded"),
            )
            .header(
                reqwest::header::ACCEPT_ENCODING,
                reqwest::header::HeaderValue::from_static("identity"),
            );
        for &(name, value) in extra_headers {
            let header_name = name
                .parse::<reqwest::header::HeaderName>()
                .map_err(|_| HttpFetchError::InvalidHeader { name: name.to_owned() })?;
            let header_value = reqwest::header::HeaderValue::from_str(value)
                .map_err(|_| HttpFetchError::InvalidHeader { name: name.to_owned() })?;
            req = req.header(header_name, header_value);
        }

        let response = req.body(encoded_body).send().await?;
        let status = response.status().as_u16();
        let content_encoding = extract_content_encoding(response.headers());
        validate_content_encoding_header(content_encoding.as_deref())?;
        let wire_bytes = read_bounded_response_bytes(response, MAX_FORM_RESPONSE_BYTES).await?;
        let buffer = if wire_bytes.is_empty() {
            Vec::new()
        } else {
            roche_core::http_body::decompress_http_body_owned(
                wire_bytes,
                content_encoding.as_deref(),
                MAX_FORM_RESPONSE_BYTES,
            )
            .map_err(map_http_body_error)?
        };

        Ok((
            status,
            String::from_utf8(buffer)
                .unwrap_or_else(|err| String::from_utf8_lossy(err.as_bytes()).into_owned()),
        ))
    }

    fn build_public_get_request(
        &self,
        client: &reqwest::Client,
        url: &Url,
        validation: FetchValidation,
    ) -> reqwest::RequestBuilder {
        let mut req = client.get(url.clone()).timeout(self.timeout);
        if should_send_youtube_consent_cookie(url) {
            req = req.header(
                reqwest::header::COOKIE,
                reqwest::header::HeaderValue::from_static(YOUTUBE_CONSENT_COOKIE),
            );
        }
        if validation == FetchValidation::JsonText {
            req = req.header(
                reqwest::header::ACCEPT,
                reqwest::header::HeaderValue::from_static(JSON_ACCEPT),
            );
        }
        if validation == FetchValidation::HtmlText {
            req = req.header(
                reqwest::header::ACCEPT,
                reqwest::header::HeaderValue::from_static(HTML_ACCEPT),
            );
        }
        if matches!(validation, FetchValidation::PdfMagic | FetchValidation::EpubMagic) {
            req = req.header(
                reqwest::header::ACCEPT_ENCODING,
                reqwest::header::HeaderValue::from_static("identity"),
            );
        }
        req
    }

    async fn fetch_bytes_with_validation(
        &self,
        url: &Url,
        max_bytes: usize,
        validation: FetchValidation,
    ) -> Result<FetchedResponseBody, HttpFetchError> {
        validate_public_url(url)?;
        #[cfg(test)]
        Self::reject_live_test_ip_literal(url)?;
        let response = self
            .send_public_get_with_legacy_tls_fallback(url, |client| {
                self.build_public_get_request(client, url, validation)
            })
            .await?;
        Self::read_validated_response_bytes(url, response, max_bytes, validation).await
    }

    fn check_response_status(response: &reqwest::Response) -> Result<(), HttpFetchError> {
        let response_status = response.status();
        if !response_status.is_success() {
            if let Some(provider) = roche_core::fetch_error::detect_bot_challenge_provider(
                response_status.as_u16(),
                response
                    .headers()
                    .iter()
                    .filter_map(|(k, v)| v.to_str().ok().map(|val| (k.as_str(), val))),
            ) {
                return Err(HttpFetchError::BotChallenge {
                    status: response_status,
                    provider: Some(provider.to_owned()),
                });
            }
            return Err(HttpFetchError::HttpStatus { status: response_status });
        }
        Ok(())
    }

    async fn read_validated_response_bytes(
        url: &Url,
        response: reqwest::Response,
        max_bytes: usize,
        validation: FetchValidation,
    ) -> Result<FetchedResponseBody, HttpFetchError> {
        Self::check_response_status(&response)?;
        let content_type = extract_content_type(response.headers());
        if validation == FetchValidation::HtmlText
            && let Some(ct_str) = content_type.as_deref()
        {
            let mime = ct_str.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
            if !mime.is_empty()
                && !matches!(mime.as_str(), "text/html" | "application/xhtml+xml" | "text/plain")
            {
                return Err(HttpFetchError::DisallowedContentType { url: url.to_string(), mime });
            }
        }

        let content_encoding = extract_content_encoding(response.headers());
        validate_content_encoding_header(content_encoding.as_deref())?;

        let require_pdf_magic = validation == FetchValidation::PdfMagic;
        let require_epub_magic = validation == FetchValidation::EpubMagic;
        let identity_encoded = !has_non_identity_content_encoding(content_encoding.as_deref());
        let check_pdf_prefix_during_stream = require_pdf_magic && identity_encoded;
        let check_epub_prefix_during_stream = require_epub_magic && identity_encoded;
        let mut checked_prefix_magic = false;
        let wire_bytes = read_bounded_response_bytes_with(response, max_bytes, |buf| {
            if check_pdf_prefix_during_stream && !checked_prefix_magic && buf.len() >= 5 {
                if !is_valid_pdf_bytes(buf) {
                    return Err(HttpFetchError::InvalidPdfMagic { url: url.to_string() });
                }
                checked_prefix_magic = true;
            } else if check_epub_prefix_during_stream && !checked_prefix_magic && buf.len() >= 4 {
                if &buf[..4] != b"PK\x03\x04" {
                    return Err(HttpFetchError::InvalidEpubMagic { url: url.to_string() });
                }
                checked_prefix_magic = true;
            }
            Ok(())
        })
        .await?;

        let buffer = if wire_bytes.is_empty() {
            Vec::new()
        } else {
            roche_core::http_body::decompress_http_body_owned(
                wire_bytes,
                content_encoding.as_deref(),
                max_bytes,
            )
            .map_err(map_http_body_error)?
        };

        if require_pdf_magic && !is_valid_pdf_bytes(&buffer) {
            return Err(HttpFetchError::InvalidPdfMagic { url: url.to_string() });
        }
        let buffer = if require_epub_magic {
            let (checked_buf, is_valid) = tokio::task::spawn_blocking(move || {
                let valid = roche_core::classify::is_valid_epub_bytes(&buffer);
                (buffer, valid)
            })
            .await
            .map_err(|_| HttpFetchError::InvalidEpubMagic { url: url.to_string() })?;
            if !is_valid {
                return Err(HttpFetchError::InvalidEpubMagic { url: url.to_string() });
            }
            checked_buf
        } else {
            buffer
        };
        Ok(FetchedResponseBody { bytes: buffer, content_type })
    }

    fn redirect_policy() -> reqwest::redirect::Policy {
        reqwest::redirect::Policy::custom(|attempt| {
            if attempt.previous().len() >= MAX_REDIRECT_HOPS {
                return attempt.error("Too many redirects");
            }
            if let Err(err) = validate_public_url(attempt.url()) {
                return attempt.error(err);
            }
            attempt.follow()
        })
    }
}

#[derive(Debug)]
struct TrackedRedirectResponse {
    response: reqwest::Response,
    final_url: Url,
    redirect_count: usize,
    permanent_redirect_url: Option<Url>,
}

async fn follow_get_redirects_tracking_permanent<SendFut, SendFn, ValidateFn>(
    initial_url: &Url,
    redirects_enabled: bool,
    timeout: Duration,
    mut send_hop: SendFn,
    mut validate_hop: ValidateFn,
) -> Result<TrackedRedirectResponse, HttpFetchError>
where
    SendFn: FnMut(Url, usize, Duration) -> SendFut,
    SendFut: Future<Output = Result<reqwest::Response, HttpFetchError>>,
    ValidateFn: FnMut(&Url) -> Result<(), HttpFetchError>,
{
    let deadline = tokio::time::Instant::now() + timeout;
    let mut current_url = initial_url.clone();
    let mut redirect_count = 0usize;
    let mut all_permanent = true;

    loop {
        let Some(hop_timeout) =
            deadline.checked_duration_since(tokio::time::Instant::now()).filter(|d| !d.is_zero())
        else {
            return Err(HttpFetchError::TimedOut);
        };
        let response = send_hop(current_url.clone(), redirect_count, hop_timeout).await?;
        let status = response.status();
        let is_redirect = matches!(
            status,
            reqwest::StatusCode::MOVED_PERMANENTLY
                | reqwest::StatusCode::FOUND
                | reqwest::StatusCode::SEE_OTHER
                | reqwest::StatusCode::TEMPORARY_REDIRECT
                | reqwest::StatusCode::PERMANENT_REDIRECT
        );
        if !redirects_enabled || !is_redirect {
            let permanent_redirect_url =
                (redirect_count > 0 && all_permanent && current_url != *initial_url)
                    .then(|| current_url.clone());
            return Ok(TrackedRedirectResponse {
                response,
                final_url: current_url,
                redirect_count,
                permanent_redirect_url,
            });
        }

        let Some(raw_location) = response.headers().get(reqwest::header::LOCATION) else {
            return Ok(TrackedRedirectResponse {
                response,
                final_url: current_url,
                redirect_count,
                permanent_redirect_url: None,
            });
        };
        if redirect_count >= MAX_REDIRECT_HOPS {
            return Err(HttpFetchError::RedirectFailed { reason: "Too many redirects".to_owned() });
        }
        let Ok(location_str) = raw_location.to_str() else {
            return Err(HttpFetchError::RedirectFailed {
                reason: "Invalid non-UTF-8 Location header".to_owned(),
            });
        };
        let trimmed_location = location_str.trim();
        if trimmed_location.is_empty() {
            return Err(HttpFetchError::RedirectFailed {
                reason: "Empty redirect Location header".to_owned(),
            });
        }
        let mut next_url = current_url.join(trimmed_location).map_err(|_| {
            HttpFetchError::RedirectFailed { reason: "Invalid redirect Location URL".to_owned() }
        })?;
        next_url.set_fragment(None);
        validate_hop(&next_url)?;

        let is_permanent_hop = matches!(
            status,
            reqwest::StatusCode::MOVED_PERMANENTLY | reqwest::StatusCode::PERMANENT_REDIRECT
        );
        all_permanent &= is_permanent_hop;
        redirect_count += 1;
        current_url = next_url;
    }
}

/// Validates an HTTP 2xx favicon probe response by inspecting its `Content-Type` header and
/// leading response bytes.
#[must_use]
pub fn is_valid_favicon_response(content_type: Option<&str>, body_prefix: &[u8]) -> bool {
    roche_core::feeds::is_valid_favicon_response(content_type, body_prefix, true)
}

async fn read_bounded_response_bytes_with<F>(
    mut response: reqwest::Response,
    max_bytes: usize,
    mut on_chunk: F,
) -> Result<Vec<u8>, HttpFetchError>
where
    F: FnMut(&[u8]) -> Result<(), HttpFetchError>,
{
    if let Some(len) = response.content_length()
        && usize::try_from(len).unwrap_or(usize::MAX) > max_bytes
    {
        return Err(HttpFetchError::ContentLengthExceeded { actual: len, max_bytes });
    }

    let mut buffer = Vec::new();
    while let Some(chunk) = response.chunk().await? {
        if buffer.len().saturating_add(chunk.len()) > max_bytes {
            return Err(HttpFetchError::BodyLimitExceeded { max_bytes });
        }
        buffer.extend_from_slice(&chunk);
        on_chunk(&buffer)?;
    }
    Ok(buffer)
}

/// Streams a `reqwest::Response` body into memory while enforcing a hard `max_bytes` ceiling
/// via both the `Content-Length` pre-check and incremental chunk accounting.
pub async fn read_bounded_response_bytes(
    response: reqwest::Response,
    max_bytes: usize,
) -> Result<Vec<u8>, HttpFetchError> {
    read_bounded_response_bytes_with(response, max_bytes, |_| Ok(())).await
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use reqwest::StatusCode;

    use super::*;

    #[test]
    fn test_decode_xml_or_text_bytes_handles_utf16_bom_and_encoding_prolog() {
        let raw_xml = r#"<?xml version="1.0" encoding="utf-16"?><rss version="2.0"><channel><title>Petzold</title></channel></rss>"#;
        let mut utf16le = vec![0xFF, 0xFE];
        for unit in raw_xml.encode_utf16() {
            utf16le.extend_from_slice(&unit.to_le_bytes());
        }
        let decoded = roche_core::http_body::decode_xml_or_text_owned(utf16le, None);
        assert!(decoded.starts_with(r#"<?xml version="1.0" encoding="UTF-8"?>"#));
        assert!(decoded.contains("<title>Petzold</title>"));
    }

    #[test]
    fn test_decode_xml_or_text_bytes_handles_iso_8859_1_windows_1252_and_html_meta() {
        // Declared ISO-8859-1 XML feed with café (0xE9) and em-dash (0x97 in Windows-1252)
        let mut latin1_xml =
            b"<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><rss><title>Caf".to_vec();
        latin1_xml.push(0xE9);
        latin1_xml.extend_from_slice(b" ");
        latin1_xml.push(0x97);
        latin1_xml.extend_from_slice(b" News</title></rss>");
        let decoded_xml = roche_core::http_body::decode_xml_or_text_owned(latin1_xml, None);
        assert!(decoded_xml.starts_with(r#"<?xml version="1.0" encoding="UTF-8"?>"#));
        assert!(decoded_xml.contains("<title>Café — News</title>"), "got: {decoded_xml}");

        // HTML with <meta charset="windows-1252"> and trademark (0x99) + curly quote (0x92)
        let mut win1252_html =
            b"<!doctype html><html><head><meta charset=\"windows-1252\"></head><body>Roche"
                .to_vec();
        win1252_html.push(0x99);
        win1252_html.extend_from_slice(b" it");
        win1252_html.push(0x92);
        win1252_html.extend_from_slice(b"s live</body></html>");
        let decoded_html = roche_core::http_body::decode_xml_or_text_owned(win1252_html, None);
        assert!(decoded_html.contains("Roche™ it’s live"), "got: {decoded_html}");

        // Undeclared non-UTF-8 bytes fall back to Windows-1252 rather than U+FFFD
        let undeclared = b"Bj\xF6rk \x97 Post";
        assert_eq!(
            roche_core::http_body::decode_xml_or_text_owned(undeclared.to_vec(), None),
            "Björk — Post"
        );
    }

    #[test]
    fn test_decode_xml_or_text_bytes_html_meta_prescan_hardening() {
        // 1. Valid UTF-8 HTML with charset=... inside a description meta tag stays UTF-8.
        let desc_html = "<!doctype html><html><head><meta name=\"description\" content=\"Why charset=iso-8859-1 fails\"></head><body>Café — résumé</body></html>";
        let decoded_desc =
            roche_core::http_body::decode_xml_or_text_owned(desc_html.as_bytes().to_vec(), None);
        assert!(decoded_desc.contains("Café — résumé"), "got: {decoded_desc}");

        // 2. Non-charset attrs, <metadata>, HTML comments, and body <meta> tags are ignored.
        let decoys_html = concat!(
            "<!doctype html><html><head>",
            "<meta data-charset=\"latin1\">",
            "<metadata charset=\"latin1\">",
            "<!-- <meta charset=\"latin1\"> -->",
            "</head><body>",
            "<meta charset=\"latin1\">",
            "Café — résumé",
            "</body></html>",
        );
        let decoded_decoys =
            roche_core::http_body::decode_xml_or_text_owned(decoys_html.as_bytes().to_vec(), None);
        assert!(decoded_decoys.contains("Café — résumé"), "got: {decoded_decoys}");

        // 3. Valid UTF-8 HTML declaring <meta charset="utf-16"> is remapped to UTF-8.
        let utf16_meta_html = "<!doctype html><html><head><meta charset=\"utf-16\"></head><body>Café — résumé</body></html>";
        let decoded_utf16_meta = roche_core::http_body::decode_xml_or_text_owned(
            utf16_meta_html.as_bytes().to_vec(),
            None,
        );
        assert!(decoded_utf16_meta.contains("Café — résumé"), "got: {decoded_utf16_meta}");

        // 4. Windows-1252 HTML with http-equiv="Content-Type" decodes as Windows-1252.
        let mut http_equiv_html = b"<!doctype html><html><head><meta http-equiv=\"Content-Type\" content=\"text/html; charset=windows-1252\"></head><body>Caf".to_vec();
        http_equiv_html.push(0xE9);
        http_equiv_html.extend_from_slice(b" Roche");
        http_equiv_html.push(0x99);
        http_equiv_html.extend_from_slice(b" it");
        http_equiv_html.push(0x92);
        http_equiv_html.extend_from_slice(b"s live</body></html>");
        let decoded_http_equiv =
            roche_core::http_body::decode_xml_or_text_owned(http_equiv_html, None);
        assert!(decoded_http_equiv.contains("Café Roche™ it’s live"), "got: {decoded_http_equiv}");
    }

    #[test]
    fn test_http_fetch_error_retryability_and_pdf_classification() {
        assert!(
            HttpFetchError::HttpStatus { status: StatusCode::TOO_MANY_REQUESTS }.is_retryable()
        );
        assert!(HttpFetchError::HttpStatus { status: StatusCode::REQUEST_TIMEOUT }.is_retryable());
        assert!(
            HttpFetchError::HttpStatus { status: StatusCode::SERVICE_UNAVAILABLE }.is_retryable()
        );
        assert!(!HttpFetchError::HttpStatus { status: StatusCode::NOT_FOUND }.is_retryable());
        assert!(!HttpFetchError::HttpStatus { status: StatusCode::FORBIDDEN }.is_retryable());
        assert!(!HttpFetchError::HttpStatus { status: StatusCode::BAD_REQUEST }.is_retryable());
        assert!(
            !HttpFetchError::BlockedUrl(SsrfBlockedError("disallowed IP".to_owned()))
                .is_retryable()
        );
        assert!(!HttpFetchError::BodyLimitExceeded { max_bytes: 1024 }.is_retryable());
        assert!(
            !HttpFetchError::ContentLengthExceeded { actual: 2048, max_bytes: 1024 }.is_retryable()
        );
        assert!(
            !HttpFetchError::UnsupportedContentEncoding { encoding: "zstd".to_owned() }
                .is_retryable()
        );
        assert!(
            !HttpFetchError::DecompressionFailed { reason: "corrupt stream".to_owned() }
                .is_retryable()
        );

        let pdf_err = HttpFetchError::DisallowedContentType {
            url: "https://example.org/paper.pdf".to_owned(),
            mime: "application/pdf".to_owned(),
        };
        assert!(!pdf_err.is_retryable());
        assert!(pdf_err.is_pdf_content_type());

        let img_err = HttpFetchError::DisallowedContentType {
            url: "https://example.org/pic.png".to_owned(),
            mime: "image/png".to_owned(),
        };
        assert!(!img_err.is_pdf_content_type());
    }

    #[tokio::test]
    async fn test_http_fetch_error_transport_retryability_and_error_sanitization() {
        use tokio::io::AsyncWriteExt as _;

        use crate::util::url_guard::sanitize_upstream_error;

        struct FailingDnsResolver {
            kind: std::io::ErrorKind,
            msg: &'static str,
        }

        impl Resolve for FailingDnsResolver {
            fn resolve(&self, _name: Name) -> Resolving {
                let kind = self.kind;
                let msg = self.msg;
                Box::pin(async move {
                    Err(Box::new(std::io::Error::new(kind, msg))
                        as Box<dyn std::error::Error + Send + Sync>)
                })
            }
        }

        // 1. BlockedUrl preserves SsrfBlockedError in anyhow::Error::chain()
        let blocked = HttpFetchError::BlockedUrl(SsrfBlockedError("Private IP blocked".to_owned()));
        assert!(!blocked.is_retryable());
        assert_eq!(sanitize_upstream_error(&anyhow::Error::from(blocked)), "Private IP blocked");

        // 2. DNS PermissionDenied (SafeDnsResolver disallowed IP) is non-retryable and scrubbed
        let ssrf_dns_client = reqwest::Client::builder()
            .no_proxy()
            .dns_resolver(Arc::new(FailingDnsResolver {
                kind: std::io::ErrorKind::PermissionDenied,
                msg: "Host 'rebind.example' resolved to disallowed IP address 100.64.0.42",
            }))
            .build()
            .unwrap();
        let ssrf_dns_err = HttpFetchError::from(
            ssrf_dns_client.get("http://rebind.example/feed").send().await.unwrap_err(),
        );
        assert!(!ssrf_dns_err.is_retryable());
        let scrubbed_dns = sanitize_upstream_error(&anyhow::Error::from(ssrf_dns_err));
        assert!(!scrubbed_dns.contains("100.64.0.42"), "raw IP leaked: {scrubbed_dns}");
        assert_eq!(scrubbed_dns, "Upstream host resolved to a disallowed network address");

        // 3. Transient connect failure is retryable and sanitized via reqwest::Error source
        let conn_client = reqwest::Client::builder()
            .no_proxy()
            .dns_resolver(Arc::new(FailingDnsResolver {
                kind: std::io::ErrorKind::ConnectionRefused,
                msg: "temporary resolver connection refused",
            }))
            .build()
            .unwrap();
        let conn_err = HttpFetchError::from(
            conn_client.get("http://transient.example/feed").send().await.unwrap_err(),
        );
        assert!(conn_err.is_retryable());
        assert_eq!(
            sanitize_upstream_error(&anyhow::Error::from(conn_err)),
            "Unable to connect to upstream host"
        );

        // 4. Request timeout is retryable and sanitized as timeout
        let slow_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let slow_addr = slow_listener.local_addr().unwrap();
        let slow_task = tokio::spawn(async move {
            if let Ok((_stream, _)) = slow_listener.accept().await {
                tokio::time::sleep(Duration::from_secs(5)).await;
            }
        });
        let timeout_client = reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_millis(60))
            .build()
            .unwrap();
        let timeout_err = HttpFetchError::from(
            timeout_client.get(format!("http://{slow_addr}/slow")).send().await.unwrap_err(),
        );
        slow_task.abort();
        assert!(timeout_err.is_retryable());
        assert_eq!(
            sanitize_upstream_error(&anyhow::Error::from(timeout_err)),
            "Upstream request timed out"
        );

        // 5. Blocked redirect to private IP is non-retryable and never leaks redirect target URL
        let redir_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let redir_addr = redir_listener.local_addr().unwrap();
        let redir_task = tokio::spawn(async move {
            if let Ok((mut stream, _)) = redir_listener.accept().await {
                let mut buf = [0u8; 512];
                let _ = tokio::io::AsyncReadExt::read(&mut stream, &mut buf).await;
                let resp = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:9999/internal-secret\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                let _ = stream.write_all(resp.as_bytes()).await;
            }
        });
        let redir_client = reqwest::Client::builder()
            .no_proxy()
            .redirect(SafeHttpClient::redirect_policy())
            .build()
            .unwrap();
        let redir_err = HttpFetchError::from(
            redir_client.get(format!("http://{redir_addr}/start")).send().await.unwrap_err(),
        );
        let _ = redir_task.await;
        assert!(!redir_err.is_retryable());
        let scrubbed_redir = sanitize_upstream_error(&anyhow::Error::from(redir_err));
        assert!(
            !scrubbed_redir.contains("internal-secret") && !scrubbed_redir.contains("9999"),
            "redirect target URL leaked: {scrubbed_redir}"
        );
        assert_eq!(scrubbed_redir, "Upstream redirect blocked or exceeded redirect limit");
    }

    #[tokio::test]
    async fn test_unit_test_network_guards_block_external_dns_and_ip_literals() {
        let youtube =
            Url::parse("https://www.youtube.com/feeds/videos.xml?channel_id=UC1234567890").unwrap();
        let online_in_test = SafeHttpClient::new(Duration::from_secs(2)).unwrap();
        let resized_client = online_in_test.with_timeout(Duration::from_secs(3));

        // Legacy TLS client is lazily initialized and shared across `with_timeout` clones, and
        // completely disabled for no-redirect clients (form POSTs).
        assert!(
            online_in_test.fallback_clients.as_ref().unwrap().legacy_tls_client.get().is_none(),
            "legacy_tls_client must not initialize eagerly on SafeHttpClient::new"
        );
        assert!(Arc::ptr_eq(
            online_in_test.fallback_clients.as_ref().unwrap(),
            resized_client.fallback_clients.as_ref().unwrap(),
        ));
        assert!(
            SafeHttpClient::new_no_redirect(Duration::from_secs(2))
                .unwrap()
                .fallback_clients
                .is_none(),
            "new_no_redirect must disable legacy TLS fallback"
        );

        let dns_err = online_in_test.fetch_text(&youtube, 1024).await.unwrap_err();
        assert!(!dns_err.is_retryable());
        assert!(
            online_in_test.fallback_clients.as_ref().unwrap().legacy_tls_client.get().is_none(),
            "SafeDnsResolver block must never trigger or initialize legacy_tls_client"
        );
        if let HttpFetchError::Transport(ref req_err) = dns_err {
            assert!(
                !should_retry_with_legacy_tls(&youtube, req_err),
                "SafeDnsResolver PermissionDenied must never trigger legacy TLS fallback"
            );
        } else {
            panic!("expected Transport error from SafeDnsResolver, got: {dns_err:?}");
        }
        let dns_chain = format!("{:?}", anyhow::Error::from(dns_err));
        assert!(
            dns_chain.contains("Refused live DNS resolution"),
            "expected unit-test DNS guard error, got: {dns_chain}"
        );

        // Even when explicitly initialized, legacy_tls_client must also enforce SafeDnsResolver.
        let legacy_client = resized_client.get_or_init_legacy_tls_client().unwrap();
        let legacy_dns_err = legacy_client.get(youtube.clone()).send().await.unwrap_err();
        assert!(!should_retry_with_legacy_tls(&youtube, &legacy_dns_err));
        let legacy_chain = format!("{:?}", anyhow::Error::from(legacy_dns_err));
        assert!(
            legacy_chain.contains("Refused live DNS resolution"),
            "legacy_tls_client must also enforce SafeDnsResolver, got: {legacy_chain}"
        );

        let cond_err = online_in_test
            .fetch_text_conditional(&youtube, 1024, Some("\"etag\""), None)
            .await
            .unwrap_err();
        assert!(!cond_err.is_retryable());
        assert!(format!("{:?}", anyhow::Error::from(cond_err)).contains("Refused live DNS"));

        let favicon_err = online_in_test.probe_favicon_image(&youtube).await.unwrap_err();
        assert!(!favicon_err.is_retryable());
        assert!(format!("{:?}", anyhow::Error::from(favicon_err)).contains("Refused live DNS"));

        let loopback_ip_url = Url::parse("http://127.0.0.1/secret").unwrap();
        let ssrf_err = online_in_test.fetch_text(&loopback_ip_url, 1024).await.unwrap_err();
        assert!(
            matches!(ssrf_err, HttpFetchError::BlockedUrl(_)),
            "private IP must still classify as SSRF BlockedUrl, got: {ssrf_err:?}"
        );

        let public_ip_url = Url::parse("https://93.184.216.34/feed.xml").unwrap();
        let ip_err = online_in_test.fetch_text(&public_ip_url, 1024).await.unwrap_err();
        assert!(matches!(ip_err, HttpFetchError::OfflineModeBlocked { .. }));
        assert!(!ip_err.is_retryable());

        // Verify validate_resolved_addrs rejects empty, private, and non-global/local-use NAT64
        // IPs while allowing global IPs and RFC 6052 well-known NAT64 with global embedded IPv4.
        assert!(validate_resolved_addrs("empty.example", Vec::new()).is_err());
        assert!(
            validate_resolved_addrs("priv.example", vec!["127.0.0.1:0".parse().unwrap()]).is_err()
        );
        assert!(
            validate_resolved_addrs(
                "nat64-priv.example",
                vec!["[64:ff9b::127.0.0.1]:0".parse().unwrap()]
            )
            .is_err()
        );
        assert!(
            validate_resolved_addrs(
                "nat64-local.example",
                vec!["[64:ff9b:1::93.184.216.34]:0".parse().unwrap()]
            )
            .is_err()
        );
        assert_eq!(
            validate_resolved_addrs("pub.example", vec!["93.184.216.34:0".parse().unwrap()])
                .unwrap()
                .count(),
            1
        );
        assert_eq!(
            validate_resolved_addrs(
                "nat64-pub.example",
                vec!["[64:ff9b::93.184.216.34]:0".parse().unwrap()]
            )
            .unwrap()
            .count(),
            1
        );
    }

    #[test]
    fn test_youtube_consent_cookie_scoped_to_youtube_non_feed_urls() {
        for should_send in [
            "https://www.youtube.com/@3Blue1Brown",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw/videos",
            "https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab",
            "https://www.youtube.com/youtubei/v1/browse?key=AIzaTest",
            "https://m.youtube.com/shorts/dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
        ] {
            let u = Url::parse(should_send).unwrap();
            assert!(should_send_youtube_consent_cookie(&u), "expected cookie for {should_send}");
        }
        for should_not_send in [
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
            "https://example.com/@3Blue1Brown",
            "https://notyoutube.com/watch?v=dQw4w9WgXcQ",
        ] {
            let u = Url::parse(should_not_send).unwrap();
            assert!(
                !should_send_youtube_consent_cookie(&u),
                "must NOT send cookie for {should_not_send}"
            );
        }
    }

    #[tokio::test]
    async fn test_post_json_text_enforces_ssrf_and_test_guards() {
        let client = SafeHttpClient::new(Duration::from_secs(2)).unwrap();

        let loopback = Url::parse("http://127.0.0.1/youtubei/v1/browse").unwrap();
        let ssrf_err = client.post_json_text(&loopback, "{}", 1024).await.unwrap_err();
        assert!(matches!(ssrf_err, HttpFetchError::BlockedUrl(_)));

        let yt_browse = Url::parse("https://www.youtube.com/youtubei/v1/browse?key=test").unwrap();
        let dns_err = client.post_json_text(&yt_browse, "{}", 1024).await.unwrap_err();
        assert!(!dns_err.is_retryable());
        assert!(format!("{:?}", anyhow::Error::from(dns_err)).contains("Refused live DNS"));
    }

    #[tokio::test]
    async fn test_post_form_text_with_status_enforces_ssrf_and_test_guards() {
        let redirecting_client = SafeHttpClient::new(Duration::from_secs(2)).unwrap();
        let redirect_guard_err = redirecting_client
            .post_form_text_with_status(
                "https://www.youtube.com/api/lounge/pairing/get_screen",
                &[("pairing_code", "123456789012")],
                &[],
            )
            .await
            .unwrap_err();
        assert!(matches!(redirect_guard_err, HttpFetchError::BlockedUrl(_)));

        let client = SafeHttpClient::new_no_redirect(Duration::from_secs(2)).unwrap();

        let invalid_err = client
            .post_form_text_with_status("not a valid url", &[("a", "b")], &[])
            .await
            .unwrap_err();
        assert!(matches!(invalid_err, HttpFetchError::BlockedUrl(_)));

        let loopback_err = client
            .post_form_text_with_status(
                "http://127.0.0.1/api/lounge/pairing/get_screen",
                &[("pairing_code", "123456789012")],
                &[("Origin", "https://www.youtube.com")],
            )
            .await
            .unwrap_err();
        assert!(matches!(loopback_err, HttpFetchError::BlockedUrl(_)));

        let invalid_hdr_err = client
            .post_form_text_with_status(
                "https://www.youtube.com/api/lounge/pairing/get_screen",
                &[("pairing_code", "123456789012")],
                &[("X-YouTube-LoungeId-Token", "secret-tok\r\nX-Injected: bad")],
            )
            .await
            .unwrap_err();
        assert!(matches!(invalid_hdr_err, HttpFetchError::InvalidHeader { .. }));
        assert!(!invalid_hdr_err.to_string().contains("secret-tok"));

        let yt_lounge_err = client
            .post_form_text_with_status(
                "https://www.youtube.com/api/lounge/pairing/get_screen",
                &[("pairing_code", "123456789012")],
                &[("Origin", "https://www.youtube.com"), ("X-YouTube-LoungeId-Token", "tok-123")],
            )
            .await
            .unwrap_err();
        assert!(!yt_lounge_err.is_retryable());
        assert!(format!("{:?}", anyhow::Error::from(yt_lounge_err)).contains("Refused live DNS"));
    }

    #[tokio::test]
    async fn test_read_bounded_response_bytes_enforces_content_length_and_stream_limits() {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        async fn serve_once(raw_http: &'static str) -> SocketAddr {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            tokio::spawn(async move {
                if let Ok((mut stream, _)) = listener.accept().await {
                    let mut buf = [0u8; 512];
                    let _ = stream.read(&mut buf).await;
                    let _ = stream.write_all(raw_http.as_bytes()).await;
                    let _ = stream.shutdown().await;
                }
            });
            addr
        }

        let client = reqwest::Client::builder().no_proxy().build().unwrap();

        // 1. Body at exact boundary succeeds
        let ok_addr =
            serve_once("HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello")
                .await;
        let ok_resp = client.get(format!("http://{ok_addr}/ok")).send().await.unwrap();
        assert_eq!(read_bounded_response_bytes(ok_resp, 5).await.unwrap(), b"hello");

        // 2. Oversized Content-Length fails before streaming
        let cl_addr =
            serve_once("HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nhello!")
                .await;
        let cl_resp = client.get(format!("http://{cl_addr}/cl")).send().await.unwrap();
        assert!(matches!(
            read_bounded_response_bytes(cl_resp, 5).await.unwrap_err(),
            HttpFetchError::ContentLengthExceeded { actual: 6, max_bytes: 5 }
        ));

        // 3. Oversized chunked/unbounded stream fails with BodyLimitExceeded
        let chunked_addr = serve_once(
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n",
        )
        .await;
        let chunked_resp =
            client.get(format!("http://{chunked_addr}/stream")).send().await.unwrap();
        assert!(matches!(
            read_bounded_response_bytes(chunked_resp, 5).await.unwrap_err(),
            HttpFetchError::BodyLimitExceeded { max_bytes: 5 }
        ));
    }

    #[test]
    fn test_is_valid_favicon_response_validates_mime_and_magic() {
        let png = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00];
        let ico = [0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x10, 0x10];
        let svg = br#"<?xml version="1.0"?><svg xmlns="http://www.w3.org/2000/svg"></svg>"#;
        let html_soft_404 = b"<!DOCTYPE html><html><head><title>404</title></head></html>";

        assert!(is_valid_favicon_response(Some("image/png"), &png));
        assert!(is_valid_favicon_response(Some("image/x-icon; charset=binary"), &ico));
        assert!(is_valid_favicon_response(Some("application/octet-stream"), &ico));
        assert!(is_valid_favicon_response(Some("application/ico"), &ico));
        assert!(is_valid_favicon_response(None, &png));
        assert!(is_valid_favicon_response(Some("image/svg+xml; charset=utf-8"), svg));

        // Reject empty, HTML soft-404s, text/html, and fake SVG/image payloads
        assert!(!is_valid_favicon_response(Some("image/png"), &[]));
        assert!(!is_valid_favicon_response(Some("text/html"), html_soft_404));
        assert!(!is_valid_favicon_response(Some("image/x-icon"), html_soft_404));
        assert!(!is_valid_favicon_response(Some("image/svg+xml"), html_soft_404));
        assert!(!is_valid_favicon_response(Some("image/png"), br#"{"error":"not found"}"#));
        assert!(!is_valid_favicon_response(Some("text/plain"), &ico));
    }

    /// Valid RFC 7932 Brotli encoding of:
    /// `\xEF\xBB\xBF<?xml version="1.0" encoding="utf-8"?><rss><title>Café — Brotli</title></rss>`
    const BROTLI_XML_WITH_BOM: &[u8] = &[
        0x1F, 0x52, 0x00, 0x00, 0x8D, 0xC3, 0x38, 0x46, 0x1C, 0x3F, 0xED, 0xC6, 0x54, 0xCA, 0xBD,
        0xBC, 0xEB, 0xC9, 0x72, 0xF9, 0x04, 0x52, 0x52, 0x6C, 0x36, 0x9B, 0x40, 0x2D, 0x42, 0x16,
        0x04, 0x8E, 0x71, 0xC0, 0x7E, 0x2D, 0x8B, 0x2F, 0xD7, 0x42, 0xA3, 0x0C, 0x3B, 0x60, 0xEB,
        0xF1, 0xD0, 0xE2, 0xF7, 0x90, 0x5F, 0x96, 0x14, 0x33, 0xB7, 0x90, 0x51, 0xA8, 0x22, 0x57,
        0x44, 0xED, 0x07, 0x35, 0x87, 0x65, 0x87, 0x9F, 0x0B, 0x94, 0x00,
    ];

    /// Valid RFC 7932 Brotli decompression bomb: 14 compressed bytes -> 128 KiB of `'A'`.
    const BROTLI_BOMB_128K: &[u8] =
        &[0x5F, 0xFF, 0xFF, 0x81, 0x5F, 0x22, 0x28, 0x1E, 0x0B, 0x04, 0x72, 0xEF, 0x03, 0x00];

    /// Valid gzip encoding of:
    /// `\xEF\xBB\xBF<?xml version="1.0" encoding="utf-8"?><rss><title>Café — Gzip</title></rss>`
    const GZIP_XML_WITH_BOM: &[u8] = &[
        0x1F, 0x8B, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF, 0x7B, 0xBF, 0x7B, 0xBF, 0x8D,
        0x7D, 0x45, 0x6E, 0x8E, 0x42, 0x59, 0x6A, 0x51, 0x71, 0x66, 0x7E, 0x9E, 0xAD, 0x92, 0xA1,
        0x9E, 0x81, 0x92, 0x42, 0x6A, 0x5E, 0x72, 0x7E, 0x4A, 0x66, 0x5E, 0xBA, 0xAD, 0x52, 0x69,
        0x49, 0x9A, 0xAE, 0x85, 0x92, 0xBD, 0x9D, 0x4D, 0x51, 0x71, 0xB1, 0x9D, 0x4D, 0x49, 0x66,
        0x49, 0x4E, 0xAA, 0x9D, 0x73, 0x62, 0xDA, 0xE1, 0x95, 0x0A, 0x8F, 0x1A, 0xA6, 0x28, 0xB8,
        0x57, 0x65, 0x16, 0xD8, 0xE8, 0x43, 0x44, 0x6D, 0xF4, 0x41, 0x4A, 0x00, 0x51, 0x37, 0xDE,
        0x7F, 0x51, 0x00, 0x00, 0x00,
    ];

    /// Valid zlib-wrapped deflate encoding of:
    /// `\xEF\xBB\xBF<?xml version="1.0" encoding="utf-8"?><rss><title>Café — Deflate</title></rss>`
    const ZLIB_XML_WITH_BOM: &[u8] = &[
        0x78, 0x9C, 0x7B, 0xBF, 0x7B, 0xBF, 0x8D, 0x7D, 0x45, 0x6E, 0x8E, 0x42, 0x59, 0x6A, 0x51,
        0x71, 0x66, 0x7E, 0x9E, 0xAD, 0x92, 0xA1, 0x9E, 0x81, 0x92, 0x42, 0x6A, 0x5E, 0x72, 0x7E,
        0x4A, 0x66, 0x5E, 0xBA, 0xAD, 0x52, 0x69, 0x49, 0x9A, 0xAE, 0x85, 0x92, 0xBD, 0x9D, 0x4D,
        0x51, 0x71, 0xB1, 0x9D, 0x4D, 0x49, 0x66, 0x49, 0x4E, 0xAA, 0x9D, 0x73, 0x62, 0xDA, 0xE1,
        0x95, 0x0A, 0x8F, 0x1A, 0xA6, 0x28, 0xB8, 0xA4, 0xA6, 0xE5, 0x24, 0x96, 0xA4, 0xDA, 0xE8,
        0x43, 0x24, 0x6C, 0xF4, 0x41, 0xAA, 0x00, 0x3C, 0x38, 0x1F, 0x20,
    ];

    /// Valid gzip decompression bomb: 163 compressed bytes -> 128 KiB of `'G'`.
    const GZIP_BOMB_128K: &[u8] = &[
        0x1F, 0x8B, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0xFF, 0xED, 0xC1, 0x31, 0x01, 0x00,
        0x00, 0x00, 0xC2, 0xA0, 0x78, 0xEB, 0xDF, 0xC8, 0xC3, 0x1A, 0x40, 0x01, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0xDC, 0x00, 0x42, 0xD9, 0xEA, 0xCD, 0x00, 0x00, 0x02, 0x00,
    ];

    /// Valid raw RFC 1951 deflate encoding (no zlib wrapper) of:
    /// `\xEF\xBB\xBF<?xml version="1.0" encoding="utf-8"?><rss><title>Café — RawDeflate</title></rss>`
    const RAW_DEFLATE_XML_WITH_BOM: &[u8] = &[
        0x7B, 0xBF, 0x7B, 0xBF, 0x8D, 0x7D, 0x45, 0x6E, 0x8E, 0x42, 0x59, 0x6A, 0x51, 0x71, 0x66,
        0x7E, 0x9E, 0xAD, 0x92, 0xA1, 0x9E, 0x81, 0x92, 0x42, 0x6A, 0x5E, 0x72, 0x7E, 0x4A, 0x66,
        0x5E, 0xBA, 0xAD, 0x52, 0x69, 0x49, 0x9A, 0xAE, 0x85, 0x92, 0xBD, 0x9D, 0x4D, 0x51, 0x71,
        0xB1, 0x9D, 0x4D, 0x49, 0x66, 0x49, 0x4E, 0xAA, 0x9D, 0x73, 0x62, 0xDA, 0xE1, 0x95, 0x0A,
        0x8F, 0x1A, 0xA6, 0x28, 0x04, 0x25, 0x96, 0xBB, 0xA4, 0xA6, 0xE5, 0x24, 0x96, 0xA4, 0xDA,
        0xE8, 0x43, 0xE4, 0x6C, 0xF4, 0x41, 0x0A, 0x01,
    ];

    /// Valid stacked `Content-Encoding: br, gzip` encoding (inner Brotli wrapped in outer gzip) of
    /// `BROTLI_XML_WITH_BOM`.
    const BR_THEN_GZIP_XML_WITH_BOM: &[u8] = &[
        0x1F, 0x8B, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF, 0x01, 0x47, 0x00, 0xB8, 0xFF,
        0x1F, 0x52, 0x00, 0x00, 0x8D, 0xC3, 0x38, 0x46, 0x1C, 0x3F, 0xED, 0xC6, 0x54, 0xCA, 0xBD,
        0xBC, 0xEB, 0xC9, 0x72, 0xF9, 0x04, 0x52, 0x52, 0x6C, 0x36, 0x9B, 0x40, 0x2D, 0x42, 0x16,
        0x04, 0x8E, 0x71, 0xC0, 0x7E, 0x2D, 0x8B, 0x2F, 0xD7, 0x42, 0xA3, 0x0C, 0x3B, 0x60, 0xEB,
        0xF1, 0xD0, 0xE2, 0xF7, 0x90, 0x5F, 0x96, 0x14, 0x33, 0xB7, 0x90, 0x51, 0xA8, 0x22, 0x57,
        0x44, 0xED, 0x07, 0x35, 0x87, 0x65, 0x87, 0x9F, 0x0B, 0x94, 0x00, 0xD4, 0x01, 0x95, 0x85,
        0x47, 0x00, 0x00, 0x00,
    ];

    /// Valid gzip-compressed minimal `%PDF-1.7` document.
    const GZIP_VALID_PDF: &[u8] = &[
        0x1F, 0x8B, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF, 0x53, 0x0D, 0x70, 0x71, 0xD3,
        0x35, 0xD4, 0x33, 0xE7, 0x32, 0x54, 0x30, 0x50, 0xC8, 0x4F, 0xCA, 0xE2, 0xB2, 0xB1, 0xB1,
        0xB3, 0xE3, 0x4A, 0xCD, 0x4B, 0x01, 0xB1, 0x55, 0x55, 0x5D, 0xFD, 0xDD, 0xB8, 0x00, 0xD4,
        0x2D, 0x12, 0x25, 0x23, 0x00, 0x00, 0x00,
    ];

    /// TLS 1.2 fatal `handshake_failure` (40) alert record.
    const TLS12_HANDSHAKE_FAILURE_ALERT: &[u8] = &[0x15, 0x03, 0x03, 0x00, 0x02, 0x02, 0x28];
    /// TLS 1.2 fatal `bad_certificate` (42) alert record.
    const TLS12_BAD_CERTIFICATE_ALERT: &[u8] = &[0x15, 0x03, 0x03, 0x00, 0x02, 0x02, 0x2A];
    /// TLS 1.2 fatal `certificate_expired` (45) alert record.
    const TLS12_CERTIFICATE_EXPIRED_ALERT: &[u8] = &[0x15, 0x03, 0x03, 0x00, 0x02, 0x02, 0x2D];

    struct TestFailingDnsResolver {
        kind: std::io::ErrorKind,
        msg: &'static str,
    }

    impl Resolve for TestFailingDnsResolver {
        fn resolve(&self, _name: Name) -> Resolving {
            let kind = self.kind;
            let msg = self.msg;
            Box::pin(async move {
                Err(Box::new(std::io::Error::new(kind, msg))
                    as Box<dyn std::error::Error + Send + Sync>)
            })
        }
    }

    async fn serve_http_response_with_headers(
        content_type: &'static str,
        extra_headers: &'static str,
        body: Vec<u8>,
    ) -> (SocketAddr, tokio::sync::oneshot::Receiver<String>) {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let (tx, rx) = tokio::sync::oneshot::channel();
        tokio::spawn(async move {
            if let Ok((mut stream, _)) = listener.accept().await {
                let mut buf = [0u8; 2048];
                let n = stream.read(&mut buf).await.unwrap_or(0);
                let _ = tx.send(String::from_utf8_lossy(&buf[..n]).into_owned());
                let header = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: {content_type}\r\n{extra_headers}Content-Length: {}\r\nConnection: close\r\n\r\n",
                    body.len()
                );
                let _ = stream.write_all(header.as_bytes()).await;
                let _ = stream.write_all(&body).await;
                let _ = stream.shutdown().await;
            }
        });
        (addr, rx)
    }

    async fn serve_http_response(
        content_type: &'static str,
        content_encoding: Option<&'static str>,
        body: Vec<u8>,
    ) -> (SocketAddr, tokio::sync::oneshot::Receiver<String>) {
        let extra = match content_encoding {
            Some("br") => "Content-Encoding: br\r\n",
            Some("gzip") => "Content-Encoding: gzip\r\n",
            Some("deflate") => "Content-Encoding: deflate\r\n",
            Some("br, gzip") => "Content-Encoding: br, gzip\r\n",
            Some("bogus") => "Content-Encoding: bogus\r\n",
            Some("gzip, gzip, gzip, gzip, gzip") => {
                "Content-Encoding: gzip, gzip, gzip, gzip, gzip\r\n"
            }
            None => "",
            Some(other) => panic!("unsupported test content_encoding literal: {other}"),
        };
        serve_http_response_with_headers(content_type, extra, body).await
    }

    #[tokio::test]
    async fn test_shared_decompression_codecs_stacked_headers_and_content_type() {
        let safe = SafeHttpClient::new(Duration::from_secs(5)).unwrap();

        for (extra_hdrs, compressed, expected) in [
            (
                "Content-Encoding: br\r\n",
                BROTLI_XML_WITH_BOM,
                "<?xml version=\"1.0\" encoding=\"utf-8\"?><rss><title>Café — Brotli</title></rss>",
            ),
            (
                "Content-Encoding: gzip\r\n",
                GZIP_XML_WITH_BOM,
                "<?xml version=\"1.0\" encoding=\"utf-8\"?><rss><title>Café — Gzip</title></rss>",
            ),
            (
                "Content-Encoding: deflate\r\n",
                ZLIB_XML_WITH_BOM,
                "<?xml version=\"1.0\" encoding=\"utf-8\"?><rss><title>Café — Deflate</title></rss>",
            ),
            (
                "Content-Encoding: deflate\r\n",
                RAW_DEFLATE_XML_WITH_BOM,
                "<?xml version=\"1.0\" encoding=\"utf-8\"?><rss><title>Café — RawDeflate</title></rss>",
            ),
            (
                "Content-Encoding: br, gzip\r\n",
                BR_THEN_GZIP_XML_WITH_BOM,
                "<?xml version=\"1.0\" encoding=\"utf-8\"?><rss><title>Café — Brotli</title></rss>",
            ),
            (
                "Content-Encoding: br\r\nContent-Encoding: gzip\r\n",
                BR_THEN_GZIP_XML_WITH_BOM,
                "<?xml version=\"1.0\" encoding=\"utf-8\"?><rss><title>Café — Brotli</title></rss>",
            ),
        ] {
            let (addr, req_rx) = serve_http_response_with_headers(
                "application/rss+xml; charset=utf-8",
                extra_hdrs,
                compressed.to_vec(),
            )
            .await;
            let url = Url::parse(&format!("http://{addr}/feed.xml")).unwrap();
            let resp = safe
                .build_public_get_request(&safe.client, &url, FetchValidation::Raw)
                .send()
                .await
                .unwrap();
            let raw_req = req_rx.await.unwrap().to_ascii_lowercase();
            assert!(
                raw_req.contains("accept-encoding: gzip, deflate, br"),
                "expected explicit Accept-Encoding: gzip, deflate, br, got: {raw_req}"
            );
            let body = SafeHttpClient::read_validated_response_bytes(
                &url,
                resp,
                16 * 1024,
                FetchValidation::Raw,
            )
            .await
            .unwrap();
            let decoded = roche_core::http_body::decode_xml_or_text_owned(
                body.bytes,
                body.content_type.as_deref(),
            );
            assert_eq!(decoded, expected, "decompression mismatch for {extra_hdrs}");
        }

        // HTTP Content-Type charset header is captured and honored during owned decoding.
        let mut latin_payload = b"<rss><title>Caf".to_vec();
        latin_payload.push(0xE9);
        latin_payload.push(b' ');
        latin_payload.push(0x97);
        latin_payload.extend_from_slice(b" Header</title></rss>");
        let (ct_addr, _) =
            serve_http_response("application/xml; charset=windows-1252", None, latin_payload).await;
        let ct_url = Url::parse(&format!("http://{ct_addr}/latin.xml")).unwrap();
        let ct_resp = safe
            .build_public_get_request(&safe.client, &ct_url, FetchValidation::Raw)
            .send()
            .await
            .unwrap();
        let ct_body = SafeHttpClient::read_validated_response_bytes(
            &ct_url,
            ct_resp,
            16 * 1024,
            FetchValidation::Raw,
        )
        .await
        .unwrap();
        assert_eq!(ct_body.content_type.as_deref(), Some("application/xml; charset=windows-1252"));
        let ct_decoded = roche_core::http_body::decode_xml_or_text_owned(
            ct_body.bytes,
            ct_body.content_type.as_deref(),
        );
        assert_eq!(ct_decoded, "<rss><title>Café — Header</title></rss>");
    }

    #[tokio::test]
    async fn test_decompression_bombs_and_wire_bombs_enforce_byte_limits() {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        let safe = SafeHttpClient::new(Duration::from_secs(5)).unwrap();

        // 1. Decompression bombs (14B Brotli / 163B gzip -> 128 KiB) abort at max_bytes.
        for (encoding, bomb) in [("br", BROTLI_BOMB_128K), ("gzip", GZIP_BOMB_128K)] {
            let (addr, _) =
                serve_http_response("application/xml", Some(encoding), bomb.to_vec()).await;
            let url = Url::parse(&format!("http://{addr}/bomb")).unwrap();
            let resp = safe
                .build_public_get_request(&safe.client, &url, FetchValidation::Raw)
                .send()
                .await
                .unwrap();
            let err = SafeHttpClient::read_validated_response_bytes(
                &url,
                resp,
                16 * 1024,
                FetchValidation::Raw,
            )
            .await
            .unwrap_err();
            assert!(
                matches!(err, HttpFetchError::BodyLimitExceeded { max_bytes: 16_384 }),
                "expected BodyLimitExceeded for {encoding} bomb, got: {err:?}"
            );
            assert!(!err.is_retryable());
        }

        // 2. Wire bomb (chunked compressed stream exceeding max_bytes on the wire) aborts cleanly.
        for encoding in ["gzip", "br"] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            tokio::spawn(async move {
                if let Ok((mut stream, _)) = listener.accept().await {
                    let mut buf = [0u8; 1024];
                    let _ = stream.read(&mut buf).await;
                    let hdr = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/xml\r\nContent-Encoding: {encoding}\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                    );
                    let _ = stream.write_all(hdr.as_bytes()).await;
                    let chunk = vec![0u8; 8 * 1024];
                    for _ in 0..8 {
                        if stream.write_all(b"2000\r\n").await.is_err()
                            || stream.write_all(&chunk).await.is_err()
                            || stream.write_all(b"\r\n").await.is_err()
                        {
                            break;
                        }
                    }
                    let _ = stream.write_all(b"0\r\n\r\n").await;
                }
            });
            let url = Url::parse(&format!("http://{addr}/wirebomb")).unwrap();
            let resp = safe
                .build_public_get_request(&safe.client, &url, FetchValidation::Raw)
                .send()
                .await
                .unwrap();
            let err = SafeHttpClient::read_validated_response_bytes(
                &url,
                resp,
                16 * 1024,
                FetchValidation::Raw,
            )
            .await
            .unwrap_err();
            assert!(
                matches!(err, HttpFetchError::BodyLimitExceeded { max_bytes: 16_384 }),
                "expected BodyLimitExceeded for {encoding} wire bomb, got: {err:?}"
            );
        }
    }

    #[tokio::test]
    async fn test_corrupt_stacked_and_unsupported_content_encodings_are_rejected() {
        use crate::util::url_guard::sanitize_upstream_error;

        let safe = SafeHttpClient::new(Duration::from_secs(5)).unwrap();

        // 1. Unsupported Content-Encoding is explicitly rejected (non-retryable, sanitized).
        let (unsup_addr, _) =
            serve_http_response("application/xml", Some("bogus"), b"<rss/>".to_vec()).await;
        let unsup_url = Url::parse(&format!("http://{unsup_addr}/unsup")).unwrap();
        let unsup_resp = safe
            .build_public_get_request(&safe.client, &unsup_url, FetchValidation::Raw)
            .send()
            .await
            .unwrap();
        let unsup_err = SafeHttpClient::read_validated_response_bytes(
            &unsup_url,
            unsup_resp,
            16 * 1024,
            FetchValidation::Raw,
        )
        .await
        .unwrap_err();
        assert!(!unsup_err.is_retryable());
        assert!(matches!(
            unsup_err,
            HttpFetchError::UnsupportedContentEncoding { ref encoding } if encoding == "bogus"
        ));
        assert_eq!(
            sanitize_upstream_error(&anyhow::Error::from(unsup_err)),
            "Unsupported HTTP Content-Encoding: bogus"
        );

        // 2. Excessive stacked encodings and corrupt streams return non-retryable DecompressionFailed.
        for (encoding, payload) in [
            ("gzip, gzip, gzip, gzip, gzip", GZIP_XML_WITH_BOM),
            ("br", b"not-valid-brotli-bytes".as_slice()),
            ("gzip", b"not-valid-gzip-bytes".as_slice()),
        ] {
            let (bad_addr, _) =
                serve_http_response("application/xml", Some(encoding), payload.to_vec()).await;
            let bad_url = Url::parse(&format!("http://{bad_addr}/bad")).unwrap();
            let bad_resp = safe
                .build_public_get_request(&safe.client, &bad_url, FetchValidation::Raw)
                .send()
                .await
                .unwrap();
            let bad_err = SafeHttpClient::read_validated_response_bytes(
                &bad_url,
                bad_resp,
                16 * 1024,
                FetchValidation::Raw,
            )
            .await
            .unwrap_err();
            assert!(!bad_err.is_retryable(), "expected non-retryable for {encoding}");
            assert!(
                matches!(bad_err, HttpFetchError::DecompressionFailed { .. }),
                "expected DecompressionFailed for {encoding}, got: {bad_err:?}"
            );
            assert_eq!(
                sanitize_upstream_error(&anyhow::Error::from(bad_err)),
                "Upstream response decompression or decoding failed"
            );
        }

        // 3. Empty 2xx responses (204 No Content or 200 Content-Length: 0) with a valid
        //    Content-Encoding succeed cleanly with empty bytes (matching RFC 9110 & Android).
        for raw_http in [
            "HTTP/1.1 204 No Content\r\nContent-Encoding: gzip\r\nConnection: close\r\n\r\n",
            "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
        ] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            tokio::spawn(async move {
                use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};
                if let Ok((mut stream, _)) = listener.accept().await {
                    let mut buf = [0u8; 512];
                    let _ = stream.read(&mut buf).await;
                    let _ = stream.write_all(raw_http.as_bytes()).await;
                    let _ = stream.shutdown().await;
                }
            });
            let url = Url::parse(&format!("http://{addr}/empty")).unwrap();
            let resp = safe
                .build_public_get_request(&safe.client, &url, FetchValidation::Raw)
                .send()
                .await
                .unwrap();
            let body = SafeHttpClient::read_validated_response_bytes(
                &url,
                resp,
                16 * 1024,
                FetchValidation::Raw,
            )
            .await
            .unwrap();
            assert_eq!(body.bytes, b"");
        }
    }

    #[tokio::test]
    async fn test_pdf_and_favicon_identity_encoding_and_compressed_upstream_handling() {
        let safe = SafeHttpClient::new(Duration::from_secs(5)).unwrap();

        // 1. PDF GET sends Accept-Encoding: identity; if upstream still compresses with gzip,
        //    we decompress and validate %PDF- cleanly.
        let (pdf_addr, pdf_req_rx) =
            serve_http_response("application/pdf", Some("gzip"), GZIP_VALID_PDF.to_vec()).await;
        let pdf_url = Url::parse(&format!("http://{pdf_addr}/paper.pdf")).unwrap();
        let pdf_resp = safe
            .build_public_get_request(&safe.client, &pdf_url, FetchValidation::PdfMagic)
            .send()
            .await
            .unwrap();
        let pdf_raw_req = pdf_req_rx.await.unwrap().to_ascii_lowercase();
        assert!(
            pdf_raw_req.contains("accept-encoding: identity"),
            "PDF fetch must send Accept-Encoding: identity, got: {pdf_raw_req}"
        );
        let pdf_body = SafeHttpClient::read_validated_response_bytes(
            &pdf_url,
            pdf_resp,
            16 * 1024,
            FetchValidation::PdfMagic,
        )
        .await
        .unwrap();
        assert!(pdf_body.bytes.starts_with(b"%PDF-1.7"));

        // 2. Compressed non-PDF response still fails InvalidPdfMagic after decompression.
        let (bad_pdf_addr, _) =
            serve_http_response("application/pdf", Some("gzip"), GZIP_XML_WITH_BOM.to_vec()).await;
        let bad_pdf_url = Url::parse(&format!("http://{bad_pdf_addr}/fake.pdf")).unwrap();
        let bad_pdf_resp = safe
            .build_public_get_request(&safe.client, &bad_pdf_url, FetchValidation::PdfMagic)
            .send()
            .await
            .unwrap();
        assert!(matches!(
            SafeHttpClient::read_validated_response_bytes(
                &bad_pdf_url,
                bad_pdf_resp,
                16 * 1024,
                FetchValidation::PdfMagic,
            )
            .await
            .unwrap_err(),
            HttpFetchError::InvalidPdfMagic { .. }
        ));

        // 3. Favicon probe sends Accept-Encoding: identity; forced gzip response returns Ok(false).
        let (gz_ico_addr, ico_req_rx) =
            serve_http_response("image/png", Some("gzip"), GZIP_VALID_PDF.to_vec()).await;
        let gz_ico_url = Url::parse(&format!("http://{gz_ico_addr}/favicon.png")).unwrap();
        let gz_ico_resp =
            safe.build_favicon_probe_request(&safe.client, &gz_ico_url).send().await.unwrap();
        let ico_raw_req = ico_req_rx.await.unwrap().to_ascii_lowercase();
        assert!(
            ico_raw_req.contains("accept-encoding: identity"),
            "favicon probe must send Accept-Encoding: identity, got: {ico_raw_req}"
        );
        assert!(!SafeHttpClient::inspect_favicon_response(gz_ico_resp).await.unwrap());

        // 4. Uncompressed valid PNG favicon probe succeeds.
        let png = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00];
        let (ok_ico_addr, _) = serve_http_response("image/png", None, png.to_vec()).await;
        let ok_ico_url = Url::parse(&format!("http://{ok_ico_addr}/favicon.png")).unwrap();
        let ok_ico_resp =
            safe.build_favicon_probe_request(&safe.client, &ok_ico_url).send().await.unwrap();
        assert!(SafeHttpClient::inspect_favicon_response(ok_ico_resp).await.unwrap());
    }

    #[tokio::test]
    async fn test_should_retry_with_legacy_tls_rejects_non_tls_and_certificate_alerts() {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        let rustls_client = reqwest::Client::builder()
            .tls_backend_rustls()
            .tls_version_min(reqwest::tls::Version::TLS_1_2)
            .no_proxy()
            .build()
            .unwrap();

        // 1. Plain HTTP non-redirected connection drop must NOT retry legacy TLS.
        let http_drop_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let http_drop_addr = http_drop_listener.local_addr().unwrap();
        let http_drop_task = tokio::spawn(async move {
            if let Ok((stream, _)) = http_drop_listener.accept().await {
                drop(stream);
            }
        });
        let http_url = Url::parse(&format!("http://{http_drop_addr}/feed")).unwrap();
        let http_err = rustls_client.get(http_url.clone()).send().await.unwrap_err();
        let _ = http_drop_task.await;
        assert!(!should_retry_with_legacy_tls(&http_url, &http_err));

        // 2. SafeDnsResolver PermissionDenied & NXDOMAIN on HTTPS must NOT retry legacy TLS.
        for (kind, host) in [
            (std::io::ErrorKind::PermissionDenied, "rebind.example"),
            (std::io::ErrorKind::NotFound, "nxdomain.example"),
        ] {
            let dns_client = reqwest::Client::builder()
                .tls_backend_rustls()
                .no_proxy()
                .dns_resolver(Arc::new(TestFailingDnsResolver { kind, msg: "dns error" }))
                .build()
                .unwrap();
            let u = Url::parse(&format!("https://{host}/feed.xml")).unwrap();
            let err = dns_client.get(u.clone()).send().await.unwrap_err();
            assert!(!should_retry_with_legacy_tls(&u, &err));
        }

        // 3. TCP ConnectionRefused on HTTPS must NOT retry legacy TLS.
        let closed_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let closed_addr = closed_listener.local_addr().unwrap();
        drop(closed_listener);
        let refused_url = Url::parse(&format!("https://{closed_addr}/feed.xml")).unwrap();
        let refused_err = rustls_client.get(refused_url.clone()).send().await.unwrap_err();
        assert!(!should_retry_with_legacy_tls(&refused_url, &refused_err));

        // 4. Timeout on HTTPS handshake must NOT retry legacy TLS.
        let slow_tls_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let slow_tls_addr = slow_tls_listener.local_addr().unwrap();
        let slow_tls_task = tokio::spawn(async move {
            if let Ok((_stream, _)) = slow_tls_listener.accept().await {
                tokio::time::sleep(Duration::from_secs(5)).await;
            }
        });
        let timeout_client = reqwest::Client::builder()
            .tls_backend_rustls()
            .no_proxy()
            .timeout(Duration::from_millis(60))
            .build()
            .unwrap();
        let slow_url = Url::parse(&format!("https://{slow_tls_addr}/slow")).unwrap();
        let timeout_err = timeout_client.get(slow_url.clone()).send().await.unwrap_err();
        slow_tls_task.abort();
        assert!(!should_retry_with_legacy_tls(&slow_url, &timeout_err));

        // 5. Redirect policy rejection must NOT retry legacy TLS.
        let redir_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let redir_addr = redir_listener.local_addr().unwrap();
        let redir_task = tokio::spawn(async move {
            if let Ok((mut stream, _)) = redir_listener.accept().await {
                let mut buf = [0u8; 512];
                let _ = stream.read(&mut buf).await;
                let resp = "HTTP/1.1 302 Found\r\nLocation: https://127.0.0.1:443/private\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                let _ = stream.write_all(resp.as_bytes()).await;
            }
        });
        let redir_client = reqwest::Client::builder()
            .tls_backend_rustls()
            .no_proxy()
            .redirect(SafeHttpClient::redirect_policy())
            .build()
            .unwrap();
        let redir_url = Url::parse(&format!("http://{redir_addr}/start")).unwrap();
        let redir_err = redir_client.get(redir_url.clone()).send().await.unwrap_err();
        let _ = redir_task.await;
        assert!(!should_retry_with_legacy_tls(&redir_url, &redir_err));

        // 6. TLS certificate alerts (bad_certificate, certificate_expired) must NEVER retry
        //    legacy TLS or be marked retryable.
        for alert in [TLS12_BAD_CERTIFICATE_ALERT, TLS12_CERTIFICATE_EXPIRED_ALERT] {
            let (addr, task) = spawn_tls_handshake_failure_server(Some(alert)).await;
            let url = Url::parse(&format!("https://{addr}/feed.xml")).unwrap();
            let err = rustls_client.get(url.clone()).send().await.unwrap_err();
            let _ = task.await;
            assert!(
                !should_retry_with_legacy_tls(&url, &err),
                "certificate alert must never trigger legacy TLS fallback, got err={err:?}"
            );
            assert!(
                !HttpFetchError::from(err).is_retryable(),
                "certificate alert must not be retryable"
            );
        }
    }

    #[test]
    fn test_classify_tls_error_chain_rejects_certificate_errors_and_tls_hostnames() {
        for cert_or_non_handshake_msg in [
            "invalid peer certificate: Expired",
            "invalid peer certificate: UnknownIssuer",
            "invalid peer certificate: NotValidForName (tls.badssl.com)",
            "certificate not valid for name ssl.example.com",
            "certificate not valid yet",
            "self-signed certificate in certificate chain",
            "bad signature on certificate",
            "CA used as end entity",
            "certificate has been revoked",
            "unknown revocation status",
            "bad encoding in certificate",
            "received fatal alert: BadCertificate",
            "received fatal alert: UnknownCA",
            // Broad substrings ("tls", "ssl", "cipher") in hostnames/errors must NOT match
            "failed to connect to tls.badssl.com",
            "error talking to ssl.example.com",
            "cipher metadata parse error",
        ] {
            let err =
                std::io::Error::new(std::io::ErrorKind::InvalidData, cert_or_non_handshake_msg);
            assert!(
                !classify_tls_error_chain(true, Some(&err)),
                "must NOT trigger legacy TLS retry for: {cert_or_non_handshake_msg}"
            );
        }

        // Genuine handshake failures still classify positively.
        for handshake_msg in [
            "received fatal alert: HandshakeFailure",
            "received fatal alert: ProtocolVersion",
            "TLS handshake failed: no shared cipher",
            "received corrupt message of type Handshake",
        ] {
            let err = std::io::Error::new(std::io::ErrorKind::InvalidData, handshake_msg);
            assert!(
                classify_tls_error_chain(true, Some(&err)),
                "expected legacy TLS retry for: {handshake_msg}"
            );
        }
    }

    #[tokio::test]
    async fn test_send_public_get_with_legacy_tls_fallback_end_to_end_and_lazy_init() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        // 1. Real fallback: primary rustls gets TLS 1.2 handshake_failure -> lazily initializes
        //    legacy_tls_client and issues the second connection via native-tls.
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let accepts = Arc::new(AtomicUsize::new(0));
        let accepts_server = Arc::clone(&accepts);
        let server_task = tokio::spawn(async move {
            for _ in 0..2 {
                if let Ok((mut stream, _)) = listener.accept().await {
                    let count = accepts_server.fetch_add(1, Ordering::SeqCst) + 1;
                    let mut buf = [0u8; 512];
                    let _ = stream.read(&mut buf).await;
                    if count == 1 {
                        let _ = stream.write_all(TLS12_HANDSHAKE_FAILURE_ALERT).await;
                        let _ = stream.shutdown().await;
                    } else {
                        drop(stream);
                    }
                }
            }
        });

        let safe = SafeHttpClient::new(Duration::from_secs(2)).unwrap();
        assert!(safe.fallback_clients.as_ref().unwrap().legacy_tls_client.get().is_none());
        let url = Url::parse(&format!("https://{addr}/feed.xml")).unwrap();
        let _ = safe
            .send_public_get_with_legacy_tls_fallback(&url, |c| c.get(url.clone()))
            .await
            .unwrap_err();
        let _ = server_task.await;
        assert_eq!(accepts.load(Ordering::SeqCst), 2, "expected rustls attempt + native-tls retry");
        assert!(
            safe.fallback_clients.as_ref().unwrap().legacy_tls_client.get().is_some(),
            "legacy_tls_client should be initialized after fallback"
        );

        // 2. Non-TLS connect error (ConnectionRefused) never initializes legacy_tls_client.
        let closed = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let closed_addr = closed.local_addr().unwrap();
        drop(closed);
        let fresh_safe = SafeHttpClient::new(Duration::from_secs(2)).unwrap();
        let closed_url = Url::parse(&format!("https://{closed_addr}/feed.xml")).unwrap();
        let _ = fresh_safe
            .send_public_get_with_legacy_tls_fallback(&closed_url, |c| c.get(closed_url.clone()))
            .await
            .unwrap_err();
        assert!(
            fresh_safe.fallback_clients.as_ref().unwrap().legacy_tls_client.get().is_none(),
            "ConnectionRefused must never initialize legacy_tls_client"
        );

        // 3. No-redirect client never retries via legacy_tls_client even on handshake_failure.
        let (no_redir_addr, no_redir_task) =
            spawn_tls_handshake_failure_server(Some(TLS12_HANDSHAKE_FAILURE_ALERT)).await;
        let no_redir_client = SafeHttpClient::new_no_redirect(Duration::from_secs(2)).unwrap();
        let no_redir_url = Url::parse(&format!("https://{no_redir_addr}/feed.xml")).unwrap();
        let _ = no_redir_client
            .send_public_get_with_legacy_tls_fallback(&no_redir_url, |c| {
                c.get(no_redir_url.clone())
            })
            .await
            .unwrap_err();
        let _ = no_redir_task.await;
        assert!(no_redir_client.fallback_clients.is_none());
    }

    async fn spawn_tls_handshake_failure_server(
        reply_bytes: Option<&'static [u8]>,
    ) -> (SocketAddr, tokio::task::JoinHandle<()>) {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = tokio::spawn(async move {
            if let Ok((mut stream, _)) = listener.accept().await {
                let mut buf = [0u8; 512];
                let _ = stream.read(&mut buf).await;
                if let Some(bytes) = reply_bytes {
                    let _ = stream.write_all(bytes).await;
                    let _ = stream.shutdown().await;
                }
            }
        });
        (addr, handle)
    }

    async fn spawn_http_redirect_server(
        location: String,
    ) -> (SocketAddr, tokio::task::JoinHandle<()>) {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = tokio::spawn(async move {
            if let Ok((mut stream, _)) = listener.accept().await {
                let mut buf = [0u8; 512];
                let _ = stream.read(&mut buf).await;
                let resp = format!(
                    "HTTP/1.1 301 Moved Permanently\r\nLocation: {location}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                );
                let _ = stream.write_all(resp.as_bytes()).await;
            }
        });
        (addr, handle)
    }

    #[tokio::test]
    async fn test_should_retry_with_legacy_tls_triggers_on_https_handshake_failures() {
        let rustls_client = reqwest::Client::builder()
            .tls_backend_rustls()
            .tls_version_min(reqwest::tls::Version::TLS_1_2)
            .no_proxy()
            .build()
            .unwrap();

        // 1. HTTPS server closing/dropping connection during TLS ClientHello (IIS 8.5 pattern).
        let (eof_tls_addr, eof_tls_task) = spawn_tls_handshake_failure_server(None).await;
        let eof_url = Url::parse(&format!("https://{eof_tls_addr}/feed.xml")).unwrap();
        let eof_err = rustls_client.get(eof_url.clone()).send().await.unwrap_err();
        let _ = eof_tls_task.await;
        assert!(
            should_retry_with_legacy_tls(&eof_url, &eof_err),
            "expected legacy TLS retry on ClientHello EOF/reset, got err={eof_err:?}"
        );

        // 2. HTTPS server returning TLS 1.2 fatal alert handshake_failure (40).
        let (alert_addr, alert_task) =
            spawn_tls_handshake_failure_server(Some(TLS12_HANDSHAKE_FAILURE_ALERT)).await;
        let alert_url = Url::parse(&format!("https://{alert_addr}/feed.xml")).unwrap();
        let alert_err = rustls_client.get(alert_url.clone()).send().await.unwrap_err();
        let _ = alert_task.await;
        assert!(
            should_retry_with_legacy_tls(&alert_url, &alert_err),
            "expected legacy TLS retry on TLS 1.2 handshake_failure alert, got err={alert_err:?}"
        );

        // 3. HTTP URL redirecting to HTTPS server that fails with TLS 1.2 handshake_failure alert.
        let (redir_tls_addr, redir_tls_task) =
            spawn_tls_handshake_failure_server(Some(TLS12_HANDSHAKE_FAILURE_ALERT)).await;
        let (http_to_https_addr, http_to_https_task) =
            spawn_http_redirect_server(format!("https://{redir_tls_addr}/feed.xml")).await;
        let start_http_url = Url::parse(&format!("http://{http_to_https_addr}/feed.xml")).unwrap();
        let redirected_tls_err =
            rustls_client.get(start_http_url.clone()).send().await.unwrap_err();
        let _ = http_to_https_task.await;
        let _ = redir_tls_task.await;
        assert!(
            should_retry_with_legacy_tls(&start_http_url, &redirected_tls_err),
            "expected legacy TLS retry when HTTP redirected to HTTPS handshake failure, got err={redirected_tls_err:?}"
        );

        // 4. HTTP URL redirecting to HTTPS server that drops/resets TLS ClientHello (IIS 8.5).
        let (redir_eof_addr, redir_eof_task) = spawn_tls_handshake_failure_server(None).await;
        let (http_to_eof_addr, http_to_eof_task) =
            spawn_http_redirect_server(format!("https://{redir_eof_addr}/feed.xml")).await;
        let start_http_eof_url =
            Url::parse(&format!("http://{http_to_eof_addr}/feed.xml")).unwrap();
        let redirected_eof_err =
            rustls_client.get(start_http_eof_url.clone()).send().await.unwrap_err();
        let _ = http_to_eof_task.await;
        let _ = redir_eof_task.await;
        assert!(
            should_retry_with_legacy_tls(&start_http_eof_url, &redirected_eof_err),
            "expected legacy TLS retry when HTTP redirected to HTTPS ClientHello drop, got err={redirected_eof_err:?}"
        );
    }

    #[tokio::test]
    async fn test_html_accept_header_and_bot_challenge_classification() {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        use crate::util::url_guard::sanitize_upstream_error;

        let safe = SafeHttpClient::new(Duration::from_secs(2)).unwrap();
        let target = Url::parse("https://example.org/article").unwrap();
        let html_req = safe
            .build_public_get_request(&safe.client, &target, FetchValidation::HtmlText)
            .build()
            .unwrap();
        assert_eq!(
            html_req.headers().get(reqwest::header::ACCEPT).and_then(|v| v.to_str().ok()),
            Some(HTML_ACCEPT),
            "HTML fetches must send HTML-first Accept header"
        );
        let json_req = safe
            .build_public_get_request(&safe.client, &target, FetchValidation::JsonText)
            .build()
            .unwrap();
        assert_eq!(
            json_req.headers().get(reqwest::header::ACCEPT).and_then(|v| v.to_str().ok()),
            Some(JSON_ACCEPT),
            "JsonText fetches must send JSON-first Accept header"
        );
        let loopback_err = safe
            .fetch_json_text(&Url::parse("http://127.0.0.1/api/branding/5f6b").unwrap(), 1024)
            .await
            .unwrap_err();
        assert!(
            matches!(loopback_err, HttpFetchError::BlockedUrl(_)),
            "fetch_json_text must block loopback URLs via SSRF guard, got: {loopback_err:?}"
        );
        let raw_req = safe
            .build_public_get_request(&safe.client, &target, FetchValidation::Raw)
            .build()
            .unwrap();
        assert!(
            raw_req.headers().get(reqwest::header::ACCEPT).is_none(),
            "Raw fetches inherit the default feed-friendly Accept header from the client"
        );

        let spawn_static = |response_raw: &'static str| async move {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            let handle = tokio::spawn(async move {
                if let Ok((mut stream, _)) = listener.accept().await {
                    let mut buf = [0u8; 1024];
                    let _ = stream.read(&mut buf).await;
                    let _ = stream.write_all(response_raw.as_bytes()).await;
                    let _ = stream.shutdown().await;
                }
            });
            (addr, handle)
        };

        let raw_client = reqwest::Client::builder().no_proxy().build().unwrap();

        let (cf_addr, cf_task) = spawn_static(
            "HTTP/1.1 403 Forbidden\r\nServer: cloudflare\r\ncf-mitigated: challenge\r\nContent-Type: text/html; charset=UTF-8\r\nContent-Length: 9\r\nConnection: close\r\n\r\nchallenge",
        )
        .await;
        let cf_url = Url::parse(&format!("http://{cf_addr}/blog")).unwrap();
        let cf_resp = raw_client.get(cf_url.clone()).send().await.unwrap();
        let cf_err = SafeHttpClient::read_validated_response_bytes(
            &cf_url,
            cf_resp,
            1024,
            FetchValidation::HtmlText,
        )
        .await
        .unwrap_err();
        let _ = cf_task.await;
        assert!(
            matches!(
                cf_err,
                HttpFetchError::BotChallenge { status: StatusCode::FORBIDDEN, ref provider }
                if provider.as_deref() == Some("Cloudflare")
            ),
            "expected BotChallenge(Cloudflare), got: {cf_err:?}"
        );
        assert!(!cf_err.is_retryable());
        assert_eq!(
            sanitize_upstream_error(&anyhow::Error::from(cf_err)),
            "Blocked by Cloudflare anti-bot challenge. Open in browser or subscribe via RSS."
        );

        let (plain_addr, plain_task) = spawn_static(
            "HTTP/1.1 403 Forbidden\r\nServer: cloudflare\r\nContent-Type: text/html\r\nContent-Length: 9\r\nConnection: close\r\n\r\nforbidden",
        )
        .await;
        let plain_url = Url::parse(&format!("http://{plain_addr}/blog")).unwrap();
        let plain_resp = raw_client.get(plain_url.clone()).send().await.unwrap();
        let plain_err = SafeHttpClient::read_validated_response_bytes(
            &plain_url,
            plain_resp,
            1024,
            FetchValidation::HtmlText,
        )
        .await
        .unwrap_err();
        let _ = plain_task.await;
        assert!(
            matches!(plain_err, HttpFetchError::HttpStatus { status: StatusCode::FORBIDDEN }),
            "plain 403 without challenge header must stay HttpStatus(403), got: {plain_err:?}"
        );
    }

    /// Gzip encoding (439 wire bytes -> 992 HTML bytes) whose `<head>` carries
    /// `<meta property="og:image" content="https://cdn.example.com/gz.webp">`.
    const GZIP_HTML_WITH_OG_IMAGE: &[u8] = &[
        0x1F, 0x8B, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF, 0x55, 0xD3, 0x4B, 0x6E, 0x1B,
        0x31, 0x0C, 0x80, 0xE1, 0xAB, 0xB0, 0x3E, 0x80, 0x47, 0x24, 0xF5, 0xA0, 0x82, 0x89, 0x0F,
        0xD1, 0x1B, 0x50, 0x12, 0x95, 0x14, 0x88, 0x3D, 0x83, 0x64, 0x80, 0x34, 0x3D, 0x7D, 0x83,
        0xC6, 0x05, 0x18, 0x2D, 0xB4, 0xF8, 0x17, 0x82, 0xF0, 0x81, 0x5C, 0x7F, 0x8C, 0xAD, 0x1F,
        0x1F, 0xBB, 0xC1, 0xF3, 0x71, 0x7D, 0xB9, 0xAC, 0xF7, 0xDB, 0x74, 0x5C, 0xD6, 0xAB, 0x1D,
        0x0A, 0xFB, 0xEB, 0xB6, 0xDB, 0xEB, 0xF1, 0xF1, 0x78, 0xDA, 0x9E, 0x1E, 0x7E, 0x5D, 0xF5,
        0xC9, 0x4E, 0xD0, 0xB7, 0xDB, 0x61, 0xB7, 0xE3, 0xF1, 0xF4, 0x7C, 0x1C, 0xFB, 0xDB, 0xC3,
        0xB2, 0xF4, 0x71, 0x3B, 0xDB, 0x6F, 0xBD, 0xEE, 0x2F, 0x76, 0xEE, 0xDB, 0x75, 0x79, 0xFA,
        0x73, 0x7E, 0xB7, 0xB6, 0x9F, 0x2E, 0xEB, 0xF2, 0xF5, 0x54, 0xDB, 0xC6, 0xC7, 0x65, 0xDD,
        0x2F, 0x3F, 0xB7, 0x77, 0x08, 0x10, 0xEE, 0x67, 0x5D, 0xF6, 0xFF, 0x11, 0xA1, 0x1A, 0x97,
        0x52, 0x1B, 0xBA, 0x48, 0xC0, 0x3D, 0xDB, 0xE4, 0x4C, 0x2E, 0x32, 0x0C, 0xD5, 0x9C, 0x07,
        0xB2, 0x8B, 0x11, 0x8A, 0x8C, 0x61, 0xB9, 0x47, 0x17, 0x13, 0x60, 0xC1, 0x94, 0x43, 0x49,
        0x2E, 0x66, 0x68, 0x29, 0xF6, 0xA1, 0x94, 0x5D, 0x2C, 0x90, 0x58, 0x62, 0xE2, 0x51, 0x5C,
        0x14, 0x98, 0xD8, 0x5A, 0x1F, 0x22, 0x2E, 0x56, 0x90, 0x39, 0x39, 0x16, 0xAE, 0xFE, 0xF3,
        0x01, 0xC8, 0x48, 0x7B, 0x30, 0xF5, 0x15, 0xA1, 0xF7, 0x4C, 0xAC, 0xB5, 0xF9, 0x4A, 0x90,
        0xB5, 0xD6, 0x16, 0x63, 0xF7, 0x95, 0x21, 0xC8, 0x40, 0x1A, 0x73, 0xF8, 0x1A, 0x41, 0x4B,
        0x10, 0x2D, 0x6A, 0xBE, 0x26, 0x88, 0x29, 0x06, 0xC2, 0x34, 0x7D, 0xCD, 0x70, 0x07, 0xFC,
        0xC6, 0x5A, 0x40, 0x50, 0x27, 0xC6, 0xEE, 0x5D, 0x51, 0x00, 0xA7, 0x65, 0xB1, 0xE2, 0x61,
        0xB1, 0x42, 0x33, 0xB4, 0x20, 0xE4, 0x65, 0x29, 0x40, 0xEA, 0x29, 0x09, 0x0E, 0x4F, 0x4B,
        0x08, 0x53, 0xA5, 0xCF, 0x26, 0xDE, 0x96, 0x08, 0xAA, 0xF4, 0x58, 0x12, 0x7B, 0x5C, 0x62,
        0xE0, 0x3C, 0x9B, 0x99, 0x79, 0x5D, 0x8A, 0x30, 0x12, 0x73, 0x96, 0xEA, 0x79, 0x29, 0x41,
        0xE1, 0xAC, 0x46, 0xD1, 0xFB, 0x52, 0xFE, 0xC4, 0x54, 0x4A, 0x6D, 0x7A, 0x5F, 0x2A, 0xA0,
        0x73, 0xD4, 0x91, 0xD4, 0xFB, 0x92, 0x40, 0x34, 0xC4, 0x38, 0x93, 0xF7, 0xA5, 0x0A, 0xD6,
        0xA3, 0xF4, 0x1A, 0xBC, 0x2F, 0x07, 0x10, 0x95, 0x10, 0xA9, 0x79, 0x5F, 0xC6, 0xCF, 0x47,
        0x5A, 0x69, 0x3D, 0x7B, 0x5F, 0x26, 0xB8, 0xCF, 0xA2, 0xF7, 0x65, 0x86, 0x9C, 0x28, 0x7F,
        0xFE, 0xC3, 0xFB, 0x72, 0x84, 0xC0, 0xC9, 0xA8, 0xCA, 0xB7, 0xC1, 0x4D, 0xA0, 0x58, 0x93,
        0x32, 0x7B, 0x5F, 0xCE, 0xC0, 0xB3, 0x0F, 0xEC, 0xE6, 0x7D, 0xB9, 0xC0, 0xB0, 0x10, 0x6B,
        0xAE, 0xDE, 0x97, 0x05, 0x4A, 0xE7, 0x8E, 0x21, 0x7A, 0x5F, 0xAE, 0x80, 0x5A, 0x58, 0xEA,
        0xFC, 0xF2, 0x5D, 0xBE, 0x96, 0x6D, 0xF9, 0xB7, 0xCA, 0x7F, 0x01, 0x26, 0x09, 0xD5, 0xD2,
        0xE0, 0x03, 0x00, 0x00,
    ];

    #[tokio::test]
    async fn test_fetch_html_head_prefix_headers_content_type_early_head_stop_and_gzip() {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        let safe = SafeHttpClient::new(Duration::from_secs(5)).unwrap();

        // 1. SSRF loopback blocked before network
        let loopback = Url::parse("http://127.0.0.1/page").unwrap();
        assert!(matches!(
            safe.fetch_html_head_prefix(&loopback, 128 * 1024).await.unwrap_err(),
            HttpFetchError::BlockedUrl(_)
        ));

        // 2. Request headers: Accept prefers HTML, Accept-Encoding: identity, NO cookies even on YouTube
        let yt = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
        let req = safe.build_html_head_prefix_request(&safe.client, &yt).build().unwrap();
        assert_eq!(
            req.headers().get(reqwest::header::ACCEPT).unwrap().to_str().unwrap(),
            HTML_HEAD_PREFIX_ACCEPT
        );
        assert_eq!(
            req.headers().get(reqwest::header::ACCEPT_ENCODING).unwrap().to_str().unwrap(),
            "identity"
        );
        assert!(
            req.headers().get(reqwest::header::COOKIE).is_none(),
            "head prefix preview fetcher must never send cookies"
        );

        let raw_client = reqwest::Client::builder().no_proxy().build().unwrap();

        // 3. Non-HTML Content-Type returns Ok(None) immediately without reading body
        for non_html_ct in ["application/pdf", "image/png", "application/json", "video/mp4"] {
            let (addr, _rx) = serve_http_response(non_html_ct, None, vec![b'X'; 4096]).await;
            let resp = raw_client.get(format!("http://{addr}/bin")).send().await.unwrap();
            let res = SafeHttpClient::read_html_head_prefix_response(resp, 1024).await.unwrap();
            assert_eq!(res, None, "non-HTML Content-Type {non_html_ct} must return Ok(None)");
        }

        // 4. Uncompressed HTML stops early at </HEAD> even when Content-Length >> max_bytes
        //    and server streams huge body after </HEAD>
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server_task = tokio::spawn(async move {
            if let Ok((mut stream, _)) = listener.accept().await {
                let mut req_buf = [0u8; 1024];
                let _ = stream.read(&mut req_buf).await;
                let head_part1 = b"<!doctype html><html><head><meta property=\"og:image\" content=\"https://cdn.example.com/early.jpg\"></he";
                let head_part2 = b"AD><body>";
                let huge_total_len = head_part1.len() + head_part2.len() + 10_000_000;
                let headers = format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {huge_total_len}\r\nConnection: close\r\n\r\n"
                );
                let _ = stream.write_all(headers.as_bytes()).await;
                let _ = stream.write_all(head_part1).await;
                let _ = stream.flush().await;
                tokio::time::sleep(Duration::from_millis(15)).await;
                let _ = stream.write_all(head_part2).await;
                let _ = stream.flush().await;
                // Deliberately stall before sending the 10 MB body — reader MUST stop on </heAD>!
                tokio::time::sleep(Duration::from_secs(5)).await;
            }
        });
        let resp = raw_client.get(format!("http://{addr}/large")).send().await.unwrap();
        let early = tokio::time::timeout(
            Duration::from_secs(2),
            SafeHttpClient::read_html_head_prefix_response(resp, 4096),
        )
        .await
        .expect("must stop early at </head> without waiting for body")
        .unwrap()
        .unwrap();
        server_task.abort();
        assert!(early.html.contains("https://cdn.example.com/early.jpg"));
        assert_eq!(early.final_url.as_str(), format!("http://{addr}/large"));
    }

    #[tokio::test]
    async fn test_fetch_html_head_prefix_decodes_truncated_gzip_and_classifies_bot_challenge() {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        let raw_client = reqwest::Client::builder().no_proxy().build().unwrap();

        // 1. Server that ignores Accept-Encoding: identity and returns gzipped HTML larger than
        //    max_bytes still decodes the truncated gzip prefix cleanly!
        let (gz_addr, _rx) = serve_http_response(
            "text/html; charset=utf-8",
            Some("gzip"),
            GZIP_HTML_WITH_OG_IMAGE.to_vec(),
        )
        .await;
        let gz_resp = raw_client.get(format!("http://{gz_addr}/gz")).send().await.unwrap();
        // Limit to 256 wire/output bytes (smaller than the 439-byte compressed payload!)
        let gz_prefix =
            SafeHttpClient::read_html_head_prefix_response(gz_resp, 256).await.unwrap().unwrap();
        assert!(gz_prefix.html.contains("https://cdn.example.com/gz.webp"));
        assert!(gz_prefix.html.len() <= 256);

        // 2. Non-2xx status and Cloudflare bot challenge return typed errors
        let bot_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let bot_addr = bot_listener.local_addr().unwrap();
        tokio::spawn(async move {
            if let Ok((mut stream, _)) = bot_listener.accept().await {
                let mut buf = [0u8; 1024];
                let _ = stream.read(&mut buf).await;
                let _ = stream
                    .write_all(
                        b"HTTP/1.1 403 Forbidden\r\ncf-mitigated: challenge\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    )
                    .await;
            }
        });
        let bot_resp = raw_client.get(format!("http://{bot_addr}/cf")).send().await.unwrap();
        let bot_err =
            SafeHttpClient::read_html_head_prefix_response(bot_resp, 4096).await.unwrap_err();
        assert!(matches!(
            bot_err,
            HttpFetchError::BotChallenge { status: StatusCode::FORBIDDEN, .. }
        ));
    }

    #[test]
    fn test_head_end_scanner_skips_comments_rawtext_and_meta_attrs_even_byte_by_byte() {
        let html = concat!(
            "<!doctype html><html><head>",
            "<!-- commented </head> should be ignored -->",
            "<title>Guide to </head> tags</title>",
            "<style>/* </head> */ body { color: black; }</style>",
            r#"<script type="text/javascript" data-gt=">">const s = "</head>"; const t = "</scripting>";</script>"#,
            r#"<meta name="description" content="Explaining </head> behavior">"#,
            r#"<meta property="og:image" content="https://cdn.example.com/after-script.webp">"#,
            "</HEAD ><body><p>Body</p></body></html>",
        );
        let bytes = html.as_bytes();
        let expected_end = html.find("<body>").unwrap();
        assert_eq!(HeadEndScanner::new().feed(bytes), Some(expected_end));
        assert!(html[..expected_end].contains("https://cdn.example.com/after-script.webp"));

        // Incremental 1-byte feeding must produce the exact same split point.
        let mut scanner = HeadEndScanner::new();
        let mut found = None;
        for &b in bytes {
            if let Some(end) = scanner.feed(&[b]) {
                found = Some(end);
                break;
            }
        }
        assert_eq!(found, Some(expected_end));
    }

    #[tokio::test]
    async fn test_fetch_html_head_prefix_skips_missing_ct_binary_and_preserves_redirect_final_url()
    {
        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        let raw_client = reqwest::Client::builder().no_proxy().build().unwrap();

        let spawn_raw = |raw_resp: Vec<u8>| async move {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let addr = listener.local_addr().unwrap();
            tokio::spawn(async move {
                if let Ok((mut stream, _)) = listener.accept().await {
                    let mut buf = [0u8; 1024];
                    let _ = stream.read(&mut buf).await;
                    let _ = stream.write_all(&raw_resp).await;
                    let _ = stream.shutdown().await;
                }
            });
            addr
        };

        // 1. Missing Content-Type with PNG / ZIP / NUL binary payloads returns Ok(None)
        for binary_body in [
            b"\x89PNG\r\n\x1A\n\x00\x00\x00\x0DIHDRbinary".to_vec(),
            b"PK\x03\x04\x14\x00\x00\x00zipdata".to_vec(),
            b"random\x00binary\x00payload".to_vec(),
        ] {
            let mut raw = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                binary_body.len()
            )
            .into_bytes();
            raw.extend_from_slice(&binary_body);
            let addr = spawn_raw(raw).await;
            let resp = raw_client.get(format!("http://{addr}/blob")).send().await.unwrap();
            assert_eq!(
                SafeHttpClient::read_html_head_prefix_response(resp, 4096).await.unwrap(),
                None
            );
        }

        // 2. Missing Content-Type with UTF-16LE HTML still succeeds
        let utf16_html = r#"<html><head><meta property="og:image" content="https://cdn.example.com/u16.png"></head></html>"#;
        let mut utf16_bytes = vec![0xFFu8, 0xFE];
        for unit in utf16_html.encode_utf16() {
            utf16_bytes.extend_from_slice(&unit.to_le_bytes());
        }
        let mut u16_raw = format!(
            "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
            utf16_bytes.len()
        )
        .into_bytes();
        u16_raw.extend_from_slice(&utf16_bytes);
        let u16_addr = spawn_raw(u16_raw).await;
        let u16_resp = raw_client.get(format!("http://{u16_addr}/u16")).send().await.unwrap();
        let u16_prefix =
            SafeHttpClient::read_html_head_prefix_response(u16_resp, 4096).await.unwrap().unwrap();
        assert!(u16_prefix.html.contains("https://cdn.example.com/u16.png"));

        // 3. Redirect preserves post-redirect final_url
        let dest_body =
            r#"<html><head><meta property="og:image" content="/assets/hero.webp"></head></html>"#;
        let dest_raw = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{dest_body}",
            dest_body.len()
        )
        .into_bytes();
        let dest_addr = spawn_raw(dest_raw).await;
        let redir_raw = format!(
            "HTTP/1.1 302 Found\r\nLocation: http://{dest_addr}/posts/2026/article\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        )
        .into_bytes();
        let redir_addr = spawn_raw(redir_raw).await;
        let redir_resp = raw_client.get(format!("http://{redir_addr}/go")).send().await.unwrap();
        let redir_prefix = SafeHttpClient::read_html_head_prefix_response(redir_resp, 4096)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(
            redir_prefix.final_url.as_str(),
            format!("http://{dest_addr}/posts/2026/article")
        );
        assert!(redir_prefix.html.contains("/assets/hero.webp"));
    }

    #[tokio::test]
    #[allow(clippy::too_many_lines)]
    async fn test_permanent_redirect_tracking_and_default_accept_feed_json() {
        use std::sync::{Arc, Mutex};

        use tokio::io::{AsyncReadExt as _, AsyncWriteExt as _};

        assert!(
            DEFAULT_ACCEPT.contains("application/feed+json"),
            "DEFAULT_ACCEPT must advertise application/feed+json: {DEFAULT_ACCEPT}"
        );

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let dest_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let dest_addr = dest_listener.local_addr().unwrap();
        let recorded_headers = Arc::new(Mutex::new(Vec::<(String, String)>::new()));
        let routes = Arc::new(Mutex::new(std::collections::HashMap::<String, String>::new()));
        {
            let mut map = routes.lock().unwrap();
            map.insert(
                "/301-single".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation: /final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/308-single".to_owned(),
                "HTTP/1.1 308 Permanent Redirect\r\nLocation: /final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/301-then-308".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation: /308-single\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/nested/301-relative".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation: ../final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/301-proto-relative".to_owned(),
                format!(
                    "HTTP/1.1 301 Moved Permanently\r\nLocation: //{dest_addr}/final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                ),
            );
            map.insert(
                "/301-empty-location".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation:    \r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/301-to-304".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation: /returns-304\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/301-to-404".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation: /missing-404\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/301-to-500".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation: /error-500\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/returns-304".to_owned(),
                "HTTP/1.1 304 Not Modified\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/error-500".to_owned(),
                "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/301-then-302".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation: /302-single\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/302-single".to_owned(),
                "HTTP/1.1 302 Found\r\nLocation: /final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/302-then-301".to_owned(),
                "HTTP/1.1 302 Found\r\nLocation: /301-single\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/307-single".to_owned(),
                "HTTP/1.1 307 Temporary Redirect\r\nLocation: /final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/303-single".to_owned(),
                "HTTP/1.1 303 See Other\r\nLocation: /final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/loop".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation: /loop\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/ssrf".to_owned(),
                "HTTP/1.1 301 Moved Permanently\r\nLocation: http://127.0.0.1:9999/internal\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .to_owned(),
            );
            map.insert(
                "/final".to_owned(),
                "HTTP/1.1 200 OK\r\nContent-Type: application/xml\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                    .to_owned(),
            );
        }

        let routes_bg = Arc::clone(&routes);
        let headers_bg1 = Arc::clone(&recorded_headers);
        let server_task = tokio::spawn(async move {
            while let Ok((mut stream, _)) = listener.accept().await {
                let routes_conn = Arc::clone(&routes_bg);
                let hdrs = Arc::clone(&headers_bg1);
                tokio::spawn(async move {
                    let mut buf = [0u8; 2048];
                    let n = stream.read(&mut buf).await.unwrap_or(0);
                    let req = String::from_utf8_lossy(&buf[..n]).into_owned();
                    let path = req
                        .lines()
                        .next()
                        .and_then(|l| l.split_whitespace().nth(1))
                        .unwrap_or("/missing")
                        .to_owned();
                    hdrs.lock().unwrap().push((format!("origin1:{path}"), req));
                    let resp = routes_conn.lock().unwrap().get(&path).cloned().unwrap_or_else(|| {
                        "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .to_owned()
                    });
                    let _ = stream.write_all(resp.as_bytes()).await;
                    let _ = stream.shutdown().await;
                });
            }
        });

        let headers_bg2 = Arc::clone(&recorded_headers);
        let dest_task = tokio::spawn(async move {
            while let Ok((mut stream, _)) = dest_listener.accept().await {
                let hdrs = Arc::clone(&headers_bg2);
                tokio::spawn(async move {
                    let mut buf = [0u8; 2048];
                    let n = stream.read(&mut buf).await.unwrap_or(0);
                    let req = String::from_utf8_lossy(&buf[..n]).into_owned();
                    let path = req
                        .lines()
                        .next()
                        .and_then(|l| l.split_whitespace().nth(1))
                        .unwrap_or("/missing")
                        .to_owned();
                    hdrs.lock().unwrap().push((format!("origin2:{path}"), req));
                    let resp = "HTTP/1.1 200 OK\r\nContent-Type: application/xml\r\nContent-Length: 4\r\nConnection: close\r\n\r\ndest";
                    let _ = stream.write_all(resp.as_bytes()).await;
                    let _ = stream.shutdown().await;
                });
            }
        });

        let no_redir = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .unwrap();
        let safe = SafeHttpClient::new(Duration::from_secs(5)).unwrap();
        let run = |path: &str| {
            let client = no_redir.clone();
            let start = Url::parse(&format!("http://{addr}{path}")).unwrap();
            async move {
                follow_get_redirects_tracking_permanent(
                    &start,
                    true,
                    Duration::from_secs(5),
                    |hop_url, _, hop_timeout| {
                        let c = client.clone();
                        async move { Ok(c.get(hop_url).timeout(hop_timeout).send().await?) }
                    },
                    |_| Ok(()),
                )
                .await
            }
        };

        let expected_final = Url::parse(&format!("http://{addr}/final")).unwrap();
        let expected_dest = Url::parse(&format!("http://{dest_addr}/final")).unwrap();

        // Exclusive permanent chains (including relative & protocol-relative Location) report Some(final_url)
        for (perm_path, expected) in [
            ("/301-single", &expected_final),
            ("/308-single", &expected_final),
            ("/301-then-308", &expected_final),
            ("/nested/301-relative", &expected_final),
            ("/301-proto-relative", &expected_dest),
        ] {
            let tracked = run(perm_path).await.unwrap();
            assert_eq!(tracked.response.status(), StatusCode::OK);
            assert_eq!(
                tracked.permanent_redirect_url.as_ref(),
                Some(expected),
                "expected permanent for {perm_path}"
            );
        }

        // Any 302/303/307 hop in the chain yields None
        for non_perm_path in [
            "/301-then-302",
            "/302-then-301",
            "/302-single",
            "/307-single",
            "/303-single",
            "/final",
        ] {
            let tracked = run(non_perm_path).await.unwrap();
            assert_eq!(tracked.response.status(), StatusCode::OK);
            assert_eq!(
                tracked.permanent_redirect_url, None,
                "expected non-permanent for {non_perm_path}"
            );
        }

        // Empty / whitespace Location fails cleanly with RedirectFailed
        let empty_loc_err = run("/301-empty-location").await.unwrap_err();
        assert!(
            matches!(empty_loc_err, HttpFetchError::RedirectFailed { .. }),
            "expected RedirectFailed for blank Location, got: {empty_loc_err:?}"
        );

        // Conditional headers are sent on hop 0 and NEVER leaked across redirects (cross-host or
        // post-301), so `301 -> dest` fetches a fresh 200 body with zero conditional headers on hop 1.
        recorded_headers.lock().unwrap().clear();
        let cross_host_res = safe
            .execute_conditional_text_fetch(
                &no_redir,
                &Url::parse(&format!("http://{addr}/301-proto-relative")).unwrap(),
                1024,
                Some("\"etag-v1\""),
                Some("Wed, 21 Oct 2015 07:28:00 GMT"),
                |_| Ok(()),
            )
            .await
            .unwrap();
        assert!(matches!(
            cross_host_res,
            ConditionalTextResponse::Modified {
                ref text,
                permanent_redirect_url: Some(ref perm),
                ..
            } if text == "dest" && perm == &expected_dest
        ));
        {
            let log = recorded_headers.lock().unwrap();
            assert_eq!(log.len(), 2, "expected exactly 2 hops: {log:?}");
            let hop0_lower = log[0].1.to_ascii_lowercase();
            let hop1_lower = log[1].1.to_ascii_lowercase();
            drop(log);
            assert!(hop0_lower.contains("if-none-match: \"etag-v1\""));
            assert!(hop0_lower.contains("if-modified-since:"));
            assert!(
                !hop1_lower.contains("if-none-match:"),
                "hop 1 leaked If-None-Match: {hop1_lower}"
            );
            assert!(
                !hop1_lower.contains("if-modified-since:"),
                "hop 1 leaked If-Modified-Since: {hop1_lower}"
            );
        }

        // Direct 304 on hop 0 with conditional validators yields NotModified
        let direct_304 = safe
            .execute_conditional_text_fetch(
                &no_redir,
                &Url::parse(&format!("http://{addr}/returns-304")).unwrap(),
                1024,
                Some("\"etag-v1\""),
                None,
                |_| Ok(()),
            )
            .await
            .unwrap();
        assert_eq!(direct_304, ConditionalTextResponse::NotModified);

        // `301 -> 304`, `301 -> 404`, and `301 -> 500` MUST fail with HttpStatus (never blindly
        // return NotModified or persist a permanent redirect without a valid 200 body).
        for (path, expected_status) in [
            ("/301-to-304", StatusCode::NOT_MODIFIED),
            ("/301-to-404", StatusCode::NOT_FOUND),
            ("/301-to-500", StatusCode::INTERNAL_SERVER_ERROR),
        ] {
            let err = safe
                .execute_conditional_text_fetch(
                    &no_redir,
                    &Url::parse(&format!("http://{addr}{path}")).unwrap(),
                    1024,
                    Some("\"etag-v1\""),
                    None,
                    |_| Ok(()),
                )
                .await
                .unwrap_err();
            assert!(
                matches!(err, HttpFetchError::HttpStatus { status } if status == expected_status),
                "expected HttpStatus({expected_status}) for {path}, got: {err:?}"
            );
        }

        // Expired total deadline bails out BEFORE sending hop 1 with retryable TimedOut
        let mut hop_calls = 0usize;
        let timeout_err = follow_get_redirects_tracking_permanent(
            &Url::parse(&format!("http://{addr}/301-single")).unwrap(),
            true,
            Duration::from_millis(40),
            |hop_url, _, hop_timeout| {
                hop_calls += 1;
                let c = no_redir.clone();
                async move {
                    let resp = c.get(hop_url).timeout(hop_timeout).send().await?;
                    tokio::time::sleep(Duration::from_millis(60)).await;
                    Ok(resp)
                }
            },
            |_| Ok(()),
        )
        .await
        .unwrap_err();
        assert!(matches!(timeout_err, HttpFetchError::TimedOut), "got: {timeout_err:?}");
        assert!(timeout_err.is_retryable());
        assert_eq!(hop_calls, 1, "expired deadline must bail out before sending hop 1");

        // Exceeding MAX_REDIRECT_HOPS fails cleanly as non-retryable RedirectFailed
        let loop_err = run("/loop").await.unwrap_err();
        assert!(matches!(loop_err, HttpFetchError::RedirectFailed { .. }), "got: {loop_err:?}");
        assert!(!loop_err.is_retryable());
        assert_eq!(
            crate::util::url_guard::sanitize_upstream_error(&anyhow::Error::from(loop_err)),
            "Upstream redirect blocked or exceeded redirect limit"
        );

        // SSRF validator blocks private redirect targets before connecting
        let ssrf_start = Url::parse(&format!("http://{addr}/ssrf")).unwrap();
        let ssrf_err = follow_get_redirects_tracking_permanent(
            &ssrf_start,
            true,
            Duration::from_secs(5),
            |hop_url, _, hop_timeout| {
                let c = no_redir.clone();
                async move { Ok(c.get(hop_url).timeout(hop_timeout).send().await?) }
            },
            |next| Ok(validate_public_url(next)?),
        )
        .await
        .unwrap_err();
        assert!(matches!(ssrf_err, HttpFetchError::BlockedUrl(_)), "got: {ssrf_err:?}");

        server_task.abort();
        dest_task.abort();
    }
}
