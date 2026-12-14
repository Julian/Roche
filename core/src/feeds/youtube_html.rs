use std::collections::HashSet;

use serde_json::Value;
use url::Url;

pub use crate::xml_util::decode_html_entities;
use crate::{
    classify::is_direct_feed_url,
    media_urls::{
        extract_youtube_channel_id, extract_youtube_playlist_id, extract_youtube_video_id,
        is_valid_youtube_channel_id, is_youtube_host, youtube_feed_url_for_channel_id,
    },
    url_guard::{parse_public_url, validate_public_url},
};

const MAX_HTML_TAG_BODY_SCAN_BYTES: usize = 8 * 1024;
const MAX_ISO_DURATION_DIGITS: usize = 12;
const MAX_JSON_SCAN_ATTEMPTS: usize = 32;
const MAX_JSON_STRING_WINDOW_BYTES: usize = 4 * 1024;
const MAX_JSON_OBJECT_WINDOW_BYTES: usize = 64 * 1024;
const FEED_LINK_MIME_TYPES: [&str; 6] = [
    "application/rss+xml",
    "application/atom+xml",
    "application/rdf+xml",
    "application/feed+json",
    "application/xml",
    "text/xml",
];
const COMMON_FEED_PATHS: [&str; 6] =
    ["/feed", "/rss.xml", "/atom.xml", "/feed.xml", "/index.xml", "/rss"];

/// Cleans a discovered `YouTube` channel title by stripping a trailing `" - YouTube"` suffix and
/// rejecting blank or generic placeholder labels (`"YouTube"`, `"YouTube Channel"`,
/// `"YouTube Playlist"`).
#[must_use]
pub fn clean_youtube_channel_title(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let stripped = trimmed.strip_suffix(" - YouTube").unwrap_or(trimmed).trim();
    if stripped.is_empty()
        || stripped.eq_ignore_ascii_case("YouTube")
        || stripped.eq_ignore_ascii_case("YouTube Channel")
        || stripped.eq_ignore_ascii_case("YouTube Playlist")
    {
        return None;
    }
    Some(stripped.to_owned())
}

/// Parses an ISO-8601 duration string (`PT1H2M3S`, `PT15M`, `PT45S`, `P1DT2H3M4S`,
/// case-insensitive) into whole seconds, returning `None` for zero, negative, malformed, or
/// overflowing inputs.
#[must_use]
pub fn parse_iso8601_duration_secs(raw: &str) -> Option<i64> {
    let trimmed = raw.trim();
    let bytes = trimmed.as_bytes();
    if bytes.len() < 3 || !bytes[0].eq_ignore_ascii_case(&b'P') {
        return None;
    }
    let mut pos = 1usize;
    let mut in_time = false;
    let mut total: i64 = 0;
    let mut saw_component = false;
    // Stage enforces strict ordering: 0=before D, 1=after D, 2=after H, 3=after M, 4=after S.
    let mut stage: u8 = 0;

    while pos < bytes.len() {
        if bytes[pos].eq_ignore_ascii_case(&b'T') {
            if in_time {
                return None;
            }
            in_time = true;
            pos += 1;
            continue;
        }
        let start = pos;
        while pos < bytes.len() && bytes[pos].is_ascii_digit() {
            pos += 1;
        }
        let digit_count = pos - start;
        if digit_count == 0 || digit_count > MAX_ISO_DURATION_DIGITS || pos >= bytes.len() {
            return None;
        }
        let val: i64 = trimmed[start..pos].parse().ok()?;
        let unit = bytes[pos].to_ascii_uppercase();
        pos += 1;
        let mult: i64 = match (in_time, unit) {
            (false, b'D') if stage < 1 => {
                stage = 1;
                86_400
            }
            (true, b'H') if stage < 2 => {
                stage = 2;
                3_600
            }
            (true, b'M') if stage < 3 => {
                stage = 3;
                60
            }
            (true, b'S') if stage < 4 => {
                stage = 4;
                1
            }
            _ => return None,
        };
        total = total.checked_add(val.checked_mul(mult)?)?;
        saw_component = true;
    }

    (saw_component && total > 0).then_some(total)
}

/// Extracts a video's duration in whole seconds from a `YouTube` watch page HTML document.
///
/// Checks in order:
/// 1. `<meta itemprop="duration" content="PT...">`
/// 2. `"lengthSeconds":"<digits>"`
/// 3. `"approxDurationMs":"<digits>"` (divided by 1,000)
#[must_use]
pub fn extract_youtube_video_duration_secs(raw_html: &str) -> Option<i64> {
    if raw_html.is_empty() {
        return None;
    }
    let mut meta_secs: Option<i64> = None;
    scan_html_tags(raw_html, |tag| {
        if tag.name.eq_ignore_ascii_case("meta")
            && tag.attr("itemprop").is_some_and(|v| v.eq_ignore_ascii_case("duration"))
            && let Some(content) = tag.attr("content")
            && let Some(secs) = parse_iso8601_duration_secs(&content)
        {
            meta_secs = Some(secs);
            return false;
        }
        true
    });
    if meta_secs.is_some() {
        return meta_secs;
    }

    if let Some(secs) = extract_json_digits_field(raw_html, "lengthSeconds")
        && secs > 0
    {
        return Some(secs);
    }
    if let Some(ms) = extract_json_digits_field(raw_html, "approxDurationMs") {
        let secs = ms / 1_000;
        if secs > 0 {
            return Some(secs);
        }
    }
    None
}

