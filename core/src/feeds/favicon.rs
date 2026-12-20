use std::collections::HashSet;

use url::{Host, Url};

use crate::{
    domain::FeedType,
    html::{
        dom::{DomElement, DomNode, parse_html_document},
        policy::META_CLEAN_CONTENT_TAGS,
    },
    media_urls::{has_disallowed_image_scheme, is_emoji_image_url, is_tracking_image_url},
    url_guard::{
        MAX_SYNC_URL_LEN, bracket_ipv6_host, clean_display_host, has_ascii_control_byte,
        parse_public_url, resolve_public_url, validate_public_host, validate_public_url,
    },
};

const FAVICON_TRACKING_PATH_MARKERS: [&str; 7] =
    ["/1x1.", "/1x1/", "/spacer.", "/blank.gif", "/blank.png", "/pixel.gif", "/pixel.png"];

const FEED_PROXY_HOSTS: [&str; 22] = [
    "feeds.feedburner.com",
    "feeds2.feedburner.com",
    "feedproxy.google.com",
    "feedburner.google.com",
    "feeds.megaphone.fm",
    "feeds.simplecast.com",
    "feeds.transistor.fm",
    "anchor.fm",
    "feeds.acast.com",
    "rss.acast.com",
    "feeds.buzzsprout.com",
    "rss.buzzsprout.com",
    "feeds.captivate.fm",
    "feeds.libsyn.com",
    "feeds.fireside.fm",
    "feeds.redcircle.com",
    "feeds.soundcloud.com",
    "feeds.podbean.com",
    "feed.podbean.com",
    "feeds.spreaker.com",
    "rss.art19.com",
    "omnycontent.com",
];

/// Resolves a `DuckDuckGo` fallback favicon URL for public non-IP domain names, blocking private,
/// local, tailnet, non-HTTP(S), and raw IP hosts so internal hostnames are never leaked.
#[must_use]
fn resolve_fallback_favicon_url(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") {
        return None;
    }
    let Host::Domain(domain) = parsed.host()? else {
        return None;
    };
    validate_public_host(&Host::Domain(domain)).ok()?;
    let clean = clean_display_host(domain)?;
    Some(format!("https://icons.duckduckgo.com/ip3/{clean}.ico"))
}

/// Returns `true` when `url`'s path ends with `.svg` or `.svgz` (ASCII case-insensitive),
/// ignoring any query string or fragment.
#[must_use]
pub fn is_svg_favicon_url(url: &str) -> bool {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return false;
    }
    let path_part = Url::parse(trimmed).map_or_else(
        |_| {
            trimmed
                .split('#')
                .next()
                .unwrap_or(trimmed)
                .split('?')
                .next()
                .unwrap_or(trimmed)
                .to_owned()
        },
        |parsed| parsed.path().to_owned(),
    );
    std::path::Path::new(&path_part)
        .extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case("svg") || ext.eq_ignore_ascii_case("svgz"))
}

/// Returns `true` when `host` is a known third-party feed-hosting or feed-proxy domain.
///
/// Examples include `FeedBurner`, Megaphone, Simplecast, Transistor, Anchor, Acast, and Buzzsprout,
/// whose origin favicon represents the hosting platform rather than the publisher.
#[must_use]
pub fn is_feed_proxy_host(host: &str) -> bool {
    let normalized = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if normalized.is_empty() {
        return false;
    }
    normalized == "feedburner.com"
        || normalized.ends_with(".feedburner.com")
        || normalized.ends_with(".omnycontent.com")
        || FEED_PROXY_HOSTS.contains(&normalized.as_str())
}

fn is_favicon_noise_url(parsed: &Url) -> bool {
    let full = parsed.as_str();
    if is_emoji_image_url(full) || is_tracking_image_url(full) {
        return true;
    }
    if full.to_ascii_lowercase().contains("twemoji") {
        return true;
    }
    let path_lower = parsed.path().to_ascii_lowercase();
    FAVICON_TRACKING_PATH_MARKERS.iter().any(|marker| path_lower.contains(marker))
}

/// Resolves and validates a candidate favicon/feed-icon URL against an optional `base_url`.
///
/// Enforces [`parse_public_url`] (SSRF-safe HTTP(S), allowed ports, no private/loopback/tailnet
/// targets or embedded credentials) and sync length limits, blocks emoji and tracking-pixel
/// assets, and allows `.ico`, `.png`, `.webp`, `.jpg`, `.jpeg`, `.gif`, `.avif`, `.svg`, and
/// extensionless CDN icon URLs.
#[must_use]
pub fn resolve_and_validate_favicon_url(raw: &str, base_url: Option<&str>) -> Option<String> {
    let candidate = raw.trim();
    if candidate.is_empty()
        || has_ascii_control_byte(candidate)
        || has_disallowed_image_scheme(candidate)
    {
        return None;
    }
    let parsed_base = base_url.and_then(|b| Url::parse(b.trim()).ok());
    let parsed = resolve_public_url(candidate, parsed_base.as_ref())?;
    if parsed.as_str().len() > MAX_SYNC_URL_LEN || is_favicon_noise_url(&parsed) {
        return None;
    }
    Some(parsed.into())
}

fn url_is_feed_proxy(url: &Url) -> bool {
    url.host_str().is_some_and(is_feed_proxy_host)
}

/// Upgrades a public default-port `http://` URL (`http://host/...` or `http://host:80/...`) to
/// `https://host/...`.
///
/// Returns `None` if `raw` is not a valid public URL, is already `https://`, specifies a
/// non-default port such as `:8080`, or would exceed [`MAX_SYNC_URL_LEN`] after upgrading.
#[must_use]
pub fn upgrade_http_default_port_to_https(raw: &str) -> Option<String> {
    let mut parsed = parse_public_url(raw).ok()?;
    if parsed.scheme() != "http" {
        return None;
    }
    if parsed.port().is_some_and(|p| p != 80) {
        return None;
    }
    let _ = parsed.set_port(None);
    parsed.set_scheme("https").ok()?;
    let upgraded: String = parsed.into();
    (upgraded.len() <= MAX_SYNC_URL_LEN).then_some(upgraded)
}

fn build_origin_for_favicon(parsed: &Url, https_only: bool) -> Option<String> {
    let host = parsed.host_str().filter(|h| !h.is_empty())?;
    let host_lower = bracket_ipv6_host(host).to_ascii_lowercase();
    let port = parsed.port();
    let (scheme, effective_port) = match parsed.scheme() {
        "https" => ("https", port),
        "http" if !https_only => ("http", port),
        "http" if port.is_none() || port == Some(80) => ("https", None),
        _ => return None,
    };
    Some(effective_port.map_or_else(
        || format!("{scheme}://{host_lower}"),
        |p| format!("{scheme}://{host_lower}:{p}"),
    ))
}

fn non_empty_trimmed(opt: Option<&str>) -> Option<&str> {
    opt.map(str::trim).filter(|s| !s.is_empty())
}

