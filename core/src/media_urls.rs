use std::{collections::HashSet, path::Path};

use anyhow::Result;
use url::Url;

use crate::{
    html::{
        dom::{parse_html_document, walk_elements},
        policy::{META_CLEAN_CONTENT_TAGS, resolve_thumbnail_from_img_attrs},
    },
    url_guard::{MAX_SYNC_URL_LEN, has_ascii_control_byte, parse_public_url, resolve_public_url},
};

pub use crate::html::extract_preview_thumbnail_from_html;

#[must_use]
pub fn is_arxiv_host(host: Option<&str>) -> bool {
    host.is_some_and(|raw| {
        let trimmed = raw.trim_end_matches('.');
        trimmed.eq_ignore_ascii_case("arxiv.org")
            || trimmed.eq_ignore_ascii_case("www.arxiv.org")
            || trimmed.eq_ignore_ascii_case("rss.arxiv.org")
            || trimmed.eq_ignore_ascii_case("export.arxiv.org")
    })
}

#[must_use]
pub fn is_valid_arxiv_id(candidate: &str) -> bool {
    !candidate.is_empty()
        && candidate.len() <= 64
        && !candidate.contains("..")
        && !candidate.starts_with('/')
        && !candidate.ends_with('/')
        && !candidate.starts_with('.')
        && !candidate.ends_with('.')
        && candidate.matches('/').count() <= 1
        && candidate
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-' | b'/'))
}

fn strip_ascii_prefix_ci<'a>(value: &'a str, prefix: &str) -> Option<&'a str> {
    if value.len() < prefix.len() || !value.is_char_boundary(prefix.len()) {
        return None;
    }
    value[..prefix.len()].eq_ignore_ascii_case(prefix).then(|| &value[prefix.len()..])
}

fn strip_arxiv_scheme_prefix(trimmed: &str) -> Option<&str> {
    strip_ascii_prefix_ci(trimmed, "oai:arxiv.org:")
        .or_else(|| strip_ascii_prefix_ci(trimmed, "arxiv:"))
}

fn has_ascii_uri_scheme(candidate: &str) -> bool {
    let Some((scheme, _)) = candidate.split_once(':') else {
        return false;
    };
    let mut bytes = scheme.bytes();
    let Some(first) = bytes.next() else {
        return false;
    };
    first.is_ascii_alphabetic()
        && bytes.all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'-' | b'.'))
}

fn strip_optional_arxiv_version_suffix(rest: &str) -> Option<&str> {
    match rest.split_once(['v', 'V']) {
        Some((num_part, ver)) => ((1..=3).contains(&ver.len())
            && ver.bytes().all(|b| b.is_ascii_digit()))
        .then_some(num_part),
        None => Some(rest),
    }
}

fn looks_like_arxiv_id_token(token: &str) -> bool {
    if let Some((yymm, rest)) = token.split_once('.')
        && yymm.len() == 4
        && yymm.bytes().all(|b| b.is_ascii_digit())
        && let Some(num_part) = strip_optional_arxiv_version_suffix(rest)
        && (4..=5).contains(&num_part.len())
        && num_part.bytes().all(|b| b.is_ascii_digit())
    {
        return true;
    }
    if let Some((arch, rest)) = token.split_once('/')
        && !arch.is_empty()
        && arch.len() <= 24
        && !arch.starts_with(['.', '-'])
        && !arch.ends_with(['.', '-'])
        && !arch.contains("..")
        && arch.bytes().all(|b| b.is_ascii_alphabetic() || matches!(b, b'-' | b'.'))
        && let Some(num_part) = strip_optional_arxiv_version_suffix(rest)
        && num_part.len() == 7
        && num_part.bytes().all(|b| b.is_ascii_digit())
    {
        return true;
    }
    false
}

#[must_use]
pub fn extract_arxiv_id(url_or_id: &str) -> Option<String> {
    let trimmed = url_or_id.trim();
    if trimmed.is_empty() {
        return None;
    }
    let raw_id: std::borrow::Cow<'_, str> = if let Some(rest) = strip_arxiv_scheme_prefix(trimmed) {
        if rest.contains("://")
            || rest.contains(['?', '#', ':'])
            || rest.chars().any(char::is_whitespace)
        {
            return None;
        }
        std::borrow::Cow::Borrowed(rest)
    } else if trimmed.contains("://") || has_ascii_uri_scheme(trimmed) {
        let parsed = Url::parse(trimmed).ok()?;
        if !matches!(parsed.scheme(), "http" | "https")
            || !parsed.username().is_empty()
            || parsed.password().is_some()
            || !is_arxiv_host(parsed.host_str())
        {
            return None;
        }
        let path = parsed.path();
        let rest = path
            .strip_prefix("/abs/")
            .or_else(|| path.strip_prefix("/pdf/"))
            .or_else(|| path.strip_prefix("/html/"))?;
        std::borrow::Cow::Owned(rest.to_owned())
    } else {
        if trimmed.contains(['?', '#', ':']) || trimmed.chars().any(char::is_whitespace) {
            return None;
        }
        std::borrow::Cow::Borrowed(trimmed)
    };

    let trimmed_slashes = raw_id.trim_matches('/');
    let cleaned = if trimmed_slashes.len() > 4
        && trimmed_slashes.as_bytes()[trimmed_slashes.len() - 4..].eq_ignore_ascii_case(b".pdf")
    {
        &trimmed_slashes[..trimmed_slashes.len() - 4]
    } else {
        trimmed_slashes
    };

    (is_valid_arxiv_id(cleaned) && looks_like_arxiv_id_token(cleaned)).then(|| cleaned.to_owned())
}

/// Strips a trailing arXiv version suffix (`v1`, `v2`, ...) from an arXiv identifier
/// (for example `"2301.07041v2"` -> `"2301.07041"`, `"hep-th/9901001v1"` -> `"hep-th/9901001"`).
#[must_use]
pub fn strip_arxiv_version(arxiv_id: &str) -> &str {
    let trimmed = arxiv_id.trim();
    if let Some((base, suffix)) = trimmed.rsplit_once(['v', 'V'])
        && !base.is_empty()
        && !suffix.is_empty()
        && suffix.bytes().all(|b| b.is_ascii_digit())
    {
        return base;
    }
    trimmed
}