/// Formats a plain-text description (such as `YouTube` `<media:description>`) into clean HTML
/// paragraphs with `<br/>` line breaks and linkified public HTTP(S) URLs.
///
/// If the input already contains block-level HTML markup (e.g. `<p>`, `<div>`, `<br>`, `<ul>`),
/// returns `raw_text` unchanged. Callers **must** pass the returned HTML through an HTML sanitizer
/// (such as `HtmlSanitizer` or `sanitizeRocheHtml`) before rendering untrusted content.
#[must_use]
pub fn format_plain_description_to_html(raw_text: &str) -> String {
    let trimmed = raw_text.trim();
    if trimmed.is_empty() || contains_block_html_tag(trimmed) {
        return raw_text.to_owned();
    }
    let normalized = trimmed.replace("\r\n", "\n").replace('\r', "\n");
    let paragraphs = split_blank_line_paragraphs(&normalized);
    if paragraphs.is_empty() {
        return raw_text.to_owned();
    }

    let mut out = String::with_capacity(normalized.len() + paragraphs.len() * 16);
    for (p_idx, paragraph) in paragraphs.iter().enumerate() {
        if p_idx > 0 {
            out.push('\n');
        }
        out.push_str("<p>");
        for (l_idx, line) in paragraph.split('\n').enumerate() {
            if l_idx > 0 {
                out.push_str("<br/>");
            }
            push_escaped_and_linkified_line(&mut out, line);
        }
        out.push_str("</p>");
    }
    out
}

/// Extracts a `YouTube` channel ID (`UC...`) from a fetched `YouTube` watch or channel HTML page.
#[must_use]
pub fn extract_youtube_html_channel_id(raw_html: &str, page_url: &str) -> Option<String> {
    let parsed_page = Url::parse(page_url.trim()).ok();
    let is_video_page = parsed_page.as_ref().and_then(extract_youtube_video_id).is_some();

    let tags = collect_discovery_tags(raw_html, parsed_page.as_ref());

    if is_video_page {
        return tags
            .meta_itemprop_channel_id
            .or(tags.rss_alternate_channel_id)
            .or_else(|| extract_json_channel_id_field(raw_html, "channelId"))
            .or_else(|| extract_json_channel_id_field(raw_html, "externalChannelId"));
    }

    tags.rss_alternate_channel_id
        .or(tags.canonical_channel_id)
        .or(tags.meta_identifier_or_channel_id)
        .or(tags.og_url_channel_id)
        .or_else(|| extract_json_channel_id_field(raw_html, "externalId"))
        .or_else(|| extract_json_channel_id_field(raw_html, "browseId"))
}

/// Extracts a `YouTube` channel display title from a fetched watch or channel HTML page.
///
/// Returns `None` if no valid `UC...` channel ID can be verified on the page (e.g. consent wall).
#[must_use]
pub fn extract_youtube_html_channel_title(raw_html: &str, page_url: &str) -> Option<String> {
    extract_youtube_html_channel_id(raw_html, page_url)?;
    let parsed_page = Url::parse(page_url.trim()).ok()?;
    let is_video_page = extract_youtube_video_id(&parsed_page).is_some();
    let tags = collect_discovery_tags(raw_html, Some(&parsed_page));

    if is_video_page {
        return extract_json_object_title_field(raw_html, "videoDetails", "author")
            .or_else(|| extract_json_string_title_field(raw_html, "ownerChannelName"))
            .or(tags.author_link_name)
            .or(tags.any_link_name);
    }

    if is_youtube_channel_page_url(&parsed_page) {
        return extract_json_object_title_field(raw_html, "channelMetadataRenderer", "title")
            .or(tags.og_title)
            .or(tags.meta_itemprop_name)
            .or(tags.meta_name_title);
    }

    None
}

/// Extracts a `YouTube` channel avatar URL (`og:image`, HTTPS, public host) from a channel page.
#[must_use]
pub fn extract_youtube_html_channel_avatar(raw_html: &str, page_url: &str) -> Option<String> {
    let parsed_page = Url::parse(page_url.trim()).ok()?;
    if !is_youtube_channel_page_url(&parsed_page) {
        return None;
    }
    let tags = collect_discovery_tags(raw_html, Some(&parsed_page));
    tags.og_image_https
}

/// Builds common origin fallback RSS/Atom probe URLs (`/feed`, `/rss.xml`, `/atom.xml`, etc.) for
/// a validated public HTTP(S) page URL, rejecting private/loopback/tailnet/credentialed URLs.
#[must_use]
pub fn build_origin_fallback_feed_urls(base_url: &str) -> Vec<String> {
    let Ok(parsed) = parse_public_url(base_url.trim()) else {
        return Vec::new();
    };
    let Some(host) = parsed.host_str().filter(|h| !h.is_empty()) else {
        return Vec::new();
    };
    let host_lower = host.to_ascii_lowercase();
    let origin = parsed.port().map_or_else(
        || format!("{}://{host_lower}", parsed.scheme()),
        |port| format!("{}://{host_lower}:{port}", parsed.scheme()),
    );
    COMMON_FEED_PATHS.iter().map(|path| format!("{origin}{path}")).collect()
}

/// Extracts ordered, deduplicated public feed discovery candidate URLs from an HTML document.
///
/// Mirrors the Android & Web discovery order:
/// 1. `<link rel="alternate|feed" type="application/rss+xml|...">` (non-comment feeds first)
/// 2. Discovered `YouTube` channel RSS feed URL (if any)
/// 3. Direct feed `<a href="...">` links (non-`YouTube` pages)
/// 4. Comment alternate feeds (non-`YouTube` pages)
/// 5. Common origin fallback paths (`/feed`, `/rss.xml`, `/atom.xml`, etc., non-`YouTube` pages)
#[must_use]
pub fn extract_feed_candidates_from_html(raw_html: &str, base_url: &str) -> Vec<String> {
    let parsed_base = Url::parse(base_url.trim()).ok();
    let is_yt_base = parsed_base.as_ref().is_some_and(|u| is_youtube_host(u.host_str()));
    let tags = collect_discovery_tags(raw_html, parsed_base.as_ref());
    let youtube_feed = extract_youtube_html_channel_id(raw_html, base_url)
        .and_then(|cid| youtube_feed_url_for_channel_id(&cid).ok())
        .map(String::from);

    let mut raw_candidates = tags.primary_alternates;
    if let Some(yt) = youtube_feed {
        raw_candidates.push(yt);
    }
    if !is_yt_base {
        raw_candidates.extend(tags.anchor_feeds);
        raw_candidates.extend(tags.comment_alternates);
        raw_candidates.extend(build_origin_fallback_feed_urls(base_url));
    }

    let trimmed_base = base_url.trim();
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for candidate in raw_candidates {
        let trimmed = candidate.trim();
        if trimmed.is_empty()
            || trimmed.eq_ignore_ascii_case(trimmed_base)
            || parse_public_url(trimmed).is_err()
        {
            continue;
        }
        if seen.insert(trimmed.to_owned()) {
            out.push(trimmed.to_owned());
        }
    }
    out
}

