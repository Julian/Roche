use std::{
    error::Error as _, future::Future, net::SocketAddr, pin::Pin, sync::Arc, time::Duration,
};

use encoding_rs::{Encoding, UTF_8, UTF_16BE, UTF_16LE, WINDOWS_1252};
use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use thiserror::Error;
use url::Url;

use super::classify::is_valid_pdf_bytes;
use crate::util::{
    media_urls::{is_youtube_feed_url, is_youtube_host},
    url_guard::{SsrfBlockedError, is_global_ip, validate_public_url},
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

    #[error("Outbound HTTP request to {url} blocked in offline mode")]
    OfflineModeBlocked { url: String },

    #[error("Invalid outbound HTTP header '{name}'")]
    InvalidHeader { name: String },
}

impl HttpFetchError {
    /// Returns `true` when retrying the request after backoff is likely to succeed (e.g. HTTP 429,
    /// HTTP 408, 5xx responses, or transient transport errors that are not redirect/DNS-SSRF blocks).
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
                let mut cur: Option<&(dyn std::error::Error + 'static)> = err.source();
                while let Some(source) = cur {
                    if source.is::<SsrfBlockedError>() {
                        return false;
                    }
                    if let Some(io_err) = source.downcast_ref::<std::io::Error>()
                        && io_err.kind() == std::io::ErrorKind::PermissionDenied
                    {
                        return false;
                    }
                    cur = source.source();
                }
                true
            }
            Self::BlockedUrl(_)
            | Self::DisallowedContentType { .. }
            | Self::ContentLengthExceeded { .. }
            | Self::BodyLimitExceeded { .. }
            | Self::InvalidPdfMagic { .. }
            | Self::BinaryHtmlResponse { .. }
            | Self::OfflineModeBlocked { .. }
            | Self::InvalidHeader { .. } => false,
        }
    }

    /// Returns `true` when an HTML fetch was rejected specifically because the upstream responded
    /// with `application/pdf`.
    #[must_use]
    pub fn is_pdf_content_type(&self) -> bool {
        matches!(self, Self::DisallowedContentType { mime, .. } if mime.eq_ignore_ascii_case("application/pdf"))
    }
}