/// Returns the canonical public origin root URL (`scheme://host[:port]/`) for `url`, or `None` if
/// `url` fails public SSRF validation.
#[must_use]
pub fn origin_root_url(url: &Url) -> Option<Url> {
    if validate_public_url(url).is_err() {
        return None;
    }
    let host = url.host_str().filter(|h| !h.is_empty())?;
    let port_suffix = url.port().map_or_else(String::new, |p| format!(":{p}"));
    let formatted_host = bracket_ipv6_host(host);
    Url::parse(&format!("{}://{formatted_host}{port_suffix}/", url.scheme())).ok()
}

fn ensure_favicon_scheme(parsed: Url, https_only: bool) -> Option<Url> {
    if !https_only || parsed.scheme() == "https" {
        return (parsed.as_str().len() <= MAX_SYNC_URL_LEN).then_some(parsed);
    }
    let upgraded = upgrade_http_default_port_to_https(parsed.as_str())?;
    (upgraded.len() <= MAX_SYNC_URL_LEN).then(|| Url::parse(&upgraded).ok()).flatten()
}

/// Resolves the publisher homepage URL to inspect for `<link rel="icon">` tags and origin
/// favicon fallbacks.
///
/// - `YouTube` feeds use channel avatar discovery rather than website favicons and return `None`.
/// - `arXiv` feeds ignore feed-only `rss.arxiv.org`, `export.arxiv.org`, and `/rss/` site URLs,
///   defaulting to `https://arxiv.org/`.
/// - General feeds prefer a non-proxy public `site_url`, falling back to `feed_url`'s origin root.
/// - When `https_only` is `true`, default-port `http://` URLs are upgraded to `https://` and
///   non-default-port `http://` URLs (such as `:8080`) are skipped.
#[must_use]
pub fn resolve_favicon_homepage_url(
    feed_type: FeedType,
    feed_url: Option<&Url>,
    site_url: Option<&str>,
    https_only: bool,
) -> Option<Url> {
    match feed_type {
        FeedType::Youtube => None,
        FeedType::Arxiv => {
            if let Some(raw_site) = non_empty_trimmed(site_url)
                && let Ok(parsed) = parse_public_url(raw_site)
                && let Some(host) = parsed.host_str()
                && !is_feed_proxy_host(host)
                && !host.eq_ignore_ascii_case("rss.arxiv.org")
                && !host.eq_ignore_ascii_case("export.arxiv.org")
                && !parsed.path().starts_with("/rss/")
                && let Some(valid) = ensure_favicon_scheme(parsed, https_only)
            {
                return Some(valid);
            }
            Url::parse("https://arxiv.org/").ok()
        }
        FeedType::Rss | FeedType::Podcast => {
            if let Some(raw_site) = non_empty_trimmed(site_url)
                && let Ok(parsed) = parse_public_url(raw_site)
                && let Some(host) = parsed.host_str()
                && !is_feed_proxy_host(host)
                && let Some(valid) = ensure_favicon_scheme(parsed, https_only)
            {
                return Some(valid);
            }
            if let Some(feed) = feed_url
                && let Some(host) = feed.host_str()
                && !is_feed_proxy_host(host)
                && let Some(origin) = origin_root_url(feed)
                && let Some(valid) = ensure_favicon_scheme(origin, https_only)
            {
                return Some(valid);
            }
            None
        }
    }
}

fn push_favicon_probe_candidate(
    out: &mut Vec<String>,
    seen: &mut HashSet<String>,
    raw: &str,
    base_url: Option<&str>,
    limit: usize,
    https_only: bool,
    allow_svg: bool,
) {
    if out.len() >= limit {
        return;
    }
    let Some(validated) = resolve_and_validate_favicon_url(raw, base_url) else {
        return;
    };
    if !allow_svg && is_svg_favicon_url(&validated) {
        return;
    }
    let candidate = if https_only {
        if validated.starts_with("https://") {
            validated
        } else {
            let Some(upgraded) = upgrade_http_default_port_to_https(&validated) else {
                return;
            };
            upgraded
        }
    } else {
        validated
    };
    if seen.insert(candidate.clone()) {
        out.push(candidate);
    }
}

/// Builds a bounded, deduplicated, SSRF-safe list of favicon URLs to probe in order.
///
/// Validates `initial_candidates` against optional `homepage_url`, enforces `https_only` (with
/// default-port HTTP-to-HTTPS upgrade) and `allow_svg`, reserves at least one slot for
/// `{origin}/favicon.ico` when a valid homepage origin is present so broken `<link>` tags cannot
/// crowd out `/favicon.ico`, and appends `{origin}/favicon.ico` and `{origin}/apple-touch-icon.png`
/// up to `max_candidates`.
#[must_use]
pub fn build_favicon_probe_candidates(
    initial_candidates: &[String],
    homepage_url: Option<&Url>,
    max_candidates: usize,
    https_only: bool,
    allow_svg: bool,
) -> Vec<String> {
    if max_candidates == 0 {
        return Vec::new();
    }
    let fallback_origin = homepage_url
        .and_then(origin_root_url)
        .and_then(|origin| ensure_favicon_scheme(origin, https_only));
    let base_hint = homepage_url.map(Url::as_str);
    let initial_limit =
        if fallback_origin.is_some() { max_candidates.saturating_sub(1) } else { max_candidates };
    let mut out = Vec::with_capacity(max_candidates);
    let mut seen = HashSet::with_capacity(max_candidates);
    for raw in initial_candidates {
        push_favicon_probe_candidate(
            &mut out,
            &mut seen,
            raw,
            base_hint,
            initial_limit,
            https_only,
            allow_svg,
        );
    }
    if let Some(origin) = fallback_origin {
        let origin_str = origin.as_str().trim_end_matches('/');
        push_favicon_probe_candidate(
            &mut out,
            &mut seen,
            &format!("{origin_str}/favicon.ico"),
            base_hint,
            max_candidates,
            https_only,
            allow_svg,
        );
        push_favicon_probe_candidate(
            &mut out,
            &mut seen,
            &format!("{origin_str}/apple-touch-icon.png"),
            base_hint,
            max_candidates,
            https_only,
            allow_svg,
        );
    }
    out
}