fn is_youtube_channel_page_url(url: &Url) -> bool {
    is_youtube_host(url.host_str())
        && extract_youtube_video_id(url).is_none()
        && extract_youtube_playlist_id(url.as_str()).is_none()
}

fn extract_channel_id_from_path_url(raw: &str) -> Option<String> {
    let parsed = Url::parse(raw.trim()).ok()?;
    if !is_youtube_host(parsed.host_str()) {
        return None;
    }
    let mut segments = parsed.path_segments()?;
    let first = segments.next()?;
    if !first.eq_ignore_ascii_case("channel") {
        return None;
    }
    let second = segments.next()?.trim();
    is_valid_youtube_channel_id(second).then(|| second.to_owned())
}

fn extract_feed_channel_id_from_href(href: &str) -> Option<String> {
    let parsed = Url::parse(href.trim()).ok()?;
    if !is_youtube_host(parsed.host_str()) {
        return None;
    }
    let path = parsed.path();
    if !path.eq_ignore_ascii_case("/feeds/videos.xml") {
        return None;
    }
    parsed
        .query_pairs()
        .find(|(k, _)| k == "channel_id")
        .map(|(_, v)| v.trim().to_owned())
        .filter(|id| is_valid_youtube_channel_id(id))
}

fn resolve_html_url(raw: &str, base: Option<&Url>) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let resolved = match Url::parse(trimmed) {
        Ok(url) => url,
        Err(url::ParseError::RelativeUrlWithoutBase) => base?.join(trimmed).ok()?,
        Err(_) => return None,
    };
    Some(resolved.into())
}

#[derive(Default)]
struct DiscoveryTags {
    primary_alternates: Vec<String>,
    comment_alternates: Vec<String>,
    anchor_feeds: Vec<String>,
    rss_alternate_channel_id: Option<String>,
    canonical_channel_id: Option<String>,
    meta_itemprop_channel_id: Option<String>,
    meta_identifier_or_channel_id: Option<String>,
    og_url_channel_id: Option<String>,
    og_image_https: Option<String>,
    og_title: Option<String>,
    meta_itemprop_name: Option<String>,
    meta_name_title: Option<String>,
    author_link_name: Option<String>,
    any_link_name: Option<String>,
}

fn collect_discovery_tags(raw_html: &str, base_url: Option<&Url>) -> DiscoveryTags {
    let mut out = DiscoveryTags::default();
    let mut effective_base: Option<Url> = base_url.cloned();
    let mut saw_base_href = false;
    let mut author_scope_depth: usize = 0;

    scan_html_tags(raw_html, |tag| {
        if tag.is_closing {
            author_scope_depth = author_scope_depth.saturating_sub(1);
            return true;
        }
        let enters_author_scope =
            tag.attr("itemprop").is_some_and(|v| v.eq_ignore_ascii_case("author"));
        if !tag.is_void_or_self_closing {
            if author_scope_depth > 0 {
                author_scope_depth += 1;
            } else if enters_author_scope {
                author_scope_depth = 1;
            }
        }

        if tag.name.eq_ignore_ascii_case("base") {
            // HTML5 specifies only the first `<base href>` element sets the document base URL.
            if !saw_base_href && let Some(href) = tag.attr("href") {
                saw_base_href = true;
                if let Some(resolved) = resolve_html_url(&href, effective_base.as_ref())
                    && let Ok(parsed) = Url::parse(&resolved)
                    && validate_public_url(&parsed).is_ok()
                {
                    effective_base = Some(parsed);
                }
            }
        } else if tag.name.eq_ignore_ascii_case("link") {
            handle_link_tag(&tag, effective_base.as_ref(), author_scope_depth > 0, &mut out);
        } else if tag.name.eq_ignore_ascii_case("meta") {
            handle_meta_tag(&tag, effective_base.as_ref(), &mut out);
        } else if tag.name.eq_ignore_ascii_case("a")
            && let Some(href) = tag.attr("href")
            && let Some(resolved) = resolve_html_url(&href, effective_base.as_ref())
            && is_direct_feed_url(&resolved)
        {
            out.anchor_feeds.push(resolved);
        }
        true
    });

    out
}

fn handle_link_tag(
    tag: &ScannedTag<'_>,
    base: Option<&Url>,
    inside_author: bool,
    out: &mut DiscoveryTags,
) {
    if tag.attr("itemprop").is_some_and(|v| v.eq_ignore_ascii_case("name"))
        && let Some(content) = tag.attr("content")
        && let Some(clean) = clean_youtube_channel_title(&content)
    {
        if inside_author && out.author_link_name.is_none() {
            out.author_link_name = Some(clean.clone());
        }
        if out.any_link_name.is_none() {
            out.any_link_name = Some(clean);
        }
    }

    let Some(raw_href) = tag.attr("href") else {
        return;
    };
    let Some(resolved) = resolve_html_url(&raw_href, base) else {
        return;
    };
    let rel_raw = tag.attr("rel").unwrap_or_default();
    let rel_lower = rel_raw.to_ascii_lowercase();
    let mut has_alternate = false;
    let mut has_feed = false;
    let mut has_canonical = false;
    for tok in rel_lower.split_whitespace() {
        match tok {
            "alternate" => has_alternate = true,
            "feed" => has_feed = true,
            "canonical" => has_canonical = true,
            _ => {}
        }
    }

    if has_canonical && out.canonical_channel_id.is_none() {
        out.canonical_channel_id = extract_channel_id_from_path_url(&resolved);
    }

    let raw_type = tag.attr("type").unwrap_or_default();
    let mime = raw_type.split(';').next().unwrap_or("").trim().to_ascii_lowercase();

    if has_alternate
        && out.rss_alternate_channel_id.is_none()
        && matches!(mime.as_str(), "application/rss+xml" | "application/atom+xml")
    {
        out.rss_alternate_channel_id = extract_feed_channel_id_from_href(&resolved);
    }

    if (has_alternate || has_feed) && FEED_LINK_MIME_TYPES.contains(&mime.as_str()) {
        let title_lower = tag.attr("title").unwrap_or_default().to_ascii_lowercase();
        let is_comments = resolved.to_ascii_lowercase().contains("comments/feed")
            || title_lower.contains("comments");
        if is_comments {
            out.comment_alternates.push(resolved);
        } else {
            out.primary_alternates.push(resolved);
        }
    }
}