/// Custom DNS resolver for `reqwest` that validates every resolved IP address against
/// [`is_global_ip`] at socket connection time.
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
        if !is_global_ip(addr.ip()) {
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

/// Shared SSRF-hardened HTTP client enforcing [`SafeDnsResolver`], redirect validation,
/// per-request timeouts, and response body size limits over a single `reqwest::Client` pool.
#[derive(Debug, Clone)]
pub struct SafeHttpClient {
    client: reqwest::Client,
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
            match self.fetch_text(url, max_bytes).await {
                Ok(text) => Ok(text),
                Err(HttpFetchError::HttpStatus { status })
                    if status == reqwest::StatusCode::NOT_FOUND =>
                {
                    Err(TextFetchError::NotFound)
                }
                Err(err) if err.is_retryable() => Err(TextFetchError::Retryable),
                Err(_) => Err(TextFetchError::Failed),
            }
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
    Modified { text: String, etag: Option<String>, last_modified: Option<String> },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FetchValidation {
    Raw,
    HtmlText,
    PdfMagic,
}

const DEFAULT_USER_AGENT: &str = "Mozilla/5.0 (compatible; Roche/0.1)";
const DEFAULT_ACCEPT: &str = "application/rss+xml, application/atom+xml, application/xml, text/xml, text/html, application/xhtml+xml, */*;q=0.8";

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

    /// Returns a lightweight clone sharing the same underlying `reqwest` connection pool with a
    /// different per-request timeout.
    #[must_use]
    pub fn with_timeout(&self, timeout: Duration) -> Self {
        Self { client: self.client.clone(), timeout, redirects_enabled: self.redirects_enabled }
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
            reqwest::header::ACCEPT_LANGUAGE,
            reqwest::header::HeaderValue::from_static("en-US,en;q=0.9"),
        );

        let redirect_policy = if redirects_enabled {
            Self::redirect_policy()
        } else {
            reqwest::redirect::Policy::none()
        };
        let client = reqwest::Client::builder()
            .no_proxy()
            .timeout(timeout)
            .dns_resolver(Arc::new(SafeDnsResolver))
            .redirect(redirect_policy)
            .default_headers(default_headers)
            .user_agent(user_agent)
            .build()?;
        Ok(Self { client, timeout, redirects_enabled })
    }

    #[cfg(test)]
    fn reject_live_test_ip_literal(url: &Url) -> Result<(), HttpFetchError> {
        if matches!(url.host(), Some(url::Host::Ipv4(_) | url::Host::Ipv6(_))) {
            return Err(HttpFetchError::OfflineModeBlocked { url: url.to_string() });
        }
        Ok(())
    }

    pub async fn fetch_bytes(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<Vec<u8>, HttpFetchError> {
        self.fetch_bytes_with_validation(url, max_bytes, FetchValidation::Raw).await
    }

    pub async fn fetch_pdf_bytes(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<Vec<u8>, HttpFetchError> {
        self.fetch_bytes_with_validation(url, max_bytes, FetchValidation::PdfMagic).await
    }

    pub async fn fetch_text(&self, url: &Url, max_bytes: usize) -> Result<String, HttpFetchError> {
        let bytes = self.fetch_bytes(url, max_bytes).await?;
        Ok(Self::decode_xml_or_text_bytes(&bytes))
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
        let mut req = self.client.get(url.clone()).timeout(self.timeout);
        let mut sent_conditional = false;
        for (header_name, raw_val) in [
            (reqwest::header::IF_NONE_MATCH, etag),
            (reqwest::header::IF_MODIFIED_SINCE, last_modified),
        ] {
            if let Some(clean) = raw_val.map(str::trim).filter(|s| !s.is_empty())
                && let Ok(val) = reqwest::header::HeaderValue::from_str(clean)
            {
                req = req.header(header_name, val);
                sent_conditional = true;
            }
        }
        let response = req.send().await?;
        if sent_conditional && response.status() == reqwest::StatusCode::NOT_MODIFIED {
            return Ok(ConditionalTextResponse::NotModified);
        }
        let resp_etag = response
            .headers()
            .get(reqwest::header::ETAG)
            .and_then(|v| v.to_str().ok())
            .map(|s| s.trim().to_owned())
            .filter(|s| !s.is_empty() && s.len() <= 256);
        let resp_last_modified = response
            .headers()
            .get(reqwest::header::LAST_MODIFIED)
            .and_then(|v| v.to_str().ok())
            .map(|s| s.trim().to_owned())
            .filter(|s| !s.is_empty() && s.len() <= 256);
        let bytes =
            Self::read_validated_response_bytes(url, response, max_bytes, FetchValidation::Raw)
                .await?;
        Ok(ConditionalTextResponse::Modified {
            text: Self::decode_xml_or_text_bytes(&bytes),
            etag: resp_etag,
            last_modified: resp_last_modified,
        })
    }

    #[must_use]
    pub fn decode_xml_or_text_bytes(bytes: &[u8]) -> String {
        let decoded = if let Some((enc, bom_len)) = Encoding::for_bom(bytes) {
            enc.decode_without_bom_handling(&bytes[bom_len..]).0.into_owned()
        } else {
            match bytes {
                [b0, 0, b2, 0, ..] if *b0 != 0 && *b2 != 0 => {
                    UTF_16LE.decode_without_bom_handling(bytes).0.into_owned()
                }
                [0, b1, 0, b3, ..] if *b1 != 0 && *b3 != 0 => {
                    UTF_16BE.decode_without_bom_handling(bytes).0.into_owned()
                }
                _ => Self::sniff_declared_encoding(bytes).map_or_else(
                    || {
                        std::str::from_utf8(bytes).map_or_else(
                            |_| WINDOWS_1252.decode_without_bom_handling(bytes).0.into_owned(),
                            str::to_owned,
                        )
                    },
                    |declared| declared.decode_without_bom_handling(bytes).0.into_owned(),
                ),
            }
        };

        let trimmed = decoded.trim_start_matches('\u{FEFF}').trim_start();
        if let Some(prolog_end) = trimmed.find("?>")
            && trimmed.starts_with("<?xml")
        {
            let prolog = &trimmed[..prolog_end + 2];
            if let Some(normalized_prolog) = Self::normalize_xml_prolog_encoding(prolog) {
                return format!("{normalized_prolog}{}", &trimmed[prolog_end + 2..]);
            }
        }
        trimmed.to_owned()
    }

    fn resolve_declared_encoding(label: &str) -> Option<&'static Encoding> {
        let enc = Encoding::for_label(label.trim().as_bytes())?;
        // Per WHATWG HTML §13.2.3.2, non-ASCII-compatible labels (such as UTF-16LE/BE) declared
        // inside an ASCII-compatible byte stream are remapped to UTF-8 so mislabeled UTF-8
        // documents are never decoded into UTF-16 garbage.
        Some(if enc.is_ascii_compatible() { enc } else { UTF_8 })
    }

    fn starts_with_ascii_tag(slice: &str, prefix: &str, allow_end_or_gt: bool) -> bool {
        let Some(head) = slice.get(..prefix.len()) else {
            return false;
        };
        if !head.eq_ignore_ascii_case(prefix) {
            return false;
        }
        match slice.as_bytes().get(prefix.len()) {
            Some(&b) if b.is_ascii_whitespace() || b == b'/' => true,
            Some(b'>') | None => allow_end_or_gt,
            Some(_) => false,
        }
    }

    fn sniff_declared_encoding(bytes: &[u8]) -> Option<&'static Encoding> {
        let head = &bytes[..bytes.len().min(1024)];
        let ascii: String =
            head.iter().map(|&b| if b.is_ascii() { char::from(b) } else { ' ' }).collect();
        let trimmed = ascii.trim_start();
        if let Some(prolog_end) = trimmed.find("?>")
            && trimmed.starts_with("<?xml")
            && trimmed.as_bytes().get(5).is_some_and(u8::is_ascii_whitespace)
            && let Some((attrs, _)) = Self::parse_tag_attrs(&trimmed[5..prolog_end], false)
            && let Some(&(_, label)) =
                attrs.iter().find(|(k, _)| k.eq_ignore_ascii_case("encoding"))
        {
            return Self::resolve_declared_encoding(label);
        }

        let mut cursor = 0usize;
        while let Some(rel) = ascii[cursor..].find('<') {
            let tag_start = cursor + rel;
            let rest = &ascii[tag_start..];
            if let Some(after_comment_open) = rest.strip_prefix("<!--") {
                let Some(end_rel) = after_comment_open.find("-->") else {
                    break;
                };
                cursor = tag_start + 4 + end_rel + 3;
                continue;
            }
            if Self::starts_with_ascii_tag(rest, "</head", true)
                || Self::starts_with_ascii_tag(rest, "<body", true)
            {
                break;
            }
            if Self::starts_with_ascii_tag(rest, "<meta", false) {
                let Some((attrs, consumed)) = Self::parse_tag_attrs(&rest[5..], true) else {
                    break;
                };
                if let Some(label) = Self::extract_charset_from_meta_attrs(&attrs)
                    && let Some(enc) = Self::resolve_declared_encoding(label)
                {
                    return Some(enc);
                }
                cursor = tag_start + 5 + consumed;
                continue;
            }
            cursor = tag_start + 1;
        }
        None
    }

    fn parse_tag_attrs(
        input: &str,
        require_closing_gt: bool,
    ) -> Option<(Vec<(&str, &str)>, usize)> {
        let bytes = input.as_bytes();
        let mut pos = 0usize;
        let mut attrs = Vec::new();
        while pos < bytes.len() {
            while pos < bytes.len() && (bytes[pos].is_ascii_whitespace() || bytes[pos] == b'/') {
                pos += 1;
            }
            if pos >= bytes.len() {
                break;
            }
            if bytes[pos] == b'>' {
                return Some((attrs, pos + 1));
            }
            if bytes[pos] == b'=' {
                pos += 1;
                continue;
            }
            let name_start = pos;
            while pos < bytes.len()
                && !bytes[pos].is_ascii_whitespace()
                && !matches!(bytes[pos], b'=' | b'>' | b'/')
            {
                pos += 1;
            }
            let name = &input[name_start..pos];
            while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
                pos += 1;
            }
            if pos >= bytes.len() || bytes[pos] != b'=' {
                continue;
            }
            pos += 1;
            while pos < bytes.len() && bytes[pos].is_ascii_whitespace() {
                pos += 1;
            }
            if pos >= bytes.len() {
                break;
            }
            if matches!(bytes[pos], b'"' | b'\'') {
                let quote = bytes[pos];
                pos += 1;
                let val_start = pos;
                while pos < bytes.len() && bytes[pos] != quote {
                    pos += 1;
                }
                if pos >= bytes.len() {
                    break;
                }
                attrs.push((name, &input[val_start..pos]));
                pos += 1;
            } else if bytes[pos] != b'>' {
                let val_start = pos;
                while pos < bytes.len() && !bytes[pos].is_ascii_whitespace() && bytes[pos] != b'>' {
                    pos += 1;
                }
                let raw = &input[val_start..pos];
                let val = if bytes.get(pos) == Some(&b'>') {
                    raw.strip_suffix('/').unwrap_or(raw)
                } else {
                    raw
                };
                attrs.push((name, val));
            }
        }
        (!require_closing_gt).then_some((attrs, pos))
    }

    fn extract_charset_from_meta_attrs<'a>(attrs: &[(&'a str, &'a str)]) -> Option<&'a str> {
        if let Some(&(_, charset)) = attrs.iter().find(|(k, _)| k.eq_ignore_ascii_case("charset")) {
            let trimmed = charset.trim();
            if !trimmed.is_empty() {
                return Some(trimmed);
            }
        }
        let is_content_type = attrs
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case("http-equiv"))
            .is_some_and(|(_, v)| v.trim().eq_ignore_ascii_case("content-type"));
        if !is_content_type {
            return None;
        }
        let (_, content) = attrs.iter().find(|(k, _)| k.eq_ignore_ascii_case("content"))?;
        Self::extract_charset_from_content_type(content)
    }

    fn extract_charset_from_content_type(content: &str) -> Option<&str> {
        let lower = content.to_ascii_lowercase();
        let bytes = content.as_bytes();
        let mut search = 0usize;
        while let Some(rel) = lower[search..].find("charset") {
            let idx = search + rel;
            let after_kw = idx + "charset".len();
            search = after_kw;
            if idx > 0 && bytes[idx - 1] != b';' && !bytes[idx - 1].is_ascii_whitespace() {
                continue;
            }
            let rest = content[after_kw..].trim_start_matches(|c: char| c.is_ascii_whitespace());
            let Some(after_eq) = rest.strip_prefix('=') else {
                continue;
            };
            let val = after_eq.trim_start_matches(|c: char| c.is_ascii_whitespace());
            if let Some(quote) =
                val.as_bytes().first().copied().filter(|&b| matches!(b, b'"' | b'\''))
            {
                let inner = &val[1..];
                let end = inner.find(char::from(quote))?;
                let label = inner[..end].trim();
                return (!label.is_empty()).then_some(label);
            }
            let end = val.find(|c: char| c.is_ascii_whitespace() || c == ';').unwrap_or(val.len());
            let label = val[..end].trim();
            return (!label.is_empty()).then_some(label);
        }
        None
    }

    fn normalize_xml_prolog_encoding(prolog: &str) -> Option<String> {
        let lower = prolog.to_ascii_lowercase();
        let enc_idx = lower.find("encoding")?;
        let quote_offset = prolog[enc_idx..].find(['"', '\''])?;
        let quote_pos = enc_idx + quote_offset;
        let quote_char = prolog.as_bytes()[quote_pos] as char;
        let end_offset = prolog[quote_pos + 1..].find(quote_char)?;
        let end_pos = quote_pos + 1 + end_offset;
        let declared = prolog[quote_pos + 1..end_pos].trim();
        if declared.eq_ignore_ascii_case("utf-8") || declared.eq_ignore_ascii_case("utf8") {
            return None;
        }
        Some(format!("{}UTF-8{}", &prolog[..=quote_pos], &prolog[end_pos..]))
    }

    pub async fn fetch_html_text(
        &self,
        url: &Url,
        max_bytes: usize,
    ) -> Result<String, HttpFetchError> {
        let bytes =
            self.fetch_bytes_with_validation(url, max_bytes, FetchValidation::HtmlText).await?;
        if is_valid_pdf_bytes(&bytes) || bytes.contains(&0) {
            return Err(HttpFetchError::BinaryHtmlResponse { url: url.to_string() });
        }
        Ok(Self::decode_xml_or_text_bytes(&bytes))
    }

    /// Probes a candidate favicon URL using SSRF-safe GET, verifying an HTTP 2xx response
    /// with a valid image/SVG Content-Type and non-empty image magic bytes (reading only a small
    /// prefix so large PNGs do not consume memory or fail size limits).
    pub async fn probe_favicon_image(&self, url: &Url) -> Result<bool, HttpFetchError> {
        const FAVICON_SNIFF_BYTES: usize = 4_096;

        validate_public_url(url)?;
        #[cfg(test)]
        Self::reject_live_test_ip_literal(url)?;
        let mut response = self
            .client
            .get(url.clone())
            .timeout(self.timeout)
            .header(
                reqwest::header::ACCEPT,
                reqwest::header::HeaderValue::from_static(
                    "image/avif, image/webp, image/apng, image/svg+xml, image/*, */*;q=0.5",
                ),
            )
            .send()
            .await?;
        if !response.status().is_success() {
            return Ok(false);
        }
        let content_type = response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .map(str::to_owned);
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
        let bytes =
            Self::read_validated_response_bytes(url, response, max_bytes, FetchValidation::Raw)
                .await?;
        Ok(String::from_utf8_lossy(&bytes).into_owned())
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

        let mut req = self.client.post(parsed).timeout(self.timeout).header(
            reqwest::header::CONTENT_TYPE,
            reqwest::header::HeaderValue::from_static("application/x-www-form-urlencoded"),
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
        let buffer = read_bounded_response_bytes(response, MAX_FORM_RESPONSE_BYTES).await?;

        Ok((status, String::from_utf8_lossy(&buffer).into_owned()))
    }

    async fn fetch_bytes_with_validation(
        &self,
        url: &Url,
        max_bytes: usize,
        validation: FetchValidation,
    ) -> Result<Vec<u8>, HttpFetchError> {
        validate_public_url(url)?;
        #[cfg(test)]
        Self::reject_live_test_ip_literal(url)?;
        let mut req = self.client.get(url.clone()).timeout(self.timeout);
        if should_send_youtube_consent_cookie(url) {
            req = req.header(
                reqwest::header::COOKIE,
                reqwest::header::HeaderValue::from_static(YOUTUBE_CONSENT_COOKIE),
            );
        }
        let response = req.send().await?;
        Self::read_validated_response_bytes(url, response, max_bytes, validation).await
    }

    async fn read_validated_response_bytes(
        url: &Url,
        response: reqwest::Response,
        max_bytes: usize,
        validation: FetchValidation,
    ) -> Result<Vec<u8>, HttpFetchError> {
        let response_status = response.status();
        if !response_status.is_success() {
            return Err(HttpFetchError::HttpStatus { status: response_status });
        }
        if validation == FetchValidation::HtmlText
            && let Some(ct_header) = response.headers().get(reqwest::header::CONTENT_TYPE)
            && let Ok(ct_str) = ct_header.to_str()
        {
            let mime = ct_str.split(';').next().unwrap_or("").trim().to_ascii_lowercase();
            if !mime.is_empty()
                && !matches!(mime.as_str(), "text/html" | "application/xhtml+xml" | "text/plain")
            {
                return Err(HttpFetchError::DisallowedContentType { url: url.to_string(), mime });
            }
        }

        let require_pdf_magic = validation == FetchValidation::PdfMagic;
        let mut checked_pdf_magic = false;
        let buffer = read_bounded_response_bytes_with(response, max_bytes, |buf| {
            if require_pdf_magic && !checked_pdf_magic && buf.len() >= 5 {
                if !is_valid_pdf_bytes(buf) {
                    return Err(HttpFetchError::InvalidPdfMagic { url: url.to_string() });
                }
                checked_pdf_magic = true;
            }
            Ok(())
        })
        .await?;
        if require_pdf_magic && !is_valid_pdf_bytes(&buffer) {
            return Err(HttpFetchError::InvalidPdfMagic { url: url.to_string() });
        }
        Ok(buffer)
    }

    fn redirect_policy() -> reqwest::redirect::Policy {
        reqwest::redirect::Policy::custom(|attempt| {
            if attempt.previous().len() >= 5 {
                return attempt.error("Too many redirects");
            }
            if let Err(err) = validate_public_url(attempt.url()) {
                return attempt.error(err);
            }
            attempt.follow()
        })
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
        let decoded = SafeHttpClient::decode_xml_or_text_bytes(&utf16le);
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
        let decoded_xml = SafeHttpClient::decode_xml_or_text_bytes(&latin1_xml);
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
        let decoded_html = SafeHttpClient::decode_xml_or_text_bytes(&win1252_html);
        assert!(decoded_html.contains("Roche™ it’s live"), "got: {decoded_html}");

        // Undeclared non-UTF-8 bytes fall back to Windows-1252 rather than U+FFFD
        let undeclared = b"Bj\xF6rk \x97 Post";
        assert_eq!(SafeHttpClient::decode_xml_or_text_bytes(undeclared), "Björk — Post");
    }

    #[test]
    fn test_decode_xml_or_text_bytes_html_meta_prescan_hardening() {
        // 1. Valid UTF-8 HTML with charset=... inside a description meta tag stays UTF-8.
        let desc_html = "<!doctype html><html><head><meta name=\"description\" content=\"Why charset=iso-8859-1 fails\"></head><body>Café — résumé</body></html>";
        let decoded_desc = SafeHttpClient::decode_xml_or_text_bytes(desc_html.as_bytes());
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
        let decoded_decoys = SafeHttpClient::decode_xml_or_text_bytes(decoys_html.as_bytes());
        assert!(decoded_decoys.contains("Café — résumé"), "got: {decoded_decoys}");

        // 3. Valid UTF-8 HTML declaring <meta charset="utf-16"> is remapped to UTF-8.
        let utf16_meta_html = "<!doctype html><html><head><meta charset=\"utf-16\"></head><body>Café — résumé</body></html>";
        let decoded_utf16_meta =
            SafeHttpClient::decode_xml_or_text_bytes(utf16_meta_html.as_bytes());
        assert!(decoded_utf16_meta.contains("Café — résumé"), "got: {decoded_utf16_meta}");

        // 4. Windows-1252 HTML with http-equiv="Content-Type" decodes as Windows-1252.
        let mut http_equiv_html = b"<!doctype html><html><head><meta http-equiv=\"Content-Type\" content=\"text/html; charset=windows-1252\"></head><body>Caf".to_vec();
        http_equiv_html.push(0xE9);
        http_equiv_html.extend_from_slice(b" Roche");
        http_equiv_html.push(0x99);
        http_equiv_html.extend_from_slice(b" it");
        http_equiv_html.push(0x92);
        http_equiv_html.extend_from_slice(b"s live</body></html>");
        let decoded_http_equiv = SafeHttpClient::decode_xml_or_text_bytes(&http_equiv_html);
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

        let dns_err = online_in_test.fetch_text(&youtube, 1024).await.unwrap_err();
        assert!(!dns_err.is_retryable());
        let dns_chain = format!("{:?}", anyhow::Error::from(dns_err));
        assert!(
            dns_chain.contains("Refused live DNS resolution"),
            "expected unit-test DNS guard error, got: {dns_chain}"
        );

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

        // Verify validate_resolved_addrs rejects empty and private IPs while allowing global IPs.
        assert!(validate_resolved_addrs("empty.example", Vec::new()).is_err());
        assert!(
            validate_resolved_addrs("priv.example", vec!["127.0.0.1:0".parse().unwrap()]).is_err()
        );
        assert_eq!(
            validate_resolved_addrs("pub.example", vec!["93.184.216.34:0".parse().unwrap()])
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
}