/// Builds a clean, deduplicated, ordered list of public favicon URLs for a feed or item:
/// 1. Validated `stored_icon_url` (skipped if `https_only` & `http://`, or `!allow_svg` & SVG).
/// 2. Primary site origin candidates (`{origin}/favicon.ico`, `{origin}/apple-touch-icon.png`),
///    preferring the first non-proxy public URL from `site_url`, `item_url`, then `feed_url`
///    (upgrading default-port `http://` to `https://` when `https_only` is `true`).
/// 3. `DuckDuckGo` fallback `https://icons.duckduckgo.com/ip3/{clean_host}.ico` for distinct
///    non-proxy public domain hosts (falling back to a proxy host only when no non-proxy host
///    exists).
#[must_use]
pub fn resolve_favicon_candidates(
    stored_icon_url: Option<&str>,
    site_url: Option<&str>,
    feed_url: Option<&str>,
    item_url: Option<&str>,
    https_only: bool,
    allow_svg: bool,
) -> Vec<String> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    let mut push_unique = |candidate: String| {
        if seen.insert(candidate.clone()) {
            out.push(candidate);
        }
    };

    let base_hint = non_empty_trimmed(site_url)
        .or_else(|| non_empty_trimmed(feed_url))
        .or_else(|| non_empty_trimmed(item_url));
    if let Some(raw_stored) = non_empty_trimmed(stored_icon_url)
        && let Some(valid) = resolve_and_validate_favicon_url(raw_stored, base_hint)
    {
        let scheme_ok = !https_only || valid.starts_with("https://");
        let format_ok = allow_svg || !is_svg_favicon_url(&valid);
        if scheme_ok && format_ok {
            push_unique(valid);
        }
    }

    let parsed_sources: Vec<Url> = [site_url, item_url, feed_url]
        .into_iter()
        .flatten()
        .filter_map(|raw| parse_public_url(raw).ok())
        .collect();

    let primary_origin = parsed_sources
        .iter()
        .filter(|u| !url_is_feed_proxy(u))
        .find_map(|u| build_origin_for_favicon(u, https_only))
        .or_else(|| parsed_sources.iter().find_map(|u| build_origin_for_favicon(u, https_only)));
    if let Some(origin) = primary_origin {
        push_unique(format!("{origin}/favicon.ico"));
        push_unique(format!("{origin}/apple-touch-icon.png"));
    }

    let mut added_non_proxy_ddg = false;
    for src in parsed_sources.iter().filter(|u| !url_is_feed_proxy(u)) {
        if let Some(ddg) = resolve_fallback_favicon_url(src.as_str()) {
            added_non_proxy_ddg = true;
            push_unique(ddg);
        }
    }
    if !added_non_proxy_ddg {
        for src in &parsed_sources {
            if let Some(ddg) = resolve_fallback_favicon_url(src.as_str()) {
                push_unique(ddg);
                break;
            }
        }
    }

    out
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FaviconKind {
    LinkAppleTouch,
    LinkIcon,
    LinkFluid,
    MetaTileImage,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum DeclaredIconSize {
    Square(u32),
    Any,
    Unspecified,
    NonSquareOnly,
}

#[derive(Debug, Clone)]
pub(super) struct RawFaviconCandidate {
    url: String,
    kind: FaviconKind,
    declared_size: DeclaredIconSize,
    is_svg: bool,
    format_rank: u8,
    doc_order: usize,
}

impl RawFaviconCandidate {
    fn sort_key(&self) -> (u8, u8, u32, u8, usize) {
        if self.is_svg {
            let tier = match self.kind {
                FaviconKind::MetaTileImage => 4,
                FaviconKind::LinkAppleTouch | FaviconKind::LinkIcon | FaviconKind::LinkFluid => 3,
            };
            return (tier, 0, 0, 0, self.doc_order);
        }

        match self.kind {
            FaviconKind::MetaTileImage => (2, 0, 0, self.format_rank, self.doc_order),
            FaviconKind::LinkAppleTouch | FaviconKind::LinkIcon | FaviconKind::LinkFluid => {
                match self.declared_size {
                    DeclaredIconSize::Square(s) if (64..=192).contains(&s) => {
                        (0, 0, s.abs_diff(128), self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::Square(s) if (32..=256).contains(&s) => {
                        (0, 1, s.abs_diff(128), self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::Square(s) if s > 256 => {
                        (1, 0, s.abs_diff(128), self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::Any => (1, 1, 0, self.format_rank, self.doc_order),
                    DeclaredIconSize::Unspecified => {
                        let sub = 2 + u8::from(matches!(self.kind, FaviconKind::LinkIcon));
                        (1, sub, 0, self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::Square(s) => {
                        (1, 4, 32u32.saturating_sub(s), self.format_rank, self.doc_order)
                    }
                    DeclaredIconSize::NonSquareOnly => (1, 5, 0, self.format_rank, self.doc_order),
                }
            }
        }
    }
}

fn size_preference_key(size: u32) -> (u8, u32) {
    if (64..=192).contains(&size) {
        (0, size.abs_diff(128))
    } else if (32..=256).contains(&size) {
        (1, size.abs_diff(128))
    } else if size > 256 {
        (2, size)
    } else {
        (3, 32u32.saturating_sub(size))
    }
}

fn parse_declared_icon_size(raw: Option<&str>) -> DeclaredIconSize {
    let Some(attr) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return DeclaredIconSize::Unspecified;
    };
    let mut best_square: Option<u32> = None;
    let mut saw_any = false;
    let mut saw_non_square = false;
    for token in attr.split_whitespace() {
        if token.eq_ignore_ascii_case("any") {
            saw_any = true;
            continue;
        }
        let Some((w_str, h_str)) = token
            .split_once('x')
            .or_else(|| token.split_once('X'))
            .or_else(|| token.split_once('\u{00D7}'))
        else {
            continue;
        };
        let (Ok(w), Ok(h)) = (w_str.parse::<u32>(), h_str.parse::<u32>()) else {
            continue;
        };
        if w == 0 || h == 0 {
            continue;
        }
        if w == h {
            if best_square.is_none_or(|cur| size_preference_key(w) < size_preference_key(cur)) {
                best_square = Some(w);
            }
        } else {
            saw_non_square = true;
        }
    }
    best_square.map_or_else(
        || {
            if saw_any {
                DeclaredIconSize::Any
            } else if saw_non_square {
                DeclaredIconSize::NonSquareOnly
            } else {
                DeclaredIconSize::Unspecified
            }
        },
        DeclaredIconSize::Square,
    )
}

/// Resolves an HTML `<base href="...">` against `current_base` while enforcing [`parse_public_url`]
/// so malicious/private/non-canonical base URLs cannot hijack relative link resolution.
#[must_use]
pub(super) fn resolve_public_base_href(raw: &str, current_base: Option<&Url>) -> Option<Url> {
    resolve_public_url(raw, current_base)
}

fn raster_format_rank(url: &str, mime_essence: &str) -> u8 {
    match mime_essence {
        "image/png" | "image/webp" | "image/jpeg" | "image/jpg" | "image/avif" => return 0,
        "image/x-icon" | "image/vnd.microsoft.icon" | "image/ico" => return 1,
        _ => {}
    }
    let path_part = Url::parse(url).map_or_else(
        |_| url.split('#').next().unwrap_or(url).split('?').next().unwrap_or(url).to_owned(),
        |parsed| parsed.path().to_owned(),
    );
    let ext = std::path::Path::new(&path_part)
        .extension()
        .and_then(|e| e.to_str())
        .map(str::to_ascii_lowercase);
    match ext.as_deref() {
        Some("png" | "webp" | "jpg" | "jpeg" | "avif") => 0,
        Some("ico") => 1,
        _ => 2,
    }
}

pub(super) fn collect_link_favicon_candidate(
    el: &DomElement,
    base: Option<&Url>,
    doc_order: usize,
    out: &mut Vec<RawFaviconCandidate>,
) {
    let Some(rel_raw) = el.attr("rel") else {
        return;
    };
    let mut kind: Option<FaviconKind> = None;
    for tok in rel_raw.split_whitespace() {
        if tok.eq_ignore_ascii_case("apple-touch-icon")
            || tok.eq_ignore_ascii_case("apple-touch-icon-precomposed")
        {
            kind = Some(FaviconKind::LinkAppleTouch);
            break;
        }
        if tok.eq_ignore_ascii_case("icon") {
            kind = Some(FaviconKind::LinkIcon);
        } else if tok.eq_ignore_ascii_case("fluid-icon") && kind.is_none() {
            kind = Some(FaviconKind::LinkFluid);
        }
    }
    let Some(kind) = kind else {
        return;
    };

    let Some(raw_href) = el.attr("href") else {
        return;
    };
    let Some(valid_url) = resolve_and_validate_favicon_url(raw_href, base.map(Url::as_str)) else {
        return;
    };

    let mime_lower = el.attr("type").unwrap_or("").to_ascii_lowercase();
    let mime_essence = mime_lower.split(';').next().unwrap_or("").trim();
    let is_svg = mime_essence == "image/svg+xml" || is_svg_favicon_url(&valid_url);
    let declared_size = parse_declared_icon_size(el.attr("sizes"));
    let format_rank = raster_format_rank(&valid_url, mime_essence);

    out.push(RawFaviconCandidate {
        url: valid_url,
        kind,
        declared_size,
        is_svg,
        format_rank,
        doc_order,
    });
}

pub(super) fn collect_meta_favicon_candidate(
    el: &DomElement,
    base: Option<&Url>,
    doc_order: usize,
    out: &mut Vec<RawFaviconCandidate>,
) {
    let is_tile_image = el
        .attr("name")
        .is_some_and(|name| name.trim().eq_ignore_ascii_case("msapplication-TileImage"));
    if !is_tile_image {
        return;
    }
    let Some(content) = el.attr("content") else {
        return;
    };
    let Some(valid_url) = resolve_and_validate_favicon_url(content, base.map(Url::as_str)) else {
        return;
    };
    let is_svg = is_svg_favicon_url(&valid_url);
    let format_rank = raster_format_rank(&valid_url, "");

    out.push(RawFaviconCandidate {
        url: valid_url,
        kind: FaviconKind::MetaTileImage,
        declared_size: DeclaredIconSize::Unspecified,
        is_svg,
        format_rank,
        doc_order,
    });
}

pub(super) fn rank_favicon_candidates(mut candidates: Vec<RawFaviconCandidate>) -> Vec<String> {
    candidates.sort_by_key(RawFaviconCandidate::sort_key);
    let mut seen = HashSet::with_capacity(candidates.len());
    let mut out = Vec::with_capacity(candidates.len());
    for cand in candidates {
        if seen.insert(cand.url.clone()) {
            out.push(cand.url);
        }
    }
    out
}

struct FaviconWalkState {
    effective_base: Option<Url>,
    saw_base_href: bool,
    doc_order: usize,
    candidates: Vec<RawFaviconCandidate>,
}

fn walk_favicon_nodes(nodes: &[DomNode], state: &mut FaviconWalkState) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if META_CLEAN_CONTENT_TAGS.contains(&el.tag.as_str()) {
            continue;
        }
        match el.tag.as_str() {
            "base" => {
                if !state.saw_base_href
                    && let Some(href) = el.attr("href")
                {
                    state.saw_base_href = true;
                    if let Some(u) = resolve_public_base_href(href, state.effective_base.as_ref()) {
                        state.effective_base = Some(u);
                    }
                }
            }
            "link" => {
                let order = state.doc_order;
                state.doc_order += 1;
                collect_link_favicon_candidate(
                    el,
                    state.effective_base.as_ref(),
                    order,
                    &mut state.candidates,
                );
            }
            "meta" => {
                let order = state.doc_order;
                state.doc_order += 1;
                collect_meta_favicon_candidate(
                    el,
                    state.effective_base.as_ref(),
                    order,
                    &mut state.candidates,
                );
            }
            _ => {}
        }
        if !el.children.is_empty() {
            walk_favicon_nodes(&el.children, state);
        }
    }
}

/// Extracts and deterministically ranks all valid public favicon URLs declared in an HTML document.
///
/// Inspects `<link rel="icon|shortcut icon|apple-touch-icon|apple-touch-icon-precomposed|fluid-icon">`
/// and `<meta name="msapplication-TileImage">`, honoring the first valid `<base href>`.
///
/// Ranking order:
/// 1. Raster `apple-touch-icon` / `icon` / `fluid-icon` with declared square size `32..=256`
///    (preferring `64..=192px` PNG/WebP/JPEG/AVIF over `.ico`).
/// 2. Raster `apple-touch-icon` / `icon` / `shortcut icon` (other sizes or unspecified).
/// 3. Raster `<meta name="msapplication-TileImage">`.
/// 4. SVG icons (ranked after raster so raster-only consumers like Android Coil get crisp raster
///    icons whenever offered, while still capturing SVG-only sites).
#[must_use]
pub fn extract_html_favicon_urls(html: &str, page_url: &str) -> Vec<String> {
    let base = Url::parse(page_url.trim()).ok();
    let doc = parse_html_document(html);
    let mut state = FaviconWalkState {
        effective_base: base,
        saw_base_href: false,
        doc_order: 0,
        candidates: Vec::new(),
    };
    walk_favicon_nodes(&doc.nodes, &mut state);
    rank_favicon_candidates(state.candidates)
}

fn starts_with_ascii_ci(haystack: &[u8], prefix: &[u8]) -> bool {
    haystack.get(..prefix.len()).is_some_and(|head| head.eq_ignore_ascii_case(prefix))
}

const fn trim_leading_ascii_ws(mut bytes: &[u8]) -> &[u8] {
    while let Some((&first, rest)) = bytes.split_first() {
        if first.is_ascii_whitespace() {
            bytes = rest;
        } else {
            break;
        }
    }
    bytes
}

fn skip_leading_xml_prolog_and_comments(bytes: &[u8]) -> Option<&[u8]> {
    let mut rest = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bytes);
    loop {
        rest = trim_leading_ascii_ws(rest);
        if let Some(after_comment) = rest.strip_prefix(b"<!--") {
            let end = memchr::memmem::find(after_comment, b"-->")?;
            rest = &after_comment[end + 3..];
        } else if let Some(after_pi) = rest.strip_prefix(b"<?") {
            let end = memchr::memmem::find(after_pi, b"?>")?;
            rest = &after_pi[end + 2..];
        } else {
            return Some(rest);
        }
    }
}

fn skip_doctype_tag(bytes: &[u8]) -> Option<&[u8]> {
    let mut quote: Option<u8> = None;
    for (idx, &b) in bytes.iter().enumerate() {
        match quote {
            Some(q) if b == q => quote = None,
            None if b == b'"' || b == b'\'' => quote = Some(b),
            None if b == b'>' => return Some(&bytes[idx + 1..]),
            Some(_) | None => {}
        }
    }
    None
}

fn has_tag_boundary(bytes: &[u8], len: usize) -> bool {
    bytes.get(len).is_some_and(|&b| b.is_ascii_whitespace() || b == b'>' || b == b'/')
}

fn looks_like_html_bytes(bytes: &[u8]) -> bool {
    let Some(rest) = skip_leading_xml_prolog_and_comments(bytes) else {
        return false;
    };
    if starts_with_ascii_ci(rest, b"<!doctype") && rest.get(9).is_some_and(u8::is_ascii_whitespace)
    {
        let after_ws = trim_leading_ascii_ws(&rest[9..]);
        if starts_with_ascii_ci(after_ws, b"html")
            && after_ws.get(4).is_none_or(|&b| b.is_ascii_whitespace() || b == b'>')
        {
            return true;
        }
    }
    (starts_with_ascii_ci(rest, b"<html") && has_tag_boundary(rest, 5))
        || (starts_with_ascii_ci(rest, b"<head") && has_tag_boundary(rest, 5))
        || (starts_with_ascii_ci(rest, b"<body") && has_tag_boundary(rest, 5))
        || (starts_with_ascii_ci(rest, b"<script") && has_tag_boundary(rest, 7))
        || (starts_with_ascii_ci(rest, b"<title") && has_tag_boundary(rest, 6))
}

fn looks_like_svg_bytes(bytes: &[u8]) -> bool {
    if bytes.is_empty() || bytes.contains(&0) || looks_like_html_bytes(bytes) {
        return false;
    }
    let Some(mut rest) = skip_leading_xml_prolog_and_comments(bytes) else {
        return false;
    };
    if starts_with_ascii_ci(rest, b"<!doctype") {
        if !rest.get(9).is_some_and(u8::is_ascii_whitespace) {
            return false;
        }
        let after_ws = trim_leading_ascii_ws(&rest[9..]);
        if !starts_with_ascii_ci(after_ws, b"svg")
            || !after_ws.get(3).is_some_and(|&b| b.is_ascii_whitespace() || b == b'>')
        {
            return false;
        }
        let Some(after_doctype) = skip_doctype_tag(after_ws) else {
            return false;
        };
        let Some(after_trailing) = skip_leading_xml_prolog_and_comments(after_doctype) else {
            return false;
        };
        rest = after_trailing;
    }
    (starts_with_ascii_ci(rest, b"<svg") && has_tag_boundary(rest, 4))
        || (starts_with_ascii_ci(rest, b"<svg:svg") && has_tag_boundary(rest, 8))
}

fn has_raster_image_magic(bytes: &[u8]) -> bool {
    // PNG
    bytes.starts_with(&[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A])
        // JPEG
        || bytes.starts_with(&[0xFF, 0xD8, 0xFF])
        // GIF
        || bytes.starts_with(b"GIF87a")
        || bytes.starts_with(b"GIF89a")
        // WebP
        || (bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP")
        // ICO / CUR (header requires image count > 0)
        || (bytes.len() >= 6
            && (bytes.starts_with(&[0x00, 0x00, 0x01, 0x00])
                || bytes.starts_with(&[0x00, 0x00, 0x02, 0x00]))
            && u16::from_le_bytes([bytes[4], bytes[5]]) > 0)
        // BMP (reserved1 & reserved2 header fields at bytes 6..10 must be 0)
        || (bytes.len() >= 14 && bytes.starts_with(b"BM") && bytes[6..10] == [0, 0, 0, 0])
        // TIFF
        || bytes.starts_with(&[b'I', b'I', 0x2A, 0x00])
        || bytes.starts_with(&[b'M', b'M', 0x00, 0x2A])
        // AVIF / HEIF
        || (bytes.len() >= 12
            && &bytes[4..8] == b"ftyp"
            && matches!(&bytes[8..12], b"avif" | b"avis" | b"mif1" | b"heic"))
        // Apple ICNS
        || (bytes.len() >= 8 && bytes.starts_with(b"icns"))
}

/// Validates an HTTP 2xx favicon probe response by inspecting its `Content-Type` header and
/// leading response bytes.
///
/// Only permits SVG payloads when `allow_svg` is `true` AND `Content-Type` is `image/svg+xml`
/// with `<svg` as the root XML element. Raster `image/*` and generic icon/octet-stream types
/// strictly require valid raster image magic bytes.
#[must_use]
pub fn is_valid_favicon_response(
    content_type: Option<&str>,
    body_prefix: &[u8],
    allow_svg: bool,
) -> bool {
    if body_prefix.is_empty() || looks_like_html_bytes(body_prefix) {
        return false;
    }
    let mime =
        content_type.map(|ct| ct.split(';').next().unwrap_or("").trim().to_ascii_lowercase());
    match mime.as_deref() {
        Some("image/svg+xml") => allow_svg && looks_like_svg_bytes(body_prefix),
        Some(m) if m.starts_with("image/") => has_raster_image_magic(body_prefix),
        None
        | Some(
            ""
            | "application/octet-stream"
            | "application/ico"
            | "application/x-ico"
            | "application/x-icon"
            | "binary/octet-stream",
        ) => has_raster_image_magic(body_prefix),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_extract_html_favicon_urls_ranks_sizes_raster_tile_and_svg() {
        let html = r##"<!doctype html>
        <html>
          <head>
            <link rel="icon" type="image/svg+xml" href="/brand.svg">
            <link rel="icon" sizes="16x16" href="/icon-16.png">
            <meta name="msapplication-TileImage" content="/ms-tile.png">
            <link rel="shortcut icon" href="/favicon.ico">
            <link rel="icon" type="image/png" sizes="32x32" href="/icon-32.png">
            <link rel="apple-touch-icon" sizes="180x180" href="/apple-180.png">
            <link rel="mask-icon" href="/safari-mask.svg" color="#000000">
          </head>
          <body></body>
        </html>"##;

        let urls = extract_html_favicon_urls(html, "https://blog.example.com/posts/hello");
        assert_eq!(
            urls,
            vec![
                "https://blog.example.com/apple-180.png",
                "https://blog.example.com/icon-32.png",
                "https://blog.example.com/favicon.ico",
                "https://blog.example.com/icon-16.png",
                "https://blog.example.com/ms-tile.png",
                "https://blog.example.com/brand.svg",
            ]
        );
    }

    #[test]
    fn test_extract_html_favicon_urls_respects_base_href_dedups_and_blocks_ssrf_and_noise() {
        let html = r#"<!doctype html>
        <html>
          <head>
            <base href="https://cdn.example.com/static/">
            <base href="https://ignored-second.example.com/">
            <link rel="icon" href="http://127.0.0.1/evil.ico">
            <link rel="icon" href="data:image/png;base64,AAAA">
            <link rel="icon" href="https://s.w.org/images/core/emoji/15/72x72/1f600.png">
            <link rel="shortcut icon" href="icons/app.png">
            <link rel="apple-touch-icon-precomposed" sizes="128x128" href="icons/app.png">
            <link rel="fluid-icon" href="icons/fluid.png">
          </head>
          <body>
            <script><link rel="icon" sizes="128x128" href="https://evil.example.com/in-script.png"></script>
          </body>
        </html>"#;

        let urls = extract_html_favicon_urls(html, "https://blog.example.com/");
        assert_eq!(
            urls,
            vec![
                "https://cdn.example.com/static/icons/app.png",
                "https://cdn.example.com/static/icons/fluid.png",
            ]
        );
    }

    #[test]
    fn test_extract_html_favicon_urls_captures_svg_only_and_multi_size_attrs() {
        let svg_only = r#"<html><head><link rel="icon" href="/mark.svg?v=3"></head></html>"#;
        assert_eq!(
            extract_html_favicon_urls(svg_only, "https://svg.example.com/"),
            vec!["https://svg.example.com/mark.svg?v=3"]
        );

        let multi_sizes = r#"<html><head>
            <link rel="icon" sizes="16x16 32x32 96x96" href="/multi.png">
            <link rel="icon" sizes="32x32" href="/small32.png">
        </head></html>"#;
        assert_eq!(
            extract_html_favicon_urls(multi_sizes, "https://multi.example.com/"),
            vec!["https://multi.example.com/multi.png", "https://multi.example.com/small32.png"]
        );
    }

    #[test]
    fn test_extract_html_favicon_urls_ranks_high_res_square_any_nonsquare_and_blocks_private_base()
    {
        let html = r#"<!doctype html>
        <html>
          <head>
            <base href="http://127.0.0.1/private/">
            <link rel="icon" sizes="310x150" href="/wide-tile.png">
            <link rel="shortcut icon" href="/favicon.ico">
            <link rel="icon" sizes="any" href="/multi.ico">
            <link rel="icon" sizes="512x512" href="/icon-512.png">
          </head>
        </html>"#;

        let urls = extract_html_favicon_urls(html, "https://site.example.com/article");
        assert_eq!(
            urls,
            vec![
                "https://site.example.com/icon-512.png",
                "https://site.example.com/multi.ico",
                "https://site.example.com/favicon.ico",
                "https://site.example.com/wide-tile.png",
            ]
        );
    }

    #[test]
    fn test_is_valid_favicon_response_handles_svg_gating_html_comments_utf8_and_tight_magic() {
        let png = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00];
        let valid_ico = [0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x10, 0x10];
        let zero_image_ico = [0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x10, 0x10];
        let valid_bmp =
            [b'B', b'M', 0x46, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x36, 0x00, 0x00, 0x00];
        let fake_bmp_text = b"BM is a plain text message, not a bitmap";
        let valid_svg =
            b"\xEF\xBB\xBF<!-- brand --><?xml version=\"1.0\"?><!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\"><svg xmlns=\"http://www.w3.org/2000/svg\"></svg>";
        let html_404_with_comment_and_svg =
            b"<!-- Soft 404 --><?xml version=\"1.0\"?><!DOCTYPE html><html><body><svg></svg></body></html>";
        let html_with_multibyte_at_64 = format!(
            "<!-- {} --><!DOCTYPE html><html><body><svg/></body></html>",
            "\u{2014}".repeat(22) // 66 UTF-8 bytes straddling offset 64
        );

        assert!(is_valid_favicon_response(Some("image/png"), &png, false));
        assert!(is_valid_favicon_response(Some("image/x-icon"), &valid_ico, false));
        assert!(is_valid_favicon_response(Some("application/octet-stream"), &valid_ico, false));
        assert!(is_valid_favicon_response(Some("image/bmp"), &valid_bmp, false));
        assert!(is_valid_favicon_response(Some("image/svg+xml; charset=utf-8"), valid_svg, true));

        // 1. SVG only allowed when allow_svg=true AND Content-Type is image/svg+xml
        assert!(!is_valid_favicon_response(Some("image/svg+xml"), valid_svg, false));
        assert!(!is_valid_favicon_response(Some("image/x-icon"), valid_svg, true));
        assert!(!is_valid_favicon_response(Some("application/octet-stream"), valid_svg, true));
        assert!(!is_valid_favicon_response(None, valid_svg, true));

        // 2 & 3. HTML soft-404 with leading comments/PI/multibyte UTF-8 + inline <svg> rejected
        assert!(!is_valid_favicon_response(
            Some("image/svg+xml"),
            html_404_with_comment_and_svg,
            true
        ));
        assert!(!is_valid_favicon_response(
            Some("image/svg+xml"),
            html_with_multibyte_at_64.as_bytes(),
            true
        ));
        assert!(!is_valid_favicon_response(Some("image/svg+xml"), b"<div><svg></svg></div>", true));

        // 4. 0-image ICO and plain-text "BM..." rejected
        assert!(!is_valid_favicon_response(Some("image/x-icon"), &zero_image_ico, false));
        assert!(!is_valid_favicon_response(Some("application/octet-stream"), fake_bmp_text, false));
        assert!(!is_valid_favicon_response(Some("image/bmp"), fake_bmp_text, false));
    }

    #[test]
    fn test_origin_fallback_svg_and_feed_proxy_detection() {
        let messy = "https://www.ArsTechnica.com:8443/2026/04/my article [draft]|v2?q=a b#s";
        assert_eq!(
            resolve_fallback_favicon_url(messy).as_deref(),
            Some("https://icons.duckduckgo.com/ip3/arstechnica.com.ico")
        );
        assert_eq!(resolve_fallback_favicon_url("https://93.184.216.34/feed.xml"), None);
        assert_eq!(resolve_fallback_favicon_url("https://roche.tail1234.ts.net/feed.xml"), None);
        assert_eq!(resolve_fallback_favicon_url("localpdf://tax-return-2025.pdf"), None);
        assert_eq!(resolve_fallback_favicon_url("ftp://example.com/file"), None);
        assert_eq!(resolve_fallback_favicon_url("mailto:user@example.com"), None);
        assert_eq!(resolve_fallback_favicon_url("https://example.com../rss.xml"), None);

        assert!(is_svg_favicon_url("https://example.com/favicon.svg"));
        assert!(is_svg_favicon_url("https://example.com/icon.SVG?v=2#top"));
        assert!(is_svg_favicon_url("https://example.com/icon.svgz"));
        assert!(is_svg_favicon_url("/static/mark.svg?rev=3"));
        assert!(!is_svg_favicon_url("https://example.svg"));
        assert!(!is_svg_favicon_url("https://example.com/favicon.png"));
        assert!(!is_svg_favicon_url("https://example.com/favicon.ico"));

        // Feed proxy hosts
        for proxy in [
            "feeds.feedburner.com",
            "FEEDS2.FEEDBURNER.COM.",
            "feedproxy.google.com",
            "feeds.megaphone.fm",
            "feeds.simplecast.com",
            "feeds.transistor.fm",
            "anchor.fm",
            "feeds.acast.com",
            "feeds.buzzsprout.com",
            "feeds.captivate.fm",
            "feeds.libsyn.com",
            "feeds.fireside.fm",
            "feeds.redcircle.com",
            "feeds.soundcloud.com",
            "feeds.podbean.com",
            "feeds.spreaker.com",
        ] {
            assert!(is_feed_proxy_host(proxy), "expected proxy host: {proxy}");
        }
        assert!(!is_feed_proxy_host("blog.example.com"));
        assert!(!is_feed_proxy_host("rss.arxiv.org"));
        assert!(!is_feed_proxy_host("feeds.npr.org"));
    }

    #[test]
    fn test_resolve_and_validate_favicon_url_accepts_valid_and_rejects_ssrf() {
        // Valid favicon formats including .ico, .svg, raster, relative, and protocol-relative
        assert_eq!(
            resolve_and_validate_favicon_url("https://example.com/favicon.ico", None).as_deref(),
            Some("https://example.com/favicon.ico")
        );
        assert_eq!(
            resolve_and_validate_favicon_url("https://example.com/logo.svg?v=1", None).as_deref(),
            Some("https://example.com/logo.svg?v=1")
        );
        assert_eq!(
            resolve_and_validate_favicon_url(
                "/assets/icon.png",
                Some("https://blog.example.com/post")
            )
            .as_deref(),
            Some("https://blog.example.com/assets/icon.png")
        );
        assert_eq!(
            resolve_and_validate_favicon_url(
                "//cdn.example.com/icon.webp",
                Some("https://blog.example.com/")
            )
            .as_deref(),
            Some("https://cdn.example.com/icon.webp")
        );
        assert_eq!(
            resolve_and_validate_favicon_url(
                "https://yt3.googleusercontent.com/ytc/avatar=s900",
                None
            )
            .as_deref(),
            Some("https://yt3.googleusercontent.com/ytc/avatar=s900")
        );

        // SSRF, parser-differential, disallowed schemes, emoji, and tracking pixels rejected
        for bad in [
            "",
            "   ",
            "data:image/png;base64,iVBORw0KGgo=",
            "javascript:alert(1)",
            "http://127.0.0.1/favicon.ico",
            "http://192.168.1.5/favicon.ico",
            "https://roche.tail1234.ts.net/favicon.ico",
            "https://user:pass@example.com/favicon.ico",
            "http://0x5db8d822/favicon.ico",
            "https://example.com\\@127.0.0.1/favicon.ico",
            "https://example.com:6379/favicon.ico",
            "https://s.w.org/images/core/emoji/15/72x72/1f600.png",
            "https://twemoji.maxcdn.com/v/latest/72x72/1f600.png",
            "https://cdn.jsdelivr.net/gh/twitter/twemoji@14/assets/svg/1f600.svg",
            "https://example.com/img/1x1.png",
            "https://example.com/spacer.gif",
            "https://feeds.feedburner.com/~r/blog/~4/abc",
        ] {
            assert_eq!(
                resolve_and_validate_favicon_url(bad, Some("https://example.com/")),
                None,
                "expected favicon rejection for {bad}"
            );
        }
        assert_eq!(
            resolve_and_validate_favicon_url(
                "//0x5db8d822/favicon.ico",
                Some("https://example.com/")
            ),
            None
        );
    }

    #[test]
    #[allow(clippy::too_many_lines)]
    fn test_resolve_favicon_candidates_ordering_proxy_https_and_svg_flags() {
        // 1. Proxy feed URL prefers site_url / item_url and omits feedburner DDG fallback
        let cands = resolve_favicon_candidates(
            Some("https://stratechery.com/wp-content/icon.png"),
            Some("https://stratechery.com/"),
            Some("https://feeds.feedburner.com/stratechery"),
            Some("https://stratechery.com/2026/post"),
            true,
            true,
        );
        assert_eq!(
            cands,
            vec![
                "https://stratechery.com/wp-content/icon.png",
                "https://stratechery.com/favicon.ico",
                "https://stratechery.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/stratechery.com.ico",
            ]
        );

        // 2. https_only skips HTTP stored icon & upgrades default-port HTTP site origin to HTTPS
        let https_only = resolve_favicon_candidates(
            Some("http://legacy.example.com/icon.png"),
            Some("http://legacy.example.com/blog"),
            None,
            None,
            true,
            true,
        );
        assert_eq!(
            https_only,
            vec![
                "https://legacy.example.com/favicon.ico",
                "https://legacy.example.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/legacy.example.com.ico",
            ]
        );

        // 3. allow_svg=false skips SVG stored icon; allow_svg=true keeps it first
        let no_svg = resolve_favicon_candidates(
            Some("https://rust-lang.org/favicon.svg"),
            Some("https://www.rust-lang.org/"),
            None,
            None,
            true,
            false,
        );
        assert_eq!(
            no_svg,
            vec![
                "https://www.rust-lang.org/favicon.ico",
                "https://www.rust-lang.org/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/rust-lang.org.ico",
            ]
        );
        let with_svg = resolve_favicon_candidates(
            Some("https://rust-lang.org/favicon.svg"),
            Some("https://www.rust-lang.org/"),
            None,
            None,
            true,
            true,
        );
        assert_eq!(with_svg[0], "https://rust-lang.org/favicon.svg");

        // 4. Distinct non-proxy hosts (e.g. arxiv.org item + rss.arxiv.org feed) include both DDG fallbacks
        let arxiv = resolve_favicon_candidates(
            None,
            None,
            Some("https://rss.arxiv.org/rss/cs.AI"),
            Some("https://arxiv.org/abs/2501.00001"),
            true,
            true,
        );
        assert_eq!(
            arxiv,
            vec![
                "https://arxiv.org/favicon.ico",
                "https://arxiv.org/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/arxiv.org.ico",
                "https://icons.duckduckgo.com/ip3/rss.arxiv.org.ico",
            ]
        );

        // 5. Proxy-only feed with no site_url or item_url falls back to proxy origin + DDG
        let proxy_only = resolve_favicon_candidates(
            None,
            None,
            Some("https://feeds.simplecast.com/show123"),
            None,
            true,
            true,
        );
        assert_eq!(
            proxy_only,
            vec![
                "https://feeds.simplecast.com/favicon.ico",
                "https://feeds.simplecast.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/feeds.simplecast.com.ico",
            ]
        );

        // 6. Private/local URLs produce empty list
        assert_eq!(
            resolve_favicon_candidates(
                Some("http://127.0.0.1/icon.ico"),
                Some("http://192.168.1.1/"),
                Some("https://node.tail1234.ts.net/rss.xml"),
                Some("localpdf://doc-1"),
                false,
                true,
            ),
            Vec::<String>::new()
        );
    }

    #[test]
    fn test_favicon_upgrade_https_and_candidate_edge_cases() {
        assert_eq!(
            upgrade_http_default_port_to_https("http://example.com/favicon.ico").as_deref(),
            Some("https://example.com/favicon.ico")
        );
        assert_eq!(
            upgrade_http_default_port_to_https("http://example.com:80/icon.png?v=1").as_deref(),
            Some("https://example.com/icon.png?v=1")
        );
        assert_eq!(upgrade_http_default_port_to_https("https://example.com/favicon.ico"), None);
        assert_eq!(upgrade_http_default_port_to_https("http://example.com:8080/favicon.ico"), None);
        assert_eq!(upgrade_http_default_port_to_https("http://127.0.0.1/favicon.ico"), None);

        // Blank site_url does not shadow feed_url for relative stored_icon_url resolution
        let blank_site = resolve_favicon_candidates(
            Some("/brand.png"),
            Some("   "),
            Some("https://blog.example.com/rss.xml"),
            None,
            true,
            true,
        );
        assert_eq!(blank_site[0], "https://blog.example.com/brand.png");

        // Explicit https://host:80 preserves port 80 instead of stripping it
        let https_port80 = resolve_favicon_candidates(
            None,
            Some("https://weird.example.com:80/"),
            None,
            None,
            true,
            true,
        );
        assert_eq!(https_port80[0], "https://weird.example.com:80/favicon.ico");

        // http://host:8080 with https_only=true falls through to subsequent https:// non-proxy source
        let fallthrough = resolve_favicon_candidates(
            None,
            Some("http://legacy.example.com:8080/"),
            Some("https://modern.example.com/feed.xml"),
            None,
            true,
            true,
        );
        assert_eq!(fallthrough[0], "https://modern.example.com/favicon.ico");
        assert_eq!(fallthrough[1], "https://modern.example.com/apple-touch-icon.png");
    }

    #[test]
    fn test_resolve_favicon_homepage_url_and_probe_candidates() {
        let feedburner = Url::parse("https://feeds.feedburner.com/Blog").expect("valid test url");
        assert_eq!(
            resolve_favicon_homepage_url(
                FeedType::Rss,
                Some(&feedburner),
                Some("http://blog.example.org/posts"),
                true,
            )
            .map(String::from)
            .as_deref(),
            Some("https://blog.example.org/posts")
        );

        let http_default_port =
            Url::parse("http://blog.example.org:80/rss.xml").expect("valid test url");
        assert_eq!(
            resolve_favicon_homepage_url(FeedType::Rss, Some(&http_default_port), None, true)
                .map(String::from)
                .as_deref(),
            Some("https://blog.example.org/")
        );

        let https_feed =
            Url::parse("https://fallback.example.org/rss.xml").expect("valid test url");
        assert_eq!(
            resolve_favicon_homepage_url(
                FeedType::Rss,
                Some(&https_feed),
                Some("http://badport.example.org:8080/"),
                true,
            )
            .map(String::from)
            .as_deref(),
            Some("https://fallback.example.org/")
        );

        // arXiv skips both rss.arxiv.org and export.arxiv.org, falling back to https://arxiv.org/
        assert_eq!(
            resolve_favicon_homepage_url(
                FeedType::Arxiv,
                None,
                Some("https://export.arxiv.org/rss/cs.AI"),
                true,
            )
            .map(String::from)
            .as_deref(),
            Some("https://arxiv.org/")
        );
        assert_eq!(
            resolve_favicon_homepage_url(
                FeedType::Arxiv,
                None,
                Some("https://rss.arxiv.org/"),
                false,
            )
            .map(String::from)
            .as_deref(),
            Some("https://arxiv.org/")
        );
        assert_eq!(
            resolve_favicon_homepage_url(FeedType::Youtube, Some(&https_feed), None, true),
            None
        );

        // Probe candidates reserve a slot for `/favicon.ico`, filter SVG when requested, and dedup.
        let home = Url::parse("https://site.example.org/blog/").expect("valid test url");
        let initial = vec![
            "/vector.svg".to_owned(),
            "http://site.example.org/a.png".to_owned(),
            "https://site.example.org/b.png".to_owned(),
            "https://site.example.org/c.png".to_owned(),
            "https://site.example.org/d.png".to_owned(),
            "https://site.example.org/e.png".to_owned(),
            "https://site.example.org/f.png".to_owned(),
        ];
        let raster_https = build_favicon_probe_candidates(&initial, Some(&home), 6, true, false);
        assert_eq!(
            raster_https,
            vec![
                "https://site.example.org/a.png",
                "https://site.example.org/b.png",
                "https://site.example.org/c.png",
                "https://site.example.org/d.png",
                "https://site.example.org/e.png",
                "https://site.example.org/favicon.ico",
            ]
        );
        let server_all = build_favicon_probe_candidates(&initial[..1], Some(&home), 6, false, true);
        assert_eq!(
            server_all,
            vec![
                "https://site.example.org/vector.svg",
                "https://site.example.org/favicon.ico",
                "https://site.example.org/apple-touch-icon.png",
            ]
        );
    }

    #[test]
    fn test_favicon_http_upgrade_enforces_max_sync_url_len() {
        // An `http://` candidate at exactly MAX_SYNC_URL_LEN bytes becomes 2049 bytes after
        // `http://` -> `https://` upgrade and must be rejected when `https_only = true`.
        let http_prefix = "http://site.example.org/";
        let suffix = ".png";
        let max_http_candidate = format!(
            "{http_prefix}{}{suffix}",
            "a".repeat(MAX_SYNC_URL_LEN - http_prefix.len() - suffix.len())
        );
        assert_eq!(max_http_candidate.len(), MAX_SYNC_URL_LEN);
        assert_eq!(upgrade_http_default_port_to_https(&max_http_candidate), None);
        assert_eq!(
            build_favicon_probe_candidates(
                std::slice::from_ref(&max_http_candidate),
                None,
                6,
                true,
                false
            ),
            Vec::<String>::new()
        );
        assert_eq!(
            build_favicon_probe_candidates(
                std::slice::from_ref(&max_http_candidate),
                None,
                6,
                false,
                false
            ),
            vec![max_http_candidate]
        );
    }
}