fn handle_meta_tag(tag: &ScannedTag<'_>, base: Option<&Url>, out: &mut DiscoveryTags) {
    let Some(content) = tag.attr("content") else {
        return;
    };
    let trimmed = content.trim();
    if trimmed.is_empty() {
        return;
    }

    if let Some(itemprop) = tag.attr("itemprop") {
        if itemprop.eq_ignore_ascii_case("channelId") {
            if is_valid_youtube_channel_id(trimmed) {
                if out.meta_itemprop_channel_id.is_none() {
                    out.meta_itemprop_channel_id = Some(trimmed.to_owned());
                }
                if out.meta_identifier_or_channel_id.is_none() {
                    out.meta_identifier_or_channel_id = Some(trimmed.to_owned());
                }
            }
        } else if itemprop.eq_ignore_ascii_case("identifier") {
            if out.meta_identifier_or_channel_id.is_none() && is_valid_youtube_channel_id(trimmed) {
                out.meta_identifier_or_channel_id = Some(trimmed.to_owned());
            }
        } else if itemprop.eq_ignore_ascii_case("name")
            && out.meta_itemprop_name.is_none()
            && let Some(clean) = clean_youtube_channel_title(trimmed)
        {
            out.meta_itemprop_name = Some(clean);
        }
    }

    if let Some(prop) = tag.attr("property") {
        if prop.eq_ignore_ascii_case("og:url") && out.og_url_channel_id.is_none() {
            let resolved = resolve_html_url(trimmed, base);
            let candidate = resolved.as_deref().unwrap_or(trimmed);
            out.og_url_channel_id = extract_channel_id_from_path_url(candidate).or_else(|| {
                extract_youtube_channel_id(candidate).filter(|_| candidate.contains("/channel/"))
            });
        } else if prop.eq_ignore_ascii_case("og:image") && out.og_image_https.is_none() {
            if let Some(resolved) = resolve_html_url(trimmed, base)
                && let Ok(parsed) = parse_public_url(&resolved)
                && parsed.scheme() == "https"
            {
                out.og_image_https = Some(parsed.into());
            }
        } else if prop.eq_ignore_ascii_case("og:title")
            && out.og_title.is_none()
            && let Some(clean) = clean_youtube_channel_title(trimmed)
        {
            out.og_title = Some(clean);
        }
    }

    if let Some(name) = tag.attr("name")
        && name.eq_ignore_ascii_case("title")
        && out.meta_name_title.is_none()
        && let Some(clean) = clean_youtube_channel_title(trimmed)
    {
        out.meta_name_title = Some(clean);
    }
}

struct ScannedTag<'a> {
    name: &'a str,
    body: &'a str,
    is_closing: bool,
    is_void_or_self_closing: bool,
}

impl ScannedTag<'_> {
    fn attr(&self, target: &str) -> Option<String> {
        let bytes = self.body.as_bytes();
        let len = bytes.len();
        let mut i = 0;
        while i < len {
            while i < len && (bytes[i].is_ascii_whitespace() || bytes[i] == b'/') {
                i += 1;
            }
            if i >= len {
                break;
            }
            let name_start = i;
            while i < len && !bytes[i].is_ascii_whitespace() && !matches!(bytes[i], b'=' | b'/') {
                i += 1;
            }
            let attr_name = &self.body[name_start..i];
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
            let raw_val = if bytes[i] == b'"' || bytes[i] == b'\'' {
                let quote = bytes[i];
                i += 1;
                let val_start = i;
                while i < len && bytes[i] != quote {
                    i += 1;
                }
                let val = &self.body[val_start..i];
                if i < len && bytes[i] == quote {
                    i += 1;
                }
                val
            } else {
                let val_start = i;
                while i < len && !bytes[i].is_ascii_whitespace() {
                    i += 1;
                }
                &self.body[val_start..i]
            };
            if attr_name.eq_ignore_ascii_case(target) {
                return Some(decode_html_entities(raw_val));
            }
        }
        None
    }
}

const fn is_void_tag_name(name: &str) -> bool {
    name.eq_ignore_ascii_case("area")
        || name.eq_ignore_ascii_case("base")
        || name.eq_ignore_ascii_case("br")
        || name.eq_ignore_ascii_case("col")
        || name.eq_ignore_ascii_case("embed")
        || name.eq_ignore_ascii_case("hr")
        || name.eq_ignore_ascii_case("img")
        || name.eq_ignore_ascii_case("input")
        || name.eq_ignore_ascii_case("link")
        || name.eq_ignore_ascii_case("meta")
        || name.eq_ignore_ascii_case("param")
        || name.eq_ignore_ascii_case("source")
        || name.eq_ignore_ascii_case("track")
        || name.eq_ignore_ascii_case("wbr")
}