/// Extracts a canonical versionless arXiv identifier from an arXiv `/abs/` or `/pdf/` URL
/// (and optionally `/html/` when `allow_html_path` is `true`).
#[must_use]
pub(crate) fn canonical_arxiv_id_from_url(raw_url: &Url, allow_html_path: bool) -> Option<String> {
    if !matches!(raw_url.scheme(), "http" | "https") || !is_arxiv_host(raw_url.host_str()) {
        return None;
    }
    let path = raw_url.path();
    let matches_prefix = path.starts_with("/abs/")
        || path.starts_with("/pdf/")
        || (allow_html_path && path.starts_with("/html/"));
    if !matches_prefix {
        return None;
    }
    let rest = path
        .strip_prefix("/abs/")
        .or_else(|| path.strip_prefix("/pdf/"))
        .or_else(|| path.strip_prefix("/html/"))?;
    let trimmed = rest.trim_matches('/');
    let without_pdf = if trimmed.len() > 4
        && trimmed.as_bytes()[trimmed.len() - 4..].eq_ignore_ascii_case(b".pdf")
    {
        &trimmed[..trimmed.len() - 4]
    } else {
        trimmed
    };
    let versionless = strip_arxiv_version(without_pdf);
    is_valid_arxiv_id(versionless).then(|| versionless.to_owned())
}

/// Canonicalizes an arXiv `/abs/` or `/pdf/` URL to HTTPS without a `vN` version suffix
/// (`https://arxiv.org/abs/<id>`) so Rust and Android generate identical deterministic item UUIDs.
#[must_use]
pub fn canonical_arxiv_abstract_url(raw_url: &Url) -> Option<Url> {
    let versionless = canonical_arxiv_id_from_url(raw_url, false)?;
    Url::parse(&format!("https://arxiv.org/abs/{versionless}")).ok()
}

/// Builds the official arXiv HTML5+`MathML` URL (`https://arxiv.org/html/<id>`) from an arXiv
/// identifier or arXiv paper URL (`/abs/`, `/pdf/`, or `/html/`).
#[must_use]
pub fn arxiv_html_url(url_or_id: &str) -> Option<Url> {
    let aid = extract_arxiv_id(url_or_id)?;
    Url::parse(&format!("https://arxiv.org/html/{aid}")).ok()
}

#[must_use]
pub(crate) fn arxiv_pdf_url(paper_url: &Url) -> Option<Url> {
    if !matches!(paper_url.scheme(), "http" | "https")
        || !paper_url.username().is_empty()
        || paper_url.password().is_some()
        || !is_arxiv_host(paper_url.host_str())
    {
        return None;
    }
    let path = paper_url.path();
    if !path.starts_with("/abs/") && !path.starts_with("/pdf/") && !path.starts_with("/html/") {
        return None;
    }
    let arxiv_id = extract_arxiv_id(paper_url.as_str())?;
    Url::parse(&format!("https://arxiv.org/pdf/{arxiv_id}.pdf")).ok()
}

fn is_youtube_web_host(host: Option<&str>) -> bool {
    host.is_some_and(|raw| {
        let trimmed = raw.trim_end_matches('.');
        trimmed.eq_ignore_ascii_case("youtube.com")
            || trimmed.eq_ignore_ascii_case("www.youtube.com")
            || trimmed.eq_ignore_ascii_case("m.youtube.com")
            || trimmed.eq_ignore_ascii_case("music.youtube.com")
    })
}

/// Returns `true` for privacy-enhanced `YouTube` embed hosts (`youtube-nocookie.com` and
/// `www.youtube-nocookie.com`).
#[must_use]
fn is_youtube_nocookie_host(host: Option<&str>) -> bool {
    host.is_some_and(|raw| {
        let trimmed = raw.trim_end_matches('.');
        trimmed.eq_ignore_ascii_case("youtube-nocookie.com")
            || trimmed.eq_ignore_ascii_case("www.youtube-nocookie.com")
    })
}

#[must_use]
fn is_youtu_be_host(host: Option<&str>) -> bool {
    host.is_some_and(|raw| {
        let trimmed = raw.trim_end_matches('.');
        trimmed.eq_ignore_ascii_case("youtu.be") || trimmed.eq_ignore_ascii_case("www.youtu.be")
    })
}

/// Returns `true` for canonical `YouTube` hosts (`youtube.com`, `www.youtube.com`,
/// `m.youtube.com`, `music.youtube.com`) as well as `youtu.be` / `www.youtu.be` short links.
#[must_use]
pub fn is_youtube_host(host: Option<&str>) -> bool {
    is_youtube_web_host(host) || is_youtu_be_host(host)
}

/// Returns `true` for any `YouTube` host including `youtube-nocookie.com` embeds.
#[must_use]
pub fn is_youtube_any_host(host: Option<&str>) -> bool {
    is_youtube_host(host) || is_youtube_nocookie_host(host)
}

#[cfg(test)]
#[must_use]
pub(crate) fn is_youtube_url(url: &Url) -> bool {
    is_youtube_any_host(url.host_str())
}

#[must_use]
pub fn is_youtube_feed_url(url: &Url) -> bool {
    is_youtube_web_host(url.host_str())
        && url.path().trim_end_matches('/').eq_ignore_ascii_case("/feeds/videos.xml")
}

