use std::{collections::HashSet, path::Path};

use anyhow::Result;
use url::Url;

use crate::url_guard::{parse_public_url, resolve_article_image_url};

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

#[must_use]
pub fn extract_arxiv_id(url_or_id: &str) -> Option<String> {
    let trimmed = url_or_id.trim();
    let is_http = trimmed.get(..7).is_some_and(|p| p.eq_ignore_ascii_case("http://"))
        || trimmed.get(..8).is_some_and(|p| p.eq_ignore_ascii_case("https://"));
    if is_http {
        let parsed = Url::parse(trimmed).ok()?;
        if !is_arxiv_host(parsed.host_str()) {
            return None;
        }
        let path = parsed.path();
        if !path.starts_with("/abs/") && !path.starts_with("/pdf/") {
            return None;
        }
    }
    let stripped_oai = trimmed
        .strip_prefix("oai:arXiv.org:")
        .or_else(|| trimmed.strip_prefix("arXiv:"))
        .or_else(|| trimmed.strip_prefix("arxiv:"))
        .unwrap_or(trimmed);

    let id_part = stripped_oai
        .find("/abs/")
        .map(|idx| &stripped_oai[idx + "/abs/".len()..])
        .or_else(|| stripped_oai.find("/pdf/").map(|idx| &stripped_oai[idx + "/pdf/".len()..]))
        .unwrap_or(stripped_oai);

    let cleaned = id_part.split(&['?', '#'][..]).next().unwrap_or(id_part);
    let cleaned = if cleaned.len() > 4
        && cleaned.as_bytes()[cleaned.len() - 4..].eq_ignore_ascii_case(b".pdf")
    {
        &cleaned[..cleaned.len() - 4]
    } else {
        cleaned
    }
    .trim_matches('/');

    is_valid_arxiv_id(cleaned).then(|| cleaned.to_string())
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

/// Canonicalizes an arXiv `/abs/` or `/pdf/` URL to HTTPS without a `vN` version suffix
/// (`https://arxiv.org/abs/<id>`) so Rust and Android generate identical deterministic item UUIDs.
#[must_use]
pub fn canonical_arxiv_abstract_url(raw_url: &Url) -> Option<Url> {
    if !matches!(raw_url.scheme(), "http" | "https") {
        return None;
    }
    let path = raw_url.path();
    if !is_arxiv_host(raw_url.host_str())
        || (!path.starts_with("/abs/") && !path.starts_with("/pdf/"))
    {
        return None;
    }
    let arxiv_id = extract_arxiv_id(raw_url.as_str())?;
    let versionless = strip_arxiv_version(&arxiv_id);
    if !is_valid_arxiv_id(versionless) {
        return None;
    }
    Url::parse(&format!("https://arxiv.org/abs/{versionless}")).ok()
}

/// String-based wrapper over [`canonical_arxiv_abstract_url`].
#[must_use]
pub fn canonical_arxiv_abstract_url_str(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    canonical_arxiv_abstract_url(&parsed).map(String::from)
}

#[must_use]
pub(crate) fn arxiv_pdf_url(paper_url: &Url) -> Option<Url> {
    if !is_arxiv_host(paper_url.host_str()) {
        return None;
    }
    let path = paper_url.path();
    if !path.starts_with("/abs/") && !path.starts_with("/pdf/") {
        return None;
    }
    let arxiv_id = extract_arxiv_id(paper_url.as_str())?;
    if !is_valid_arxiv_id(&arxiv_id) {
        return None;
    }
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
pub fn is_youtube_nocookie_host(host: Option<&str>) -> bool {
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

#[must_use]
pub fn extract_youtube_channel_id(input: &str) -> Option<String> {
    let trimmed = input.trim();

    if is_valid_youtube_channel_id(trimmed) {
        return Some(trimmed.to_string());
    }

    let parsed = Url::parse(trimmed).ok()?;
    if !is_youtube_web_host(parsed.host_str()) {
        return None;
    }

    for (key, value) in parsed.query_pairs() {
        if key == "channel_id" && is_valid_youtube_channel_id(&value) {
            return Some(value.into_owned());
        }
    }

    let mut segments = parsed.path_segments()?;
    while let Some(seg) = segments.next() {
        if seg.eq_ignore_ascii_case("channel")
            && let Some(candidate) = segments.next()
            && is_valid_youtube_channel_id(candidate)
        {
            return Some(candidate.to_string());
        }
    }

    None
}

#[must_use]
pub fn is_valid_youtube_playlist_id(candidate: &str) -> bool {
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

/// Extracts a 24-character `UC...` channel ID from a bare ID or `youtube.com/channel/<id>` URL.
///
/// When `match_path_only` is `true`, matches `/channel/<id>` anywhere in the string (used for
/// HTML `<link rel="canonical">` and `og:url` extraction).
#[must_use]
pub fn extract_youtube_channel_path_id(raw_input: &str, match_path_only: bool) -> Option<String> {
    let trimmed = raw_input.trim();
    if is_valid_youtube_channel_id(trimmed) {
        return Some(trimmed.to_owned());
    }
    if match_path_only {
        let lower = trimmed.to_ascii_lowercase();
        let needle = "/channel/";
        let mut start = 0;
        while let Some(rel) = lower[start..].find(needle) {
            let id_start = start + rel + needle.len();
            let rest = &trimmed[id_start..];
            let seg_end = rest
                .find(|c: char| !(c.is_ascii_alphanumeric() || matches!(c, '_' | '-')))
                .unwrap_or(rest.len());
            let candidate = &rest[..seg_end];
            if is_valid_youtube_channel_id(candidate) {
                return Some(candidate.to_owned());
            }
            start = id_start;
        }
        return None;
    }
    let parsed = Url::parse(trimmed).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") || !is_youtube_web_host(parsed.host_str()) {
        return None;
    }
    let mut segments = parsed.path_segments()?;
    let first = segments.next()?;
    let second = segments.next()?;
    (first.eq_ignore_ascii_case("channel") && is_valid_youtube_channel_id(second))
        .then(|| second.to_owned())
}

/// Extracts a `UC...` channel ID from a bare ID, a `youtube.com/channel/<id>` URL, or a
/// `youtube.com/feeds/videos.xml?channel_id=<id>` feed URL.
#[must_use]
pub fn extract_youtube_feed_channel_id(raw_url: &str) -> Option<String> {
    let trimmed = raw_url.trim();
    if let Some(id) = extract_youtube_channel_path_id(trimmed, false) {
        return Some(id);
    }
    let parsed = Url::parse(trimmed).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") || !is_youtube_feed_url(&parsed) {
        return None;
    }
    for (key, value) in parsed.query_pairs() {
        if key == "channel_id" && is_valid_youtube_channel_id(&value) {
            return Some(value.into_owned());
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
        || extract_youtube_channel_path_id(trimmed, false).is_some()
        || is_youtube_channel_page_url(trimmed)
        || extract_youtube_playlist_id_lenient(trimmed).is_some()
        || parse_http_or_https_fallback(trimmed).is_some_and(|u| is_youtube_feed_url(&u))
}

/// Canonicalizes `YouTube` video and mobile/HTTP web URLs to `https://www.youtube.com`.
///
/// Rewrites video links (`youtu.be`, `/shorts/`, `/live/`, `/embed/`, `m.youtube.com`,
/// `youtube-nocookie.com`) to `https://www.youtube.com/watch?v=<id>`.
#[must_use]
pub fn canonicalize_youtube_web_url(raw_url: &str) -> String {
    let trimmed = raw_url.trim();
    let Ok(parsed) = Url::parse(trimmed) else {
        return trimmed.to_owned();
    };
    if !matches!(parsed.scheme(), "http" | "https") {
        return trimmed.to_owned();
    }
    if let Some(vid) = extract_youtube_video_id(&parsed) {
        return format!("https://www.youtube.com/watch?v={vid}");
    }
    let host = parsed.host_str().map(|h| h.trim_end_matches('.').to_ascii_lowercase());
    let Some(host_str) = host.as_deref() else {
        return trimmed.to_owned();
    };
    let is_yt_web = is_youtube_web_host(Some(host_str)) || is_youtube_nocookie_host(Some(host_str));
    let needs_rewrite = is_yt_web && (host_str != "www.youtube.com" || parsed.scheme() == "http");
    if !needs_rewrite {
        return trimmed.to_owned();
    }
    let path = if parsed.path().is_empty() { "/" } else { parsed.path() };
    let query_suffix =
        parsed.query().filter(|q| !q.is_empty()).map_or_else(String::new, |q| format!("?{q}"));
    format!("https://www.youtube.com{path}{query_suffix}")
}

pub fn youtube_feed_url_for_channel_id(channel_id: &str) -> Result<Url> {
    parse_public_url(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={channel_id}"))
}

pub(crate) fn youtube_feed_url_for_playlist_id(playlist_id: &str) -> Result<Url> {
    parse_public_url(&format!("https://www.youtube.com/feeds/videos.xml?playlist_id={playlist_id}"))
}

#[must_use]
pub fn extract_youtube_video_id(url: &Url) -> Option<String> {
    if !matches!(url.scheme(), "http" | "https") {
        return None;
    }
    let host = url.host_str()?;
    if is_youtube_web_host(Some(host)) || is_youtube_nocookie_host(Some(host)) {
        if url.path() == "/watch" {
            for (key, value) in url.query_pairs() {
                if key == "v" && is_valid_youtube_video_id(&value) {
                    return Some(value.into_owned());
                }
            }
        } else if let Some(mut segments) = url.path_segments()
            && let Some(prefix) = segments.next()
            && matches!(prefix, "shorts" | "embed" | "v" | "live")
            && let Some(candidate) = segments.next()
            && is_valid_youtube_video_id(candidate)
        {
            return Some(candidate.to_string());
        }
    } else if is_youtu_be_host(Some(host))
        && let Some(mut segments) = url.path_segments()
        && let Some(candidate) = segments.next()
        && is_valid_youtube_video_id(candidate)
    {
        return Some(candidate.to_string());
    }
    None
}

/// String-based wrapper over [`extract_youtube_video_id`].
#[must_use]
pub fn extract_youtube_video_id_str(raw_url: &str) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    extract_youtube_video_id(&parsed)
}

#[must_use]
pub fn canonical_youtube_watch_url(url: &Url) -> Option<Url> {
    let video_id = extract_youtube_video_id(url)?;
    Url::parse(&format!("https://www.youtube.com/watch?v={video_id}")).ok()
}

#[must_use]
pub fn youtube_thumbnail_url(url: &Url) -> Option<String> {
    extract_youtube_video_id(url).map(|vid| format!("https://i.ytimg.com/vi/{vid}/hqdefault.jpg"))
}

#[must_use]
pub(crate) fn is_direct_pdf_url(url: &Url) -> bool {
    let raw_path = url.path();
    Path::new(raw_path).extension().is_some_and(|ext| ext.eq_ignore_ascii_case("pdf"))
        || raw_path.to_ascii_lowercase().ends_with("/pdf")
}

#[must_use]
pub fn is_direct_audio_url(url: &Url) -> bool {
    let raw_path = url.path();
    Path::new(raw_path).extension().is_some_and(|ext| {
        matches!(
            ext.to_str().unwrap_or("").to_ascii_lowercase().as_str(),
            "mp3" | "m4a" | "aac" | "ogg" | "oga" | "opus" | "wav" | "flac"
        )
    })
}

#[must_use]
pub fn is_direct_video_url(url: &Url) -> bool {
    let raw_path = url.path();
    Path::new(raw_path).extension().is_some_and(|ext| {
        matches!(
            ext.to_str().unwrap_or("").to_ascii_lowercase().as_str(),
            "mp4" | "m4v" | "webm" | "mov"
        )
    })
}

const MAX_IMG_TAG_SCAN_BYTES: usize = 4_096;
const MAX_IMG_TAG_BODY_SCAN_BYTES: usize = MAX_IMG_TAG_SCAN_BYTES * 2;

fn scan_img_src_in_tag_body(tag_body: &str) -> Option<&str> {
    let bytes = tag_body.as_bytes();
    let len = bytes.len();
    let mut i = 0;
    while i < len {
        while i < len && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        let name_start = i;
        while i < len
            && !bytes[i].is_ascii_whitespace()
            && !matches!(bytes[i], b'=' | b'/' | b'"' | b'\'')
        {
            i += 1;
        }
        if i == name_start {
            i += 1;
            continue;
        }
        let attr_name = &tag_body[name_start..i];
        while i < len && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= len || bytes[i] != b'=' {
            continue;
        }
        i += 1;
        while i < len && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= len {
            break;
        }
        let quote = bytes[i];
        if quote == b'"' || quote == b'\'' {
            i += 1;
            let val_start = i;
            while i < len && bytes[i] != quote {
                i += 1;
            }
            if i < len && bytes[i] == quote {
                let val = &tag_body[val_start..i];
                i += 1;
                if attr_name.eq_ignore_ascii_case("src")
                    && !val.is_empty()
                    && val.len() <= MAX_IMG_TAG_SCAN_BYTES
                {
                    return Some(val);
                }
            } else {
                break;
            }
        } else {
            while i < len && !bytes[i].is_ascii_whitespace() {
                i += 1;
            }
        }
    }
    None
}

fn scan_html_img_srcs<'a>(html: &'a str, mut on_src: impl FnMut(&'a str) -> bool) {
    let bytes = html.as_bytes();
    let len = bytes.len();
    let mut pos = 0;
    while pos < len {
        let Some(rel_lt) = memchr::memchr(b'<', &bytes[pos..]) else {
            break;
        };
        let lt = pos + rel_lt;
        let tag_start = lt + 4;
        let is_img =
            bytes.get(lt + 1..tag_start).is_some_and(|prefix| prefix.eq_ignore_ascii_case(b"img"))
                && bytes.get(tag_start).is_some_and(|&b| b.is_ascii_whitespace() || b == b'/');
        if !is_img {
            pos = lt + 1;
            continue;
        }
        let scan_end = tag_start.saturating_add(MAX_IMG_TAG_BODY_SCAN_BYTES).min(len);
        let mut tag_end = tag_start;
        while tag_end < scan_end && !matches!(bytes[tag_end], b'<' | b'>') {
            tag_end += 1;
        }
        // Ensure `tag_end` falls on a UTF-8 character boundary if capped by `MAX_IMG_TAG_SCAN_BYTES`.
        let mut safe_end = tag_end;
        while safe_end > tag_start && !html.is_char_boundary(safe_end) {
            safe_end -= 1;
        }
        if let Some(raw_src) = scan_img_src_in_tag_body(&html[tag_start..safe_end])
            && !on_src(raw_src)
        {
            return;
        }
        pos = if bytes.get(tag_end) == Some(&b'<') { tag_end } else { (tag_end + 1).min(len) };
    }
}

/// Extracts the first resolved article thumbnail image URL from raw HTML in guaranteed linear time.
#[must_use]
pub fn extract_first_image_url_from_html(html: &str, base_url: Option<&str>) -> Option<String> {
    if html.trim().is_empty() {
        return None;
    }
    let mut found = None;
    scan_html_img_srcs(html, |raw_src| {
        if let Some(resolved) = resolve_article_image_url(raw_src, base_url) {
            found = Some(resolved);
            return false;
        }
        true
    });
    found
}

/// Extracts all distinct resolved article image URLs from raw HTML in document order in linear time.
#[must_use]
pub fn extract_all_image_urls_from_html(html: &str, base_url: Option<&str>) -> Vec<String> {
    if html.trim().is_empty() {
        return Vec::new();
    }
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    scan_html_img_srcs(html, |raw_src| {
        if let Some(resolved) = resolve_article_image_url(raw_src, base_url)
            && seen.insert(resolved.clone())
        {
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
        assert_eq!(
            extract_youtube_channel_path_id(
                "https://example.org/channel/UCX6OQ3DkcsbYNE6H8uQQuVA",
                false
            ),
            None
        );
        assert_eq!(
            extract_youtube_channel_path_id(
                "https://www.youtube.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA/videos",
                true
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
        // Path-only channel extraction stops cleanly on non-ID characters and rejects over-long IDs.
        assert_eq!(
            extract_youtube_channel_path_id(
                "https://www.youtube.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA&feature=1",
                true
            )
            .as_deref(),
            Some("UCX6OQ3DkcsbYNE6H8uQQuVA")
        );
        assert_eq!(
            extract_youtube_channel_path_id(
                "https://www.youtube.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA_EXTRA",
                true
            ),
            None
        );
    }
}