/// Scans to the closing `>` of an HTML tag body, entering quote mode only when `"` or `'` opens a
/// quoted attribute value (immediately after `=` + optional ASCII whitespace) so apostrophes in
/// unquoted attributes (e.g. `data-x=don't`) do not swallow subsequent tags.
const fn find_html_tag_close(bytes: &[u8], body_start: usize, scan_limit: usize) -> usize {
    let mut i = body_start;
    let mut quote: Option<u8> = None;
    let mut expecting_attr_val = false;
    while i < scan_limit {
        let b = bytes[i];
        if let Some(q) = quote {
            if b == q {
                quote = None;
            }
        } else if expecting_attr_val && (b == b'"' || b == b'\'') {
            quote = Some(b);
            expecting_attr_val = false;
        } else if b == b'>' {
            break;
        } else if b == b'=' {
            expecting_attr_val = true;
        } else if !b.is_ascii_whitespace() {
            expecting_attr_val = false;
        }
        i += 1;
    }
    i
}

/// Advances past an HTML comment starting at `<!--`, handling HTML5 abbreviated empty comments
/// (`<!-->` and `<!--->`) as well as standard `<!-- ... -->`.
fn skip_html_comment(bytes: &[u8], lt: usize) -> usize {
    let after_open = lt + 4;
    if bytes.get(after_open) == Some(&b'>') {
        return after_open + 1;
    }
    if bytes.get(after_open..after_open + 2) == Some(b"->") {
        return after_open + 2;
    }
    find_subslice(bytes, after_open, b"-->").map_or(bytes.len(), |end| end + 3)
}

/// Scans HTML tags in linear time while skipping `<!-- ... -->` comments and `<script>` / `<style>`
/// raw-text bodies so JavaScript strings never spoof HTML metadata tags.
fn scan_html_tags<'a>(html: &'a str, mut on_tag: impl FnMut(ScannedTag<'a>) -> bool) {
    let bytes = html.as_bytes();
    let len = bytes.len();
    let mut pos = 0usize;

    while pos < len {
        let Some(rel_lt) = memchr::memchr(b'<', &bytes[pos..]) else {
            break;
        };
        let lt = pos + rel_lt;
        let rest = &bytes[lt..];

        if rest.starts_with(b"<!--") {
            pos = skip_html_comment(bytes, lt);
            continue;
        }
        if rest.get(1).is_some_and(|&b| b == b'!' || b == b'?') {
            pos = memchr::memchr(b'>', &bytes[lt + 2..]).map_or(len, |rel| lt + 2 + rel + 1);
            continue;
        }

        let is_closing = rest.get(1) == Some(&b'/');
        let name_start = if is_closing { lt + 2 } else { lt + 1 };
        let mut name_end = name_start;
        while name_end < len
            && (bytes[name_end].is_ascii_alphanumeric()
                || matches!(bytes[name_end], b'-' | b'_' | b':'))
        {
            name_end += 1;
        }
        if name_end == name_start {
            pos = lt + 1;
            continue;
        }
        let tag_name = &html[name_start..name_end];
        let body_start = name_end;
        let scan_limit = body_start.saturating_add(MAX_HTML_TAG_BODY_SCAN_BYTES).min(len);
        let i = find_html_tag_close(bytes, body_start, scan_limit);
        if i >= len || bytes[i] != b'>' {
            pos = (i + 1).min(len);
            continue;
        }

        let raw_body = &html[body_start..i];
        let trimmed_body = raw_body.trim_end();
        let self_closing = trimmed_body.ends_with('/');
        let effective_body = trimmed_body.strip_suffix('/').unwrap_or(raw_body);
        let tag = ScannedTag {
            name: tag_name,
            body: effective_body,
            is_closing,
            is_void_or_self_closing: self_closing || is_void_tag_name(tag_name),
        };
        if !on_tag(tag) {
            return;
        }

        pos = i + 1;
        if !is_closing && !self_closing {
            if tag_name.eq_ignore_ascii_case("script") {
                pos = find_closing_raw_tag(html, pos, "script").unwrap_or(len);
            } else if tag_name.eq_ignore_ascii_case("style") {
                pos = find_closing_raw_tag(html, pos, "style").unwrap_or(len);
            }
        }
    }
}

fn find_subslice(haystack: &[u8], start: usize, needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || start >= haystack.len() {
        return None;
    }
    let first = needle[0];
    let mut pos = start;
    while pos < haystack.len() {
        let rel = memchr::memchr(first, &haystack[pos..])?;
        let idx = pos + rel;
        if haystack[idx..].starts_with(needle) {
            return Some(idx);
        }
        pos = idx + 1;
    }
    None
}

fn find_closing_raw_tag(html: &str, start: usize, tag_name: &str) -> Option<usize> {
    let bytes = html.as_bytes();
    let tag_bytes = tag_name.as_bytes();
    let mut pos = start;
    while pos < bytes.len() {
        let rel = memchr::memchr(b'<', &bytes[pos..])?;
        let lt = pos + rel;
        let after_slash = lt + 2;
        if bytes.get(lt + 1) == Some(&b'/')
            && bytes
                .get(after_slash..after_slash + tag_bytes.len())
                .is_some_and(|s| s.eq_ignore_ascii_case(tag_bytes))
            && bytes
                .get(after_slash + tag_bytes.len())
                .is_some_and(|&b| b == b'>' || b.is_ascii_whitespace())
        {
            let gt_rel = memchr::memchr(b'>', &bytes[after_slash + tag_bytes.len()..])?;
            return Some(after_slash + tag_bytes.len() + gt_rel + 1);
        }
        pos = lt + 1;
    }
    None
}

/// Scans a bounded JSON string literal starting at `"` within `max_bytes`, returning
/// `(Some(raw_literal_slice), next_offset)` when closed or `(None, scanned_end)` when unclosed.
fn scan_bounded_json_string(source: &str, max_bytes: usize) -> (Option<&str>, usize) {
    let bytes = source.as_bytes();
    if bytes.first() != Some(&b'"') {
        return (None, 0);
    }
    let limit = bytes.len().min(max_bytes);
    let mut escaped = false;
    for (idx, &b) in bytes.iter().enumerate().take(limit).skip(1) {
        if escaped {
            escaped = false;
        } else if b == b'\\' {
            escaped = true;
        } else if b == b'"' {
            return (Some(&source[..=idx]), idx + 1);
        }
    }
    (None, source.floor_char_boundary(limit))
}