#[must_use]
pub fn is_valid_youtube_channel_id(candidate: &str) -> bool {
    candidate.len() == 24
        && candidate.starts_with("UC")
        && candidate.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// Validates a bare `YouTube` `@handle` (e.g. `"@3Blue1Brown"`), rejecting empty handles,
/// leading punctuation, whitespace, and path/query/delimiter characters.
#[must_use]
pub fn is_valid_youtube_handle(candidate: &str) -> bool {
    let Some(name) = candidate.strip_prefix('@') else {
        return false;
    };
    let char_count = name.chars().count();
    (1..=64).contains(&char_count)
        && name.chars().next().is_some_and(char::is_alphanumeric)
        && name.chars().all(|c| c.is_alphanumeric() || matches!(c, '_' | '-' | '.'))
}

#[must_use]
pub fn is_valid_youtube_video_id(candidate: &str) -> bool {
    !candidate.is_empty()
        && candidate.len() <= 64
        && candidate.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn extract_query_channel_id(parsed: &Url) -> Option<String> {
    parsed.query_pairs().find_map(|(key, value)| {
        (key == "channel_id" && is_valid_youtube_channel_id(&value)).then(|| value.into_owned())
    })
}

fn extract_path_channel_id(parsed: &Url, root_only: bool) -> Option<String> {
    let mut segments = parsed.path_segments()?;
    if root_only {
        let first = segments.next()?;
        let second = segments.next()?;
        return (first.eq_ignore_ascii_case("channel") && is_valid_youtube_channel_id(second))
            .then(|| second.to_owned());
    }
    while let Some(seg) = segments.next() {
        if seg.eq_ignore_ascii_case("channel")
            && let Some(candidate) = segments.next()
            && is_valid_youtube_channel_id(candidate)
        {
            return Some(candidate.to_owned());
        }
    }
    None
}

#[derive(Clone, Copy)]
enum YouTubeChannelUrlMode {
    /// Accepts `?channel_id=<id>` on any `YouTube` web path and `/channel/<id>` at any segment depth.
    Any,
    /// Accepts root `/channel/<id>` paths and `/feeds/videos.xml?channel_id=<id>` feed URLs.
    FeedOrRootPath,
}

fn extract_youtube_channel_id_with_mode(
    input: &str,
    mode: YouTubeChannelUrlMode,
) -> Option<String> {
    let trimmed = input.trim();
    if is_valid_youtube_channel_id(trimmed) {
        return Some(trimmed.to_owned());
    }
    let parsed = Url::parse(trimmed).ok()?;
    if !matches!(parsed.scheme(), "http" | "https")
        || !parsed.username().is_empty()
        || parsed.password().is_some()
        || !is_youtube_web_host(parsed.host_str())
    {
        return None;
    }
    match mode {
        YouTubeChannelUrlMode::Any => {
            extract_query_channel_id(&parsed).or_else(|| extract_path_channel_id(&parsed, false))
        }
        YouTubeChannelUrlMode::FeedOrRootPath => extract_path_channel_id(&parsed, true)
            .or_else(|| is_youtube_feed_url(&parsed).then(|| extract_query_channel_id(&parsed))?),
    }
}

/// Extracts a 24-character `UC...` channel ID from a bare ID, a `youtube.com/.../channel/<id>`
/// URL, or a `youtube.com` URL carrying a `channel_id=<id>` query parameter.
#[must_use]
pub fn extract_youtube_channel_id(input: &str) -> Option<String> {
    extract_youtube_channel_id_with_mode(input, YouTubeChannelUrlMode::Any)
}

/// Extracts a 24-character `UC...` channel ID from a bare ID, a root `youtube.com/channel/<id>`
/// URL, or a `youtube.com/feeds/videos.xml?channel_id=<id>` feed URL.
#[must_use]
pub fn extract_youtube_feed_channel_id(raw_url: &str) -> Option<String> {
    extract_youtube_channel_id_with_mode(raw_url, YouTubeChannelUrlMode::FeedOrRootPath)
}

#[must_use]
fn is_valid_youtube_playlist_id(candidate: &str) -> bool {
    (2..=128).contains(&candidate.len())
        && candidate.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn parse_http_or_https_fallback(raw: &str) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let parsed = Url::parse(trimmed).ok().or_else(|| {
        if trimmed.contains("://") { None } else { Url::parse(&format!("https://{trimmed}")).ok() }
    })?;
    matches!(parsed.scheme(), "http" | "https").then_some(parsed)
}

#[must_use]
pub fn extract_youtube_playlist_id(input: &str) -> Option<String> {
    let trimmed = input.trim();
    let parsed = Url::parse(trimmed).ok()?;
    extract_youtube_playlist_id_from_url(&parsed)
}

/// Like [`extract_youtube_playlist_id`], but also accepts scheme-less inputs such as
/// `youtube.com/playlist?list=...`.
#[must_use]
pub fn extract_youtube_playlist_id_lenient(input: &str) -> Option<String> {
    let parsed = parse_http_or_https_fallback(input)?;
    extract_youtube_playlist_id_from_url(&parsed)
}

fn extract_youtube_playlist_id_from_url(parsed: &Url) -> Option<String> {
    if !matches!(parsed.scheme(), "http" | "https") || !is_youtube_web_host(parsed.host_str()) {
        return None;
    }

    if parsed.path().trim_end_matches('/').eq_ignore_ascii_case("/feeds/videos.xml") {
        for (key, value) in parsed.query_pairs() {
            if key == "playlist_id" && is_valid_youtube_playlist_id(&value) {
                return Some(value.into_owned());
            }
        }
        return None;
    }

    if parsed.path().trim_end_matches('/').eq_ignore_ascii_case("/playlist") {
        for (key, value) in parsed.query_pairs() {
            if key == "list" && is_valid_youtube_playlist_id(&value) {
                return Some(value.into_owned());
            }
        }
    }

    None
}

/// Returns `true` when `raw_url` points to a `YouTube` channel page (`/@handle`, `/channel/UC...`,
/// `/c/<name>`, or `/user/<name>`), with optional omitted scheme.
#[must_use]
fn is_youtube_channel_page_url(raw_url: &str) -> bool {
    let Some(parsed) = parse_http_or_https_fallback(raw_url) else {
        return false;
    };
    if !is_youtube_web_host(parsed.host_str()) {
        return false;
    }
    let segments: Vec<&str> = parsed.path().split('/').filter(|s| !s.is_empty()).collect();
    let Some(&first) = segments.first() else {
        return false;
    };
    if first.starts_with('@') {
        is_valid_youtube_handle(first)
    } else if first.eq_ignore_ascii_case("channel") {
        segments.get(1).is_some_and(|s| is_valid_youtube_channel_id(s))
    } else if first.eq_ignore_ascii_case("c") || first.eq_ignore_ascii_case("user") {
        segments.get(1).is_some_and(|s| !s.trim().is_empty())
    } else {
        false
    }
}

/// Returns `true` when `raw_input` is a bare `@handle`, `UC...` channel ID, `YouTube` channel
/// page, playlist URL, or `YouTube` Atom feed URL.
#[must_use]
pub fn is_youtube_channel_or_feed(raw_input: &str) -> bool {
    let trimmed = raw_input.trim();
    if trimmed.is_empty() {
        return false;
    }
    is_valid_youtube_handle(trimmed)
        || is_valid_youtube_channel_id(trimmed)
        || is_youtube_channel_page_url(trimmed)
        || extract_youtube_playlist_id_lenient(trimmed).is_some()
        || parse_http_or_https_fallback(trimmed).is_some_and(|u| is_youtube_feed_url(&u))
}

/// Canonicalizes `YouTube` video and mobile/HTTP web URLs to `https://www.youtube.com`.
///
/// Rewrites video links (`youtu.be`, `/shorts/`, `/live/`, `/embed/`, `m.youtube.com`,
/// `youtube-nocookie.com`) to `https://www.youtube.com/watch?v=<id>`.
/// Returns the trimmed input unchanged for any non-public, credentialed, non-default-port,
/// control-character, or malformed URL so downstream strict validators reject it cleanly.
#[must_use]
pub fn canonicalize_youtube_web_url(raw_url: &str) -> String {
    let trimmed = raw_url.trim();
    let Ok(parsed) = parse_public_url(trimmed) else {
        return trimmed.to_owned();
    };
    if parsed.port().is_some() {
        return trimmed.to_owned();
    }
    if let Some(vid) = extract_youtube_video_id(&parsed) {
        return format!("https://www.youtube.com/watch?v={vid}");
    }
    let Some(raw_host) = parsed.host_str() else {
        return trimmed.to_owned();
    };
    let normalized_host = raw_host.strip_suffix('.').unwrap_or(raw_host).to_ascii_lowercase();
    let is_yt_web = is_youtube_web_host(Some(&normalized_host))
        || is_youtube_nocookie_host(Some(&normalized_host));
    let needs_rewrite = is_yt_web
        && (normalized_host != "www.youtube.com"
            || raw_host.ends_with('.')
            || parsed.scheme() == "http");
    if !needs_rewrite {
        return trimmed.to_owned();
    }
    let path = if parsed.path().is_empty() { "/" } else { parsed.path() };
    let query_suffix =
        parsed.query().filter(|q| !q.is_empty()).map_or_else(String::new, |q| format!("?{q}"));
    format!("https://www.youtube.com{path}{query_suffix}")
}

pub(crate) fn youtube_feed_url_for_channel_id(channel_id: &str) -> Result<Url> {
    parse_public_url(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={channel_id}"))
}

pub(crate) fn youtube_feed_url_for_playlist_id(playlist_id: &str) -> Result<Url> {
    parse_public_url(&format!("https://www.youtube.com/feeds/videos.xml?playlist_id={playlist_id}"))
}

/// Extracts a `YouTube` video ID from `url` using caller-supplied ID validation `is_valid`.
///
/// Supports `watch` (scanning all `v=` query pairs for the first match satisfying `is_valid`),
/// `shorts`, `embed`, `v`, `live`, and `youtu.be` URLs across `http` and `https`.
#[must_use]
pub(crate) fn extract_youtube_video_id_with(
    url: &Url,
    is_valid: impl Fn(&str) -> bool,
) -> Option<String> {
    if !matches!(url.scheme(), "http" | "https") {
        return None;
    }
    let host = url.host_str()?;
    if is_youtube_web_host(Some(host)) || is_youtube_nocookie_host(Some(host)) {
        if url.path().eq_ignore_ascii_case("/watch") {
            for (key, value) in url.query_pairs() {
                if key == "v" && is_valid(&value) {
                    return Some(value.into_owned());
                }
            }
        } else if let Some(mut segments) = url.path_segments()
            && let Some(prefix) = segments.next()
            && (prefix.eq_ignore_ascii_case("shorts")
                || prefix.eq_ignore_ascii_case("embed")
                || prefix.eq_ignore_ascii_case("v")
                || prefix.eq_ignore_ascii_case("live"))
            && let Some(candidate) = segments.next()
            && is_valid(candidate)
        {
            return Some(candidate.to_owned());
        }
    } else if is_youtu_be_host(Some(host))
        && let Some(mut segments) = url.path_segments()
        && let Some(candidate) = segments.next()
        && is_valid(candidate)
    {
        return Some(candidate.to_owned());
    }
    None
}

#[must_use]
pub fn extract_youtube_video_id(url: &Url) -> Option<String> {
    extract_youtube_video_id_with(url, is_valid_youtube_video_id)
}

#[must_use]
pub fn canonical_youtube_watch_url(url: &Url) -> Option<Url> {
    let video_id = extract_youtube_video_id(url)?;
    Url::parse(&format!("https://www.youtube.com/watch?v={video_id}")).ok()
}

/// Returns the deterministic `YouTube` `hqdefault.jpg` thumbnail URL for a validated `video_id`.
#[must_use]
pub(crate) fn youtube_thumbnail_url_for_video_id(video_id: &str) -> String {
    format!("https://i.ytimg.com/vi/{video_id}/hqdefault.jpg")
}

#[must_use]
pub fn youtube_thumbnail_url(url: &Url) -> Option<String> {
    extract_youtube_video_id(url).map(|vid| youtube_thumbnail_url_for_video_id(&vid))
}

/// Parses `raw_url` and returns the deterministic `YouTube` `hqdefault.jpg` thumbnail URL when it
/// points to a valid `YouTube` video.
#[must_use]
pub fn youtube_thumbnail_url_str(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    youtube_thumbnail_url(&parsed)
}

#[must_use]
pub(crate) fn is_direct_pdf_path(raw_path: &str) -> bool {
    Path::new(raw_path).extension().is_some_and(|ext| ext.eq_ignore_ascii_case("pdf"))
        || raw_path.to_ascii_lowercase().ends_with("/pdf")
}

pub(crate) fn is_direct_pdf_url(url: &Url) -> bool {
    is_direct_pdf_path(url.path())
}

pub(crate) fn is_direct_audio_path(raw_path: &str) -> bool {
    Path::new(raw_path).extension().is_some_and(|ext| {
        matches!(
            ext.to_str().unwrap_or("").to_ascii_lowercase().as_str(),
            "mp3" | "m4a" | "aac" | "ogg" | "oga" | "opus" | "wav" | "flac"
        )
    })
}

#[must_use]
pub fn is_direct_audio_url(url: &Url) -> bool {
    is_direct_audio_path(url.path())
}

pub(crate) fn is_direct_video_path(raw_path: &str) -> bool {
    Path::new(raw_path).extension().is_some_and(|ext| {
        matches!(
            ext.to_str().unwrap_or("").to_ascii_lowercase().as_str(),
            "mp4" | "m4v" | "webm" | "mov"
        )
    })
}

#[must_use]
pub fn is_direct_video_url(url: &Url) -> bool {
    is_direct_video_path(url.path())
}

const MAX_IMG_SRC_URL_BYTES: usize = 4_096;

const EMOJI_IMAGE_URL_MARKERS: [&str; 5] = [
    "/images/core/emoji/",
    "/wp-includes/images/smilies/",
    "/wpcom-smileys/",
    "twemoji.maxcdn.com/",
    "/twemoji/",
];

const TRACKING_IMAGE_URL_MARKERS: [&str; 5] =
    ["feeds.feedburner.com/~", "/spacer.gif", "/blank.gif", "/1x1.gif", "/pixel.gif"];

pub(crate) fn has_disallowed_image_scheme(candidate: &str) -> bool {
    let lower = candidate.to_ascii_lowercase();
    lower.starts_with("data:")
        || lower.starts_with("javascript:")
        || lower.starts_with("mailto:")
        || lower.starts_with("blob:")
}

pub(crate) fn is_tracking_image_url(raw_url: &str) -> bool {
    let full_lower = raw_url.to_ascii_lowercase();
    TRACKING_IMAGE_URL_MARKERS.iter().any(|marker| full_lower.contains(marker))
}

/// Returns `true` when `raw_url` points to a known WordPress/Twemoji inline emoji asset.
#[must_use]
pub(crate) fn is_emoji_image_url(raw_url: &str) -> bool {
    let lower = raw_url.to_ascii_lowercase();
    EMOJI_IMAGE_URL_MARKERS.iter().any(|marker| lower.contains(marker))
}

/// Returns `true` when `raw_url` points to an icon, vector graphic, emoji asset, or tracking pixel
/// that should not be used as an article thumbnail.
#[must_use]
pub fn is_non_thumbnail_url(raw_url: &str) -> bool {
    let path_part =
        raw_url.split('#').next().unwrap_or(raw_url).split('?').next().unwrap_or(raw_url);
    if Path::new(path_part).extension().is_some_and(|ext| {
        ext.eq_ignore_ascii_case("svg")
            || ext.eq_ignore_ascii_case("svgz")
            || ext.eq_ignore_ascii_case("ico")
    }) {
        return true;
    }
    is_emoji_image_url(raw_url) || is_tracking_image_url(raw_url)
}

/// Returns `true` when `raw` is a safe, public `https://` artwork URL that is not an icon,
/// vector graphic, favicon proxy, emoji, or tracking pixel.
#[must_use]
pub fn is_usable_media_art_url(raw: &str) -> bool {
    let Some(clean) = crate::url_guard::sanitize_public_http_href(raw) else {
        return false;
    };
    if !clean.to_ascii_lowercase().starts_with("https://") || is_non_thumbnail_url(clean) {
        return false;
    }
    let Ok(parsed) = Url::parse(clean) else {
        return false;
    };
    let lower_host =
        parsed.host_str().map_or_default(|h| h.trim_end_matches('.').to_ascii_lowercase());
    let lower_path = crate::url_guard::decode_percent_utf8(parsed.path()).to_ascii_lowercase();
    let is_favicon_proxy = lower_host == "icons.duckduckgo.com"
        || lower_host.ends_with(".icons.duckduckgo.com")
        || ((lower_host == "google.com" || lower_host.ends_with(".google.com"))
            && lower_path.starts_with("/s2/favicons"))
        || ((lower_host == "gstatic.com" || lower_host.ends_with(".gstatic.com"))
            && lower_path.contains("/faviconv2"));
    !is_favicon_proxy
        && !lower_path.contains("favicon")
        && !lower_path.contains("apple-touch-icon")
        && !lower_path.contains("safari-pinned-tab")
        && !lower_path.contains("mstile-")
}

/// Resolves and validates a candidate thumbnail image URL against an optional `base_url`.
///
/// Rejects SSRF targets, non-HTTP(S) schemes, embedded credentials, non-canonical IPv4 literals,
/// URLs exceeding [`MAX_SYNC_URL_LEN`], emojis, tracking pixels, and `.svg`/`.ico` assets.
#[must_use]
pub fn resolve_and_validate_thumbnail_url(raw: &str, base_url: Option<&Url>) -> Option<String> {
    let candidate = raw.trim();
    if candidate.is_empty()
        || candidate.len() > MAX_SYNC_URL_LEN
        || has_ascii_control_byte(candidate)
        || has_disallowed_image_scheme(candidate)
    {
        return None;
    }
    let parsed = resolve_public_url(candidate, base_url)?;
    if parsed.as_str().len() > MAX_SYNC_URL_LEN || is_non_thumbnail_url(parsed.as_str()) {
        return None;
    }
    Some(parsed.into())
}

fn contains_ascii_img_tag_hint(html: &str) -> bool {
    let bytes = html.as_bytes();
    let mut pos = 0usize;
    while let Some(rel) = memchr::memchr(b'<', &bytes[pos..]) {
        let lt = pos + rel;
        if let Some(after) = bytes.get(lt + 1..lt + 4)
            && after.eq_ignore_ascii_case(b"img")
        {
            return true;
        }
        pos = lt + 1;
    }
    false
}

fn scan_html_article_images(
    html: &str,
    base_url: Option<&Url>,
    mut on_url: impl FnMut(String) -> bool,
) {
    if !contains_ascii_img_tag_hint(html) {
        return;
    }
    let doc = parse_html_document(html);
    walk_elements(&doc.nodes, &META_CLEAN_CONTENT_TAGS, &mut |el| {
        if el.tag == "img"
            && let Some(raw_src) = el.attr("src")
            && !raw_src.is_empty()
            && raw_src.len() <= MAX_IMG_SRC_URL_BYTES
            && let Some(resolved) = resolve_thumbnail_from_img_attrs(
                Some(raw_src),
                el.attr("width"),
                el.attr("height"),
                el.attr("class"),
                el.attr("alt"),
                base_url,
            )
        {
            return on_url(resolved);
        }
        true
    });
}

/// Scans HTML for the first valid raster `<img src="...">` URL resolved against `base_url`.
///
/// Enforces public-URL SSRF validation and skips tracking pixels (`<= 32px`), inline emojis,
/// footnote icons, `.svg`/`.ico` images, and non-prose subtrees.
#[must_use]
pub fn extract_first_image_url_with_base(html: &str, base_url: Option<&Url>) -> Option<String> {
    if html.trim().is_empty() {
        return None;
    }
    let mut found = None;
    scan_html_article_images(html, base_url, |resolved| {
        found = Some(resolved);
        false
    });
    found
}

/// Extracts the first resolved, SSRF-validated article thumbnail image URL from raw HTML in
/// guaranteed linear time.
#[must_use]
pub fn extract_first_image_url_from_html(html: &str, base_url: Option<&str>) -> Option<String> {
    let parsed_base = base_url.and_then(|b| Url::parse(b.trim()).ok());
    extract_first_image_url_with_base(html, parsed_base.as_ref())
}

/// Extracts all distinct resolved, SSRF-validated article image URLs from raw HTML in document
/// order in linear time.
#[must_use]
pub fn extract_all_image_urls_from_html(html: &str, base_url: Option<&str>) -> Vec<String> {
    if html.trim().is_empty() {
        return Vec::new();
    }
    let parsed_base = base_url.and_then(|b| Url::parse(b.trim()).ok());
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    scan_html_article_images(html, parsed_base.as_ref(), |resolved| {
        if seen.insert(resolved.clone()) {
            out.push(resolved);
        }
        true
    });
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_extract_arxiv_id_rejects_query_injection() {
        assert_eq!(extract_arxiv_id("2301.07041v2").as_deref(), Some("2301.07041v2"));
        assert_eq!(extract_arxiv_id("2301.07041.PDF").as_deref(), Some("2301.07041"));
        assert_eq!(strip_arxiv_version("2202.00002V3"), "2202.00002");
        assert_eq!(extract_arxiv_id("hep-th/9901001").as_deref(), Some("hep-th/9901001"));
        assert!(extract_arxiv_id("2301.07041&max_results=999").is_none());
        assert!(extract_arxiv_id("2301.07041%26search_query=all").is_none());
        assert!(extract_arxiv_id("../etc/passwd").is_none());
        // Multi-byte UTF-8 inputs where `len - 4` falls inside a UTF-8 sequence must never panic
        assert!(extract_arxiv_id("https://arxiv.org/abs/fo€ab").is_none());
        assert!(extract_arxiv_id("2407.12ééa").is_none());
    }

    #[test]
    fn test_extract_arxiv_id_and_html_url_strict_validation() {
        for (input, expected_id) in [
            ("https://arxiv.org/abs/2612.32252", "2612.32252"),
            ("https://arxiv.org/pdf/2612.32252v1.pdf", "2612.32252v1"),
            ("https://arxiv.org/pdf/2612.32252.pdf/", "2612.32252"),
            ("https://arxiv.org/html/2612.32252", "2612.32252"),
            ("https://arxiv.org/html/2612.32252v2/", "2612.32252v2"),
            ("https://arxiv.org/abs/hep-th/9901001v2", "hep-th/9901001v2"),
            ("https://arxiv.org/pdf/2612.32252?ref=/abs/9999.99999", "2612.32252"),
            ("https://arxiv.org/pdf/2612.32252#/abs/9999.99999", "2612.32252"),
            ("oai:arXiv.org:2612.32252v1", "2612.32252v1"),
            ("arXiv:hep-th/9901001", "hep-th/9901001"),
            ("2612.32252", "2612.32252"),
        ] {
            assert_eq!(extract_arxiv_id(input).as_deref(), Some(expected_id), "input={input}");
            assert_eq!(
                arxiv_html_url(input).as_ref().map(Url::as_str),
                Some(format!("https://arxiv.org/html/{expected_id}").as_str()),
                "html_url input={input}"
            );
        }

        let html_url = Url::parse("https://arxiv.org/html/2612.32252v1").expect("valid url");
        assert_eq!(
            arxiv_pdf_url(&html_url).as_ref().map(Url::as_str),
            Some("https://arxiv.org/pdf/2612.32252v1.pdf")
        );

        for rejected in [
            "ftp://evil.com/abs/2612.32252",
            "ftp://arxiv.org/abs/2612.32252",
            "example.com/abs/2612.32252",
            "javascript:alert(1)//abs/2612.32252",
            "https://user:pass@arxiv.org/abs/2612.32252",
            "https://arxiv.org/pdf/foo/abs/9999.99999",
            "https://arxiv.org/abs/2612.32252/extra",
            "https://arxiv.org/abs/a/.b",
            "example.com",
            "hello-world",
            "foo/bar",
        ] {
            assert_eq!(extract_arxiv_id(rejected), None, "must reject {rejected}");
            assert_eq!(arxiv_html_url(rejected), None, "html_url must reject {rejected}");
        }
    }

    #[test]
    fn test_canonical_arxiv_abstract_url_normalizes_abs_and_pdf_urls() {
        for (raw, expected) in [
            ("http://arxiv.org/abs/2301.07041v2", "https://arxiv.org/abs/2301.07041"),
            ("https://arxiv.org/pdf/1706.03762v5.pdf", "https://arxiv.org/abs/1706.03762"),
            ("https://arxiv.org/pdf/1706.03762v5.PDF", "https://arxiv.org/abs/1706.03762"),
            (
                "http://export.arxiv.org/pdf/hep-th/9901001v2.pdf",
                "https://arxiv.org/abs/hep-th/9901001",
            ),
            ("https://arxiv.org./pdf/2301.07041", "https://arxiv.org/abs/2301.07041"),
        ] {
            let parsed = Url::parse(raw).expect("valid url");
            assert_eq!(
                canonical_arxiv_abstract_url(&parsed).as_ref().map(Url::as_str),
                Some(expected),
                "raw={raw}"
            );
        }
        let non_arxiv = Url::parse("https://example.com/pdf/1706.03762.pdf").expect("valid url");
        assert_eq!(canonical_arxiv_abstract_url(&non_arxiv), None);
        let arxiv_html = Url::parse("https://arxiv.org/html/2301.07041v1").expect("valid url");
        assert_eq!(canonical_arxiv_abstract_url(&arxiv_html), None);
        let ftp_arxiv = Url::parse("ftp://arxiv.org/pdf/2301.07041.pdf").expect("valid url");
        assert_eq!(canonical_arxiv_abstract_url(&ftp_arxiv), None);
    }

    #[test]
    fn test_youtube_host_video_id_and_handle_helpers() {
        for host in [
            "youtube.com",
            "www.youtube.com",
            "m.youtube.com",
            "music.youtube.com",
            "youtu.be",
            "www.youtu.be",
            "youtu.be.",
        ] {
            assert!(is_youtube_host(Some(host)), "expected youtube host for {host}");
        }
        assert!(!is_youtube_host(Some("notyoutube.com")));
        assert!(!is_youtube_host(Some("evil-youtu.be")));
        assert!(!is_youtube_feed_url(
            &Url::parse("https://youtu.be/feeds/videos.xml?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA")
                .expect("valid url")
        ));

        for raw in [
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/embed/dQw4w9WgXcQ",
            "https://www.youtube.com/v/dQw4w9WgXcQ",
            "https://www.youtube.com/live/dQw4w9WgXcQ?si=abc",
            "https://youtu.be/dQw4w9WgXcQ?t=42",
            "https://www.youtu.be/dQw4w9WgXcQ",
        ] {
            let parsed = Url::parse(raw).expect("valid url");
            assert_eq!(
                extract_youtube_video_id(&parsed).as_deref(),
                Some("dQw4w9WgXcQ"),
                "raw={raw}"
            );
            assert_eq!(
                canonical_youtube_watch_url(&parsed).as_ref().map(Url::as_str),
                Some("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
                "raw={raw}"
            );
        }

        assert!(is_valid_youtube_handle("@3Blue1Brown"));
        assert!(is_valid_youtube_handle("@channel_name-1.2"));
        assert!(!is_valid_youtube_handle("3Blue1Brown"));
        assert!(!is_valid_youtube_handle("@"));
        assert!(!is_valid_youtube_handle("@bad handle"));
        assert!(!is_valid_youtube_handle("@bad/handle"));
        assert!(!is_valid_youtube_handle("@bad?x=1"));
        assert!(!is_valid_youtube_handle("@bad#frag"));
    }

    #[test]
    fn test_is_direct_video_url() {
        for raw in [
            "https://cdn.example.com/episodes/ep1.mp4",
            "https://cdn.example.com/episodes/ep1.M4V?token=abc",
            "https://cdn.example.com/episodes/ep1.webm",
            "https://cdn.example.com/episodes/ep1.MOV",
        ] {
            let parsed = Url::parse(raw).expect("valid url");
            assert!(is_direct_video_url(&parsed), "expected direct video url: {raw}");
        }
        for raw in [
            "https://cdn.example.com/episodes/ep1.mp3",
            "https://cdn.example.com/episodes/ep1.m4a",
            "https://cdn.example.com/episodes/ep1.html",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        ] {
            let parsed = Url::parse(raw).expect("valid url");
            assert!(!is_direct_video_url(&parsed), "unexpected direct video url: {raw}");
        }
    }

    #[test]
    fn test_youtube_nocookie_channel_helpers_and_html_image_scanner() {
        let nocookie =
            Url::parse("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ").expect("url");
        assert_eq!(extract_youtube_video_id(&nocookie).as_deref(), Some("dQw4w9WgXcQ"));
        assert!(is_youtube_any_host(nocookie.host_str()));
        assert!(!is_youtube_host(nocookie.host_str()));
        assert_eq!(
            canonicalize_youtube_web_url("https://m.youtube.com/live/dQw4w9WgXcQ"),
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        );
        assert_eq!(
            canonicalize_youtube_web_url("http://m.youtube.com/@Veritasium?view=1"),
            "https://www.youtube.com/@Veritasium?view=1"
        );
        assert!(is_youtube_channel_page_url("https://www.youtube.com/@Veritasium"));
        assert!(is_youtube_channel_page_url("youtube.com/c/Veritasium"));
        assert!(!is_youtube_channel_page_url("https://www.youtube.com/watch?v=dQw4w9WgXcQ"));
        assert!(is_youtube_channel_or_feed("@Veritasium"));
        assert!(is_youtube_channel_or_feed("UCX6OQ3DkcsbYNE6H8uQQuVA"));
        assert!(!is_youtube_channel_or_feed("https://www.youtube.com/watch?v=dQw4w9WgXcQ"));

        let html = r#"<p><img alt="Chart" src="https://example.com/a.png"><img src='/b.jpg'></p>"#;
        assert_eq!(
            extract_first_image_url_from_html(html, Some("https://example.com/post/")).as_deref(),
            Some("https://example.com/a.png")
        );
        assert_eq!(
            extract_all_image_urls_from_html(html, Some("https://example.com/post/")),
            vec!["https://example.com/a.png", "https://example.com/b.jpg"]
        );
        let adversarial =
            format!("{}<img alt='x' {}", "<img ".repeat(20_000), "foo='bar' ".repeat(2_000));
        assert_eq!(
            extract_first_image_url_from_html(&adversarial, Some("https://example.com/")),
            None
        );
        // Custom elements like `<img-slider>` must not match `<img>`, while long `srcset`
        // attributes before `src` within 8 KB still resolve cleanly.
        let custom_el = r#"<img-slider src="https://example.com/wrong.png"></img-slider>"#;
        assert_eq!(extract_first_image_url_from_html(custom_el, None), None);
        let long_srcset = format!(
            r#"<img srcset="{}" src="https://example.com/hero.jpg">"#,
            "https://cdn.example.com/w.jpg 100w, ".repeat(115)
        );
        assert_eq!(
            extract_first_image_url_from_html(&long_srcset, None).as_deref(),
            Some("https://example.com/hero.jpg")
        );
        // Images inside HTML comments, <script>, <style>, <noscript>, and <template> are ignored.
        let hidden = concat!(
            r#"<!-- <img src="https://example.com/comment.jpg"> -->"#,
            r#"<script>const x = '<img src="https://example.com/script.jpg">';</script>"#,
            r#"<noscript><img src="https://example.com/noscript.jpg"></noscript>"#,
            r#"<template><img src="https://example.com/template.jpg"></template>"#,
            r#"<img src="https://example.com/real.jpg?a=1&amp;b=2">"#,
        );
        assert_eq!(
            extract_all_image_urls_from_html(hidden, None),
            vec!["https://example.com/real.jpg?a=1&b=2"]
        );
    }

    #[test]
    fn test_youtube_channel_id_extractors() {
        assert_eq!(
            extract_youtube_feed_channel_id("https://example.org/channel/UCX6OQ3DkcsbYNE6H8uQQuVA"),
            None
        );
        assert_eq!(
            extract_youtube_feed_channel_id(
                "https://www.youtube.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA/videos"
            )
            .as_deref(),
            Some("UCX6OQ3DkcsbYNE6H8uQQuVA")
        );
        assert_eq!(
            extract_youtube_feed_channel_id(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA"
            )
            .as_deref(),
            Some("UCX6OQ3DkcsbYNE6H8uQQuVA")
        );
        assert_eq!(
            extract_youtube_feed_channel_id(
                "https://www.youtube.com/watch?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA"
            ),
            None
        );
        assert_eq!(
            extract_youtube_channel_id(
                "https://www.youtube.com/watch?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA"
            )
            .as_deref(),
            Some("UCX6OQ3DkcsbYNE6H8uQQuVA")
        );
        assert_eq!(
            extract_youtube_channel_id(
                "https://user:pass@www.youtube.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA"
            ),
            None
        );
        assert_eq!(
            extract_youtube_feed_channel_id(
                "https://www.youtube.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA_EXTRA"
            ),
            None
        );
        assert_eq!(
            extract_youtube_feed_channel_id(
                "https://www.youtube.com/foo/channel/UCX6OQ3DkcsbYNE6H8uQQuVA"
            ),
            None
        );
        assert_eq!(
            extract_youtube_channel_id(
                "https://www.youtube.com/foo/channel/UCX6OQ3DkcsbYNE6H8uQQuVA"
            )
            .as_deref(),
            Some("UCX6OQ3DkcsbYNE6H8uQQuVA")
        );
    }

    #[test]
    fn test_article_image_extraction_enforces_ssrf_and_skips_tracking_pixels_and_emojis() {
        assert!(is_emoji_image_url("https://s.w.org/images/core/emoji/15/72x72/1f600.png"));
        assert!(is_emoji_image_url(
            "https://example.com/wp-includes/images/smilies/icon_smile.gif"
        ));
        assert!(is_non_thumbnail_url("https://example.com/icon.svg?v=2"));
        let post_base = Url::parse("https://example.com/post/").expect("valid post base url");
        let private_base = Url::parse("http://127.0.0.1/post/").expect("valid private base url");
        assert_eq!(
            resolve_and_validate_thumbnail_url("/b.jpg", Some(&post_base)).as_deref(),
            Some("https://example.com/b.jpg")
        );

        // SSRF targets (loopback, private, link-local, CGNAT, Tailnet, credentialed, non-canonical
        // IPv4, disallowed ports, and protocol-relative private hosts) must all be rejected.
        for bad in [
            "http://127.0.0.1/secret.png",
            "http://localhost/secret.png",
            "http://192.168.1.5/cam.jpg",
            "http://10.0.0.1/internal.png",
            "http://169.254.169.254/latest/meta-data",
            "http://100.64.0.1/tailnet.png",
            "http://[::1]/secret.png",
            "http://[fe80::1]/linklocal.png",
            "http://[fd00::1]/ula.png",
            "http://[::ffff:127.0.0.1]/mapped.png",
            "https://nas.local/avatar.png",
            "https://svc.internal/avatar.png",
            "https://roche.tail1234.ts.net/avatar.png",
            "https://user:pass@example.com/img.png",
            "http://0x5db8d822/img.png",
            "//127.0.0.1/secret.png",
            "//0x5db8d822/img.png",
            "https://example.com:6379/img.png",
            "javascript:alert(1)",
            "data:image/png;base64,AAAA",
        ] {
            assert_eq!(
                resolve_and_validate_thumbnail_url(bad, Some(&post_base)),
                None,
                "resolve_and_validate_thumbnail_url must reject {bad}"
            );
        }
        // Relative image against a private base_url must also be rejected.
        assert_eq!(resolve_and_validate_thumbnail_url("/internal.png", Some(&private_base)), None);

        let html = concat!(
            r#"<img src="http://127.0.0.1/ssrf.png">"#,
            r#"<img src="http://169.254.169.254/latest/meta-data">"#,
            r#"<img src="http://100.64.0.42/cgnat.png">"#,
            r#"<img src="https://user:pass@example.com/cred.png">"#,
            r#"<img src="https://example.com/pixel.png" width="1" height="1">"#,
            r#"<img src="https://example.com/small.png" width="32px">"#,
            r#"<img class="wp-smiley" src="https://example.com/smile.png">"#,
            r#"<img class="emoji" src="https://example.com/wave.png">"#,
            r#"<img alt="↩" src="https://example.com/backarrow.png">"#,
            r#"<img src="https://example.com/vector.svg">"#,
            r#"<img src="/hero-1.png" width="640" height="480">"#,
            r#"<img src="gallery/hero-2.webp">"#,
        );
        assert_eq!(
            extract_first_image_url_from_html(html, Some("https://example.com/posts/1/"))
                .as_deref(),
            Some("https://example.com/hero-1.png")
        );
        assert_eq!(
            extract_all_image_urls_from_html(html, Some("https://example.com/posts/1/")),
            vec![
                "https://example.com/hero-1.png",
                "https://example.com/posts/1/gallery/hero-2.webp"
            ]
        );
        assert_eq!(
            extract_all_image_urls_from_html(
                r#"<img src="/secret.png">"#,
                Some("https://box.tail1234.ts.net/post/")
            ),
            Vec::<String>::new()
        );
        // Quoted `>` inside attributes must not truncate `<img>` parsing.
        assert_eq!(
            extract_first_image_url_from_html(
                r#"<img alt="a > b" src="https://example.com/hero.jpg">"#,
                None,
            )
            .as_deref(),
            Some("https://example.com/hero.jpg")
        );
    }

    #[test]
    fn test_canonicalize_youtube_web_url_preserves_credentials_and_normalizes_trailing_dot() {
        for rejected in [
            "https://user:pass@m.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw",
            "https://@m.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://m.youtube.com:6379/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com:6379/watch?v=dQw4w9WgXcQ",
            "http://m.youtube.com:8080/@Veritasium",
            "https://m.you\ttube.com/watch?v=dQw4w9WgXcQ",
            "https://m.youtube.com\\@Veritasium",
            "https://www.youtube.com.../channel/UCYO_jab_esuFRV4b17AJtAw/videos",
        ] {
            assert_eq!(
                canonicalize_youtube_web_url(rejected),
                rejected,
                "canonicalize_youtube_web_url must preserve invalid URL for downstream rejection: {rejected}"
            );
        }
        assert_eq!(
            canonicalize_youtube_web_url(
                "https://www.youtube.com./channel/UCYO_jab_esuFRV4b17AJtAw/videos"
            ),
            "https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw/videos"
        );
        assert_eq!(
            canonicalize_youtube_web_url("https://m.youtube.com:443/watch?v=dQw4w9WgXcQ"),
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        );
    }
}