/// Scans a bounded JSON object `{...}` within `max_bytes`, returning
/// `(Some(raw_object_slice), next_offset)` when balanced or `(None, scanned_end)` when unclosed.
fn scan_bounded_json_object(source: &str, max_bytes: usize) -> (Option<&str>, usize) {
    let bytes = source.as_bytes();
    if bytes.first() != Some(&b'{') {
        return (None, 0);
    }
    let limit = bytes.len().min(max_bytes);
    let mut depth = 0usize;
    let mut in_string = false;
    let mut escaped = false;
    for (idx, &b) in bytes.iter().enumerate().take(limit) {
        if in_string {
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                in_string = false;
            }
        } else {
            match b {
                b'"' => in_string = true,
                b'{' => depth += 1,
                b'}' => {
                    depth = depth.saturating_sub(1);
                    if depth == 0 {
                        return (Some(&source[..=idx]), idx + 1);
                    }
                }
                _ => {}
            }
        }
    }
    (None, source.floor_char_boundary(limit))
}

fn extract_json_digits_field(haystack: &str, key: &str) -> Option<i64> {
    let needle = format!("\"{key}\"");
    let mut cursor = 0usize;
    let mut attempts = 0usize;
    while attempts < MAX_JSON_SCAN_ATTEMPTS
        && let Some(rel) = haystack[cursor..].find(&needle)
    {
        attempts += 1;
        let after_key = cursor + rel + needle.len();
        let rest = haystack[after_key..].trim_start();
        if let Some(after_colon) = rest.strip_prefix(':') {
            let val = after_colon.trim_start();
            if let Some(after_quote) = val.strip_prefix('"') {
                let digit_len = after_quote.bytes().take_while(u8::is_ascii_digit).count();
                if digit_len > 0
                    && after_quote.as_bytes().get(digit_len) == Some(&b'"')
                    && let Ok(parsed) = after_quote[..digit_len].parse::<i64>()
                {
                    return Some(parsed);
                }
            }
        }
        cursor = after_key;
    }
    None
}

fn extract_json_channel_id_field(haystack: &str, key: &str) -> Option<String> {
    let needle = format!("\"{key}\"");
    let mut cursor = 0usize;
    let mut attempts = 0usize;
    while attempts < MAX_JSON_SCAN_ATTEMPTS
        && let Some(rel) = haystack[cursor..].find(&needle)
    {
        attempts += 1;
        let after_key = cursor + rel + needle.len();
        let rest = haystack[after_key..].trim_start();
        if let Some(after_colon) = rest.strip_prefix(':') {
            let val = after_colon.trim_start();
            if let Some(after_quote) = val.strip_prefix('"')
                && after_quote.len() >= 25
                && after_quote.as_bytes()[24] == b'"'
            {
                let candidate = &after_quote[..24];
                if is_valid_youtube_channel_id(candidate) {
                    return Some(candidate.to_owned());
                }
            }
        }
        cursor = after_key;
    }
    None
}

fn extract_json_string_title_field(haystack: &str, key: &str) -> Option<String> {
    let needle = format!("\"{key}\"");
    let mut cursor = 0usize;
    let mut attempts = 0usize;
    while attempts < MAX_JSON_SCAN_ATTEMPTS
        && cursor < haystack.len()
        && let Some(rel) = haystack[cursor..].find(&needle)
    {
        attempts += 1;
        let after_key = cursor + rel + needle.len();
        let rest = haystack[after_key..].trim_start();
        if let Some(after_colon) = rest.strip_prefix(':') {
            let val_start = after_colon.trim_start();
            if val_start.starts_with('"') {
                let val_offset = haystack.len() - val_start.len();
                let (maybe_lit, consumed) =
                    scan_bounded_json_string(val_start, MAX_JSON_STRING_WINDOW_BYTES);
                if let Some(lit) = maybe_lit
                    && let Ok(decoded) = serde_json::from_str::<String>(lit)
                    && let Some(clean) = clean_youtube_channel_title(&decoded)
                {
                    return Some(clean);
                }
                cursor = (val_offset + consumed).max(after_key);
                continue;
            }
        }
        cursor = after_key;
    }
    None
}

fn extract_json_object_title_field(
    haystack: &str,
    object_key: &str,
    field_key: &str,
) -> Option<String> {
    let needle = format!("\"{object_key}\"");
    let mut cursor = 0usize;
    let mut attempts = 0usize;
    while attempts < MAX_JSON_SCAN_ATTEMPTS
        && cursor < haystack.len()
        && let Some(rel) = haystack[cursor..].find(&needle)
    {
        attempts += 1;
        let after_key = cursor + rel + needle.len();
        let rest = haystack[after_key..].trim_start();
        if let Some(after_colon) = rest.strip_prefix(':') {
            let val_start = after_colon.trim_start();
            if val_start.starts_with('{') {
                let val_offset = haystack.len() - val_start.len();
                let (maybe_obj, consumed) =
                    scan_bounded_json_object(val_start, MAX_JSON_OBJECT_WINDOW_BYTES);
                if let Some(obj_slice) = maybe_obj
                    && let Ok(Value::Object(map)) = serde_json::from_str::<Value>(obj_slice)
                    && let Some(raw_val) = map.get(field_key).and_then(Value::as_str)
                    && let Some(clean) = clean_youtube_channel_title(raw_val)
                {
                    return Some(clean);
                }
                cursor = (val_offset + consumed).max(after_key);
                continue;
            }
        }
        cursor = after_key;
    }
    None
}

fn contains_block_html_tag(text: &str) -> bool {
    const BLOCK_TAGS: [&str; 15] = [
        "p",
        "div",
        "br",
        "ul",
        "ol",
        "li",
        "h1",
        "h2",
        "h3",
        "h4",
        "h5",
        "h6",
        "blockquote",
        "pre",
        "table",
    ];
    let bytes = text.as_bytes();
    let mut pos = 0usize;
    while let Some(rel) = memchr::memchr(b'<', &bytes[pos..]) {
        let lt = pos + rel;
        let mut i = lt + 1;
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i < bytes.len() && bytes[i] == b'/' {
            i += 1;
            while i < bytes.len() && bytes[i].is_ascii_whitespace() {
                i += 1;
            }
        }
        let name_start = i;
        while i < bytes.len() && bytes[i].is_ascii_alphanumeric() {
            i += 1;
        }
        let name = &text[name_start..i];
        let next_is_boundary = i < bytes.len()
            && (bytes[i].is_ascii_whitespace() || bytes[i] == b'>' || bytes[i] == b'/');
        if !name.is_empty()
            && next_is_boundary
            && BLOCK_TAGS.iter().any(|&t| name.eq_ignore_ascii_case(t))
            && memchr::memchr(b'>', &bytes[i..bytes.len().min(i + MAX_HTML_TAG_BODY_SCAN_BYTES)])
                .is_some()
        {
            return true;
        }
        pos = lt + 1;
    }
    false
}

fn split_blank_line_paragraphs(normalized: &str) -> Vec<String> {
    let mut paragraphs = Vec::new();
    let mut current_lines: Vec<&str> = Vec::new();
    for line in normalized.split('\n') {
        if line.trim_matches([' ', '\t']).is_empty() {
            if !current_lines.is_empty() {
                let joined = current_lines.join("\n");
                let trimmed = joined.trim();
                if !trimmed.is_empty() {
                    paragraphs.push(trimmed.to_owned());
                }
                current_lines.clear();
            }
        } else {
            current_lines.push(line);
        }
    }
    if !current_lines.is_empty() {
        let joined = current_lines.join("\n");
        let trimmed = joined.trim();
        if !trimmed.is_empty() {
            paragraphs.push(trimmed.to_owned());
        }
    }
    paragraphs
}

fn push_escaped_html_text(out: &mut String, text: &str) {
    for ch in text.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(ch),
        }
    }
}

const fn is_trailing_url_punct(ch: char) -> bool {
    matches!(ch, '.' | ',' | ';' | ':' | '!' | '?' | ')' | ']')
}

fn find_next_http_url_offset(slice: &str) -> Option<usize> {
    let bytes = slice.as_bytes();
    let mut pos = 0usize;
    while let Some(rel) = memchr::memchr(b'h', &bytes[pos..]) {
        let idx = pos + rel;
        let tail = &bytes[idx..];
        if tail.starts_with(b"http://") || tail.starts_with(b"https://") {
            return Some(idx);
        }
        pos = idx + 1;
    }
    None
}

fn push_escaped_and_linkified_line(out: &mut String, line: &str) {
    let mut cursor = 0usize;
    while cursor < line.len() {
        let rest = &line[cursor..];
        let Some(rel_start) = find_next_http_url_offset(rest) else {
            push_escaped_html_text(out, rest);
            break;
        };
        if rel_start > 0 {
            push_escaped_html_text(out, &rest[..rel_start]);
        }
        let url_start = cursor + rel_start;
        let url_slice = &line[url_start..];
        let raw_len = url_slice
            .find(|ch: char| ch.is_whitespace() || matches!(ch, '<' | '>' | '"'))
            .unwrap_or(url_slice.len());
        let raw_url = &url_slice[..raw_len];
        let clean_url = raw_url.trim_end_matches(is_trailing_url_punct);
        let suffix = &raw_url[clean_url.len()..];

        if !clean_url.is_empty() && parse_public_url(clean_url).is_ok() {
            out.push_str("<a href=\"");
            push_escaped_html_text(out, clean_url);
            out.push_str("\">");
            push_escaped_html_text(out, clean_url);
            out.push_str("</a>");
        } else {
            push_escaped_html_text(out, clean_url);
        }
        if !suffix.is_empty() {
            push_escaped_html_text(out, suffix);
        }
        cursor = url_start + raw_len;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_decode_html_entities_basic_and_numeric() {
        assert_eq!(decode_html_entities("Writing &amp; Thinking"), "Writing & Thinking");
        assert_eq!(
            decode_html_entities("It&#x27;s &quot;OK&quot; &mdash; &#38;"),
            "It's \"OK\" \u{2014} &"
        );
        assert_eq!(decode_html_entities("Unknown &notreal; stays"), "Unknown &notreal; stays");
        assert_eq!(
            decode_html_entities("No &#0; or &#x0; or &#+65;"),
            "No &#0; or &#x0; or &#+65;"
        );
    }

    #[test]
    fn test_parse_iso8601_duration_secs() {
        assert_eq!(parse_iso8601_duration_secs("PT1H2M3S"), Some(3_723));
        assert_eq!(parse_iso8601_duration_secs("pt15m"), Some(900));
        assert_eq!(parse_iso8601_duration_secs("PT45S"), Some(45));
        assert_eq!(parse_iso8601_duration_secs("P1DT1M"), Some(86_460));
        assert_eq!(parse_iso8601_duration_secs("P1D"), Some(86_400));
        assert_eq!(parse_iso8601_duration_secs("PT0S"), None);
        assert_eq!(parse_iso8601_duration_secs("PT"), None);
        assert_eq!(parse_iso8601_duration_secs("P"), None);
        assert_eq!(parse_iso8601_duration_secs("PT1S2M"), None);
    }

    #[test]
    fn test_format_plain_description_to_html_paragraphs_and_links() {
        let input =
            "First line\nSecond line https://example.com/a.\n\nThird line http://127.0.0.1/bad";
        let html = format_plain_description_to_html(input);
        assert_eq!(
            html,
            "<p>First line<br/>Second line <a href=\"https://example.com/a\">https://example.com/a</a>.</p>\n<p>Third line http://127.0.0.1/bad</p>"
        );

        let existing = "<p>Already <b>HTML</b></p>";
        assert_eq!(format_plain_description_to_html(existing), existing);
        // Unclosed `<p` without `>` is plain text, not HTML.
        assert_eq!(
            format_plain_description_to_html("compare a <p and b"),
            "<p>compare a &lt;p and b</p>"
        );
    }

    #[test]
    fn test_extract_youtube_html_channel_metadata_and_avatar() {
        let html = r#"<!DOCTYPE html><html><head>
            <link rel="canonical" href="https://www.youtube.com/channel/UCX6OQ3DkcsbYNE6H8uQQuVA">
            <meta property="og:title" content="MrBeast - YouTube">
            <meta property="og:image" content="https://yt3.googleusercontent.com/avatar=s900">
        </head><body>
            <script>var ytInitialData = {"metadata":{"channelMetadataRenderer":{"title":"3Blue1Brown"}}};</script>
        </body></html>"#;
        let url = "https://www.youtube.com/@3blue1brown";
        assert_eq!(
            extract_youtube_html_channel_id(html, url).as_deref(),
            Some("UCX6OQ3DkcsbYNE6H8uQQuVA")
        );
        assert_eq!(extract_youtube_html_channel_title(html, url).as_deref(), Some("3Blue1Brown"));
        assert_eq!(
            extract_youtube_html_channel_avatar(html, url).as_deref(),
            Some("https://yt3.googleusercontent.com/avatar=s900")
        );
    }

    #[test]
    fn test_extract_youtube_video_duration_and_html_scanner_edge_cases() {
        // Self-closing tag with unquoted attr must not include trailing `/` in content.
        assert_eq!(
            extract_youtube_video_duration_secs("<meta itemprop=duration content=PT15M/>"),
            Some(900)
        );
        // Apostrophe inside unquoted attr and HTML5 empty comments `<!-->` / `<!--->` must not
        // swallow following `<meta>` tags.
        let tricky =
            "<!--><!---><div data-x=don't></div><meta itemprop=\"duration\" content=\"PT2M5S\">";
        assert_eq!(extract_youtube_video_duration_secs(tricky), Some(125));

        let watch_html = r#"<!DOCTYPE html><html><head>
            <meta itemprop="channelId" content="UCYO_jab_esuFRV4b17AJtAw">
            <meta itemprop="duration" content="PT16M42S">
        </head><body>
            <span itemprop="author"><link itemprop="name" content="3Blue1Brown"></span>
        </body></html>"#;
        let watch_url = "https://www.youtube.com/watch?v=aircAruvnKk";
        assert_eq!(extract_youtube_video_duration_secs(watch_html), Some(1_002));
        assert_eq!(
            extract_youtube_html_channel_id(watch_html, watch_url).as_deref(),
            Some("UCYO_jab_esuFRV4b17AJtAw")
        );
        assert_eq!(
            extract_youtube_html_channel_title(watch_html, watch_url).as_deref(),
            Some("3Blue1Brown")
        );
    }

    #[test]
    fn test_build_origin_fallback_feed_urls_enforces_ssrf_and_first_base_href() {
        assert_eq!(
            build_origin_fallback_feed_urls("http://127.0.0.1:8080/page"),
            Vec::<String>::new()
        );
        assert_eq!(
            build_origin_fallback_feed_urls("https://user:pass@169.254.169.254/"),
            Vec::<String>::new()
        );
        assert_eq!(
            build_origin_fallback_feed_urls("https://nas.tail123.ts.net/blog"),
            Vec::<String>::new()
        );
        assert_eq!(
            build_origin_fallback_feed_urls("https://blog.example.com/posts/1")
                .first()
                .map(String::as_str),
            Some("https://blog.example.com/feed")
        );

        // Per HTML5 only the first `<base href>` sets document base.
        let html = r#"<html><head>
            <base href="https://first.example.com/">
            <base href="https://second.example.com/">
            <link rel="alternate" type="application/atom+xml" href="feed.xml">
        </head></html>"#;
        let candidates = extract_feed_candidates_from_html(html, "https://origin.example.com/");
        assert_eq!(
            candidates.first().map(String::as_str),
            Some("https://first.example.com/feed.xml")
        );
    }

    #[test]
    fn test_adversarial_linear_time_linkifier_and_json_scanners() {
        // 1. Linkifier with 10,000 URLs runs in linear time.
        let many_urls = "https://a.co ".repeat(10_000);
        let linked = format_plain_description_to_html(&many_urls);
        assert!(linked.starts_with("<p><a href=\"https://a.co\">"));

        // 2. Repeated unclosed JSON objects for videoDetails / channelMetadataRenderer.
        let nested_objs = "{\"videoDetails\":{".repeat(5_000);
        assert_eq!(extract_json_object_title_field(&nested_objs, "videoDetails", "author"), None);

        // 3. Unclosed escaped-quote JSON string and repeated generic titles.
        let unclosed_escaped =
            format!("\"ownerChannelName\":\"{}", "\\\"ownerChannelName\\\":\\\"".repeat(2_000));
        assert_eq!(extract_json_string_title_field(&unclosed_escaped, "ownerChannelName"), None);
        let repeated_generic = "\"ownerChannelName\":\"YouTube\",".repeat(2_000);
        assert_eq!(extract_json_string_title_field(&repeated_generic, "ownerChannelName"), None);
    }

    #[test]
    fn test_extract_feed_candidates_from_html_priorities() {
        let html = r#"<!DOCTYPE html><html><head>
            <link rel="alternate" type="application/rss+xml" title="Comments Feed" href="/comments/feed/">
            <link rel="alternate" type="application/atom+xml" title="Main Feed" href="/atom.xml">
        </head><body>
            <a href="/blog/rss.xml">RSS</a>
        </body></html>"#;
        let candidates = extract_feed_candidates_from_html(html, "https://blog.example.com/posts/");
        assert_eq!(
            candidates.first().map(String::as_str),
            Some("https://blog.example.com/atom.xml")
        );
        assert!(candidates.contains(&"https://blog.example.com/blog/rss.xml".to_owned()));
        assert!(candidates.contains(&"https://blog.example.com/comments/feed/".to_owned()));
        let main_idx = candidates.iter().position(|u| u.ends_with("/atom.xml"));
        let comments_idx = candidates.iter().position(|u| u.ends_with("/comments/feed/"));
        assert!(main_idx < comments_idx);
    }
}
