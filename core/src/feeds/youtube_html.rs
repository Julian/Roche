use serde_json::{Map, Value};
use url::Url;

use super::html_discovery::{DiscoveryTags, collect_discovery_tags};
use crate::{
    html::{
        dom::{DomElement, DomNode, parse_html_document, walk_elements},
        policy::META_CLEAN_CONTENT_TAGS,
    },
    media_urls::{
        extract_youtube_channel_id, extract_youtube_playlist_id, extract_youtube_video_id,
        is_valid_youtube_channel_id, is_youtube_host, resolve_and_validate_thumbnail_url,
        youtube_feed_url_for_channel_id, youtube_thumbnail_url,
    },
};

const MAX_ISO_DURATION_DIGITS: usize = 12;
pub(super) const MAX_JSON_SCAN_ATTEMPTS: usize = 32;
const MAX_JSON_STRING_WINDOW_BYTES: usize = 4 * 1024;
const MAX_JSON_OBJECT_WINDOW_BYTES: usize = 64 * 1024;

/// Lightweight metadata extracted from a `YouTube` watch page HTML document without external tools.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct YouTubeWatchMetadata {
    pub title: Option<String>,
    pub author: Option<String>,
    pub description: Option<String>,
    pub thumbnail_url: Option<String>,
    pub duration_secs: Option<i64>,
}

/// Cleans a discovered `YouTube` channel title by stripping a trailing `" - YouTube"` suffix and
/// rejecting blank or generic placeholder labels (`"YouTube"`, `"YouTube Channel"`,
/// `"YouTube Playlist"`).
#[must_use]
pub(super) fn clean_youtube_channel_title(raw: &str) -> Option<String> {
    let normalized = crate::math::normalize_plain_text(raw);
    let stripped = normalized.strip_suffix(" - YouTube").unwrap_or(&normalized).trim();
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
fn parse_iso8601_duration_secs(raw: &str) -> Option<i64> {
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
/// 2. `"lengthSeconds":"<digits>"` (or numeric)
/// 3. `"approxDurationMs":"<digits>"` (divided by 1,000)
#[must_use]
pub fn extract_youtube_video_duration_secs(raw_html: &str) -> Option<i64> {
    if raw_html.is_empty() {
        return None;
    }
    let doc = parse_html_document(raw_html);
    let mut meta_secs: Option<i64> = None;
    walk_elements(&doc.nodes, &META_CLEAN_CONTENT_TAGS, &mut |el| {
        if el.tag == "meta"
            && el.attr("itemprop").is_some_and(|v| v.trim().eq_ignore_ascii_case("duration"))
            && let Some(content) = el.attr("content")
            && let Some(secs) = parse_meta_duration_secs(content)
        {
            meta_secs = Some(secs);
            return false;
        }
        true
    });
    if meta_secs.is_some() {
        return meta_secs;
    }

    extract_json_duration_fallbacks(raw_html, None)
}

/// Extracts lightweight metadata (title, channel/author, description, thumbnail, duration) from a
/// `YouTube` watch page HTML response without external tools.
#[must_use]
pub fn parse_youtube_watch_metadata(raw_html: &str, base_url: &Url) -> YouTubeWatchMetadata {
    let head = scan_watch_head_tags(raw_html, base_url);
    let video_details = extract_first_json_object_for_key(raw_html, "videoDetails");

    let json_title = video_details.as_ref().and_then(|obj| non_empty_json_str(obj, "title"));
    let json_author =
        video_details.as_ref().and_then(|obj| non_empty_json_str(obj, "author")).or_else(|| {
            extract_json_string_for_key_matching(raw_html, "ownerChannelName", |s| {
                non_empty_trimmed(&s)
            })
        });
    let json_desc =
        video_details.as_ref().and_then(|obj| non_empty_json_str(obj, "shortDescription"));

    let duration_secs = head
        .meta_duration
        .or_else(|| extract_json_duration_fallbacks(raw_html, video_details.as_ref()));

    let title = json_title
        .or(head.og_title)
        .or(head.name_title)
        .or(head.html_title)
        .map(|t| crate::math::normalize_title_text(&t))
        .filter(|t| !t.is_empty());
    let author = json_author
        .or(head.author_link_name)
        .or(head.any_link_name)
        .or(head.meta_author)
        .map(|a| crate::math::normalize_plain_text(&a))
        .filter(|a| !a.is_empty());
    let description = json_desc.or(head.meta_desc);
    let thumbnail_url = head.og_image.or_else(|| youtube_thumbnail_url(base_url));

    YouTubeWatchMetadata { title, author, description, thumbnail_url, duration_secs }
}

/// Extracts a `YouTube` channel display title from a fetched watch or channel HTML page.
///
/// Returns `None` if no valid `UC...` channel ID can be verified on the page (e.g. consent wall).
#[must_use]
pub fn extract_youtube_html_channel_title(raw_html: &str, page_url: &str) -> Option<String> {
    let parsed_page = Url::parse(page_url.trim()).ok()?;
    let is_video_page = extract_youtube_video_id(&parsed_page).is_some();
    let tags = collect_discovery_tags(raw_html, Some(&parsed_page));
    extract_youtube_channel_id_from_tags(raw_html, is_video_page, &tags)?;

    if is_video_page {
        return extract_youtube_channel_title_from_tags(raw_html, true, &tags);
    }
    if is_youtube_non_video_or_playlist_page(&parsed_page) {
        return extract_youtube_channel_title_from_tags(raw_html, false, &tags);
    }
    None
}

/// Extracts a `YouTube` channel avatar URL (`og:image`, HTTPS, public host) from a channel page.
#[must_use]
pub fn extract_youtube_html_channel_avatar(raw_html: &str, page_url: &str) -> Option<String> {
    let parsed_page = Url::parse(page_url.trim()).ok()?;
    if !is_youtube_non_video_or_playlist_page(&parsed_page) {
        return None;
    }
    let tags = collect_discovery_tags(raw_html, Some(&parsed_page));
    tags.og_image_https
}

/// Returns `true` for `YouTube` pages that are neither video watch/short/embed URLs nor playlist
/// URLs (covering `/@handle`, `/channel/UC...`, `/c/...`, `/user/...`, and legacy custom paths).
fn is_youtube_non_video_or_playlist_page(url: &Url) -> bool {
    is_youtube_host(url.host_str())
        && extract_youtube_video_id(url).is_none()
        && extract_youtube_playlist_id(url.as_str()).is_none()
}

pub fn parse_meta_duration_secs(raw: &str) -> Option<i64> {
    // HTML5 parses unquoted XML-style `<meta itemprop=duration content=PT15M/>` with trailing `/`.
    let trimmed = raw.trim();
    let cleaned = trimmed.strip_suffix('/').unwrap_or(trimmed);
    parse_iso8601_duration_secs(cleaned)
}

pub fn extract_json_duration_fallbacks(
    raw_html: &str,
    video_details: Option<&Map<String, Value>>,
) -> Option<i64> {
    let from_video_details = video_details
        .and_then(|obj| json_u64_field(obj, "lengthSeconds"))
        .and_then(|secs| i64::try_from(secs).ok())
        .filter(|&secs| secs > 0);
    if from_video_details.is_some() {
        return from_video_details;
    }
    if let Some(secs) = extract_json_u64_for_key(raw_html, "lengthSeconds")
        .and_then(|secs| i64::try_from(secs).ok())
        .filter(|&secs| secs > 0)
    {
        return Some(secs);
    }
    extract_json_u64_for_key(raw_html, "approxDurationMs")
        .map(|ms| ms / 1_000)
        .and_then(|secs| i64::try_from(secs).ok())
        .filter(|&secs| secs > 0)
}

pub(super) fn extract_youtube_channel_id_from_tags(
    raw_html: &str,
    is_video_page: bool,
    tags: &DiscoveryTags,
) -> Option<String> {
    if is_video_page {
        return tags
            .meta_itemprop_channel_id
            .clone()
            .or_else(|| tags.rss_alternate_channel_id.clone())
            .or_else(|| extract_json_channel_id_field(raw_html, "channelId"))
            .or_else(|| extract_json_channel_id_field(raw_html, "externalChannelId"));
    }

    tags.rss_alternate_channel_id
        .clone()
        .or_else(|| tags.canonical_channel_id.clone())
        .or_else(|| tags.meta_identifier_or_channel_id.clone())
        .or_else(|| tags.og_url_channel_id.clone())
        .or_else(|| extract_json_channel_id_field(raw_html, "externalId"))
        .or_else(|| extract_json_channel_id_field(raw_html, "browseId"))
}

pub(super) fn extract_youtube_channel_title_from_tags(
    raw_html: &str,
    is_video_page: bool,
    tags: &DiscoveryTags,
) -> Option<String> {
    if is_video_page {
        extract_json_object_title_field(raw_html, "videoDetails", "author")
            .or_else(|| extract_json_string_title_field(raw_html, "ownerChannelName"))
            .or_else(|| tags.author_link_name.clone())
            .or_else(|| tags.any_link_name.clone())
    } else {
        extract_json_object_title_field(raw_html, "channelMetadataRenderer", "title")
            .or_else(|| tags.og_title.clone())
            .or_else(|| tags.meta_itemprop_name.clone())
            .or_else(|| tags.meta_name_title.clone())
    }
}

pub(super) fn order_youtube_discovery_candidates(
    raw_html: &str,
    is_yt_video: bool,
    tags: &DiscoveryTags,
) -> Vec<Url> {
    let json_links = extract_youtube_json_feed_candidates(raw_html, is_yt_video);
    if is_yt_video {
        tags.yt_rss_links
            .iter()
            .cloned()
            .chain(tags.yt_meta_channel_ids.iter().cloned())
            .chain(tags.yt_canonical_links.iter().cloned())
            .chain(tags.yt_og_urls.iter().cloned())
            .chain(tags.yt_meta_identifiers.iter().cloned())
            .chain(json_links)
            .collect()
    } else {
        // Channel page priority:
        // 1. <link rel="alternate" type="application/rss+xml">
        // 2. <link rel="canonical" href=".../channel/UC...">
        // 3. <meta itemprop="identifier" content="UC...">
        // 4. <meta property="og:url" content=".../channel/UC...">
        // 5. Inline JSON (channelMetadataRenderer / externalId / browseId — never bare channelId)
        tags.yt_rss_links
            .iter()
            .cloned()
            .chain(tags.yt_canonical_links.iter().cloned())
            .chain(tags.yt_meta_identifiers.iter().cloned())
            .chain(tags.yt_og_urls.iter().cloned())
            .chain(json_links)
            .collect()
    }
}

fn extract_youtube_json_feed_candidates(raw_html: &str, is_video_page: bool) -> Vec<Url> {
    let mut cids = Vec::new();
    let mut push_cid = |cid: Option<String>| {
        if let Some(id) = cid
            && !cids.contains(&id)
        {
            cids.push(id);
        }
    };

    if is_video_page {
        if let Some(obj) = extract_first_json_object_for_key(raw_html, "videoDetails") {
            push_cid(
                obj.get("channelId")
                    .and_then(Value::as_str)
                    .filter(|id| is_valid_youtube_channel_id(id))
                    .map(ToOwned::to_owned),
            );
        }
        push_cid(extract_json_channel_id_field(raw_html, "channelId"));
        push_cid(extract_json_channel_id_field(raw_html, "externalChannelId"));
        push_cid(extract_json_channel_id_field(raw_html, "externalId"));
    } else {
        if let Some(obj) = extract_first_json_object_for_key(raw_html, "channelMetadataRenderer") {
            push_cid(
                obj.get("externalId")
                    .and_then(Value::as_str)
                    .filter(|id| is_valid_youtube_channel_id(id))
                    .map(ToOwned::to_owned),
            );
            push_cid(
                obj.get("channelUrl").and_then(Value::as_str).and_then(extract_youtube_channel_id),
            );
        }
        push_cid(extract_json_channel_id_field(raw_html, "externalId"));
        push_cid(extract_json_channel_id_field(raw_html, "browseId"));
    }

    cids.into_iter().filter_map(|cid| youtube_feed_url_for_channel_id(&cid).ok()).collect()
}

pub(super) fn extract_channel_id_from_path_url(raw: &str) -> Option<String> {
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

pub(super) fn extract_feed_channel_id_from_href(href: &str) -> Option<String> {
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

#[derive(Default)]
struct WatchHeadTags {
    meta_duration: Option<i64>,
    og_title: Option<String>,
    name_title: Option<String>,
    html_title: Option<String>,
    author_link_name: Option<String>,
    any_link_name: Option<String>,
    meta_author: Option<String>,
    meta_desc: Option<String>,
    og_image: Option<String>,
}

fn scan_watch_head_tags(raw_html: &str, base_url: &Url) -> WatchHeadTags {
    let doc = parse_html_document(raw_html);
    let mut acc = WatchHeadTags::default();
    walk_watch_nodes(&doc.nodes, false, base_url, &mut acc);
    acc
}

fn walk_watch_nodes(
    nodes: &[DomNode],
    inside_author: bool,
    base_url: &Url,
    acc: &mut WatchHeadTags,
) {
    for node in nodes {
        let DomNode::Element(el) = node else {
            continue;
        };
        if META_CLEAN_CONTENT_TAGS.contains(&el.tag.as_str()) {
            continue;
        }
        let child_inside_author = inside_author
            || el.attr("itemprop").is_some_and(|v| v.trim().eq_ignore_ascii_case("author"));

        match el.tag.as_str() {
            "title" if acc.html_title.is_none() => {
                let text = el.plain_text();
                let trimmed = text.trim();
                let stripped = trimmed.strip_suffix(" - YouTube").unwrap_or(trimmed).trim();
                if !stripped.is_empty() && !stripped.eq_ignore_ascii_case("YouTube") {
                    acc.html_title = Some(stripped.to_owned());
                }
            }
            "meta" => collect_watch_meta_tag(el, base_url, acc),
            "link" => collect_watch_link_tag(el, inside_author, acc),
            _ => {}
        }

        if !el.children.is_empty() {
            walk_watch_nodes(&el.children, child_inside_author, base_url, acc);
        }
    }
}

fn collect_watch_meta_tag(el: &DomElement, base_url: &Url, acc: &mut WatchHeadTags) {
    let Some(val) = el.attr("content").map(str::trim).filter(|c| !c.is_empty()) else {
        return;
    };
    for (attr, raw_key) in &el.attrs {
        if !(attr.eq_ignore_ascii_case("itemprop")
            || attr.eq_ignore_ascii_case("property")
            || attr.eq_ignore_ascii_case("name"))
        {
            continue;
        }
        let k = raw_key.trim().to_ascii_lowercase();
        match k.as_str() {
            "duration" if acc.meta_duration.is_none() => {
                acc.meta_duration = parse_meta_duration_secs(val);
            }
            "og:title" if acc.og_title.is_none() => {
                acc.og_title = Some(val.to_owned());
            }
            "title" if acc.name_title.is_none() => {
                acc.name_title = Some(val.to_owned());
            }
            "author" if acc.meta_author.is_none() => {
                acc.meta_author = Some(val.to_owned());
            }
            "description" | "og:description" if acc.meta_desc.is_none() => {
                acc.meta_desc = Some(val.to_owned());
            }
            "og:image" if acc.og_image.is_none() => {
                acc.og_image = resolve_and_validate_thumbnail_url(val, Some(base_url));
            }
            _ => {}
        }
    }
}

fn collect_watch_link_tag(el: &DomElement, inside_author: bool, acc: &mut WatchHeadTags) {
    if el.attr("itemprop").is_some_and(|v| v.trim().eq_ignore_ascii_case("name"))
        && let Some(author) = el.attr("content").map(str::trim).filter(|c| !c.is_empty())
    {
        if inside_author && acc.author_link_name.is_none() {
            acc.author_link_name = Some(author.to_owned());
        }
        if acc.any_link_name.is_none() {
            acc.any_link_name = Some(author.to_owned());
        }
    }
}

/// Scans a bounded JSON string literal starting at `"` within `max_bytes`, returning
/// `(Some(raw_literal_slice), next_offset)` when closed or `(None, scanned_end)` when unclosed.
fn scan_bounded_json_string(source: &str, max_bytes: usize) -> (Option<&str>, usize) {
    let bytes = source.as_bytes();
    if bytes.first() != Some(&b'"') || max_bytes == 0 {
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
pub(super) fn scan_bounded_json_object(source: &str, max_bytes: usize) -> (Option<&str>, usize) {
    let bytes = source.as_bytes();
    if bytes.first() != Some(&b'{') || max_bytes == 0 {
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

/// Searches `haystack` for up to [`MAX_JSON_SCAN_ATTEMPTS`] occurrences of `"key": "<json-str>"`
/// and returns the first decoded value accepted by `map`.
pub(super) fn extract_json_string_for_key_matching<T>(
    haystack: &str,
    key: &str,
    mut map: impl FnMut(String) -> Option<T>,
) -> Option<T> {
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
                    && let Some(mapped) = map(decoded)
                {
                    return Some(mapped);
                }
                cursor = (val_offset + consumed).max(after_key);
                continue;
            }
        }
        cursor = after_key;
    }
    None
}

fn find_json_object_for_key_matching<T>(
    haystack: &str,
    object_key: &str,
    mut map: impl FnMut(Map<String, Value>) -> Option<T>,
) -> Option<T> {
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
                    && let Ok(Value::Object(obj)) = serde_json::from_str::<Value>(obj_slice)
                    && let Some(mapped) = map(obj)
                {
                    return Some(mapped);
                }
                cursor = (val_offset + consumed).max(after_key);
                continue;
            }
        }
        cursor = after_key;
    }
    None
}

fn extract_first_json_object_for_key(
    haystack: &str,
    object_key: &str,
) -> Option<Map<String, Value>> {
    find_json_object_for_key_matching(haystack, object_key, Some)
}

fn non_empty_trimmed(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

fn non_empty_json_str(obj: &Map<String, Value>, key: &str) -> Option<String> {
    obj.get(key)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned)
}

fn json_u64_field(obj: &Map<String, Value>, key: &str) -> Option<u64> {
    let val = obj.get(key)?;
    val.as_u64().or_else(|| val.as_str().and_then(|s| s.trim().parse::<u64>().ok()))
}

fn extract_json_u64_for_key(haystack: &str, key: &str) -> Option<u64> {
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
            let val = after_colon.trim_start();
            if val.starts_with('"') {
                let val_offset = haystack.len() - val.len();
                let (maybe_lit, consumed) =
                    scan_bounded_json_string(val, MAX_JSON_STRING_WINDOW_BYTES);
                if let Some(lit) = maybe_lit
                    && let Ok(decoded) = serde_json::from_str::<String>(lit)
                    && let Ok(parsed) = decoded.trim().parse::<u64>()
                {
                    return Some(parsed);
                }
                cursor = (val_offset + consumed).max(after_key);
                continue;
            }
            let digits_end = val.bytes().take_while(u8::is_ascii_digit).count();
            if digits_end > 0
                && let Ok(parsed) = val[..digits_end].parse::<u64>()
            {
                return Some(parsed);
            }
        }
        cursor = after_key;
    }
    None
}

fn extract_json_channel_id_field(haystack: &str, key: &str) -> Option<String> {
    extract_json_string_for_key_matching(haystack, key, |decoded| {
        let trimmed = decoded.trim();
        is_valid_youtube_channel_id(trimmed).then(|| trimmed.to_owned())
    })
}

fn extract_json_string_title_field(haystack: &str, key: &str) -> Option<String> {
    extract_json_string_for_key_matching(haystack, key, |decoded| {
        clean_youtube_channel_title(&decoded)
    })
}

fn extract_json_object_title_field(
    haystack: &str,
    object_key: &str,
    field_key: &str,
) -> Option<String> {
    find_json_object_for_key_matching(haystack, object_key, |map| {
        map.get(field_key).and_then(Value::as_str).and_then(clean_youtube_channel_title)
    })
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn extract_youtube_html_channel_id(raw_html: &str, page_url: &str) -> Option<String> {
        let parsed_page = Url::parse(page_url.trim()).ok();
        let is_video_page = parsed_page.as_ref().and_then(extract_youtube_video_id).is_some();
        let tags = collect_discovery_tags(raw_html, parsed_page.as_ref());
        extract_youtube_channel_id_from_tags(raw_html, is_video_page, &tags)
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
    fn test_clean_youtube_channel_title() {
        assert_eq!(
            clean_youtube_channel_title("<b>3Blue1Brown</b> &amp; Friends - YouTube").as_deref(),
            Some("3Blue1Brown & Friends")
        );
        assert_eq!(clean_youtube_channel_title("YouTube"), None);
        assert_eq!(clean_youtube_channel_title("YouTube Channel"), None);
        assert_eq!(clean_youtube_channel_title("YouTube Playlist"), None);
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
        // Apostrophe inside unquoted attr, HTML5 empty comments `<!-->` / `<!--->`, and spoofed
        // script/template tags must not swallow or forge `<meta>` tags.
        let tricky = concat!(
            "<!--><!---><div data-x=don't></div>",
            r#"<script>const fake = '<meta itemprop="duration" content="PT9H">';</script>"#,
            r#"<template><meta itemprop="duration" content="PT8H"></template>"#,
            r#"<meta itemprop="duration" content="PT2M5S">"#,
        );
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
    fn test_adversarial_linear_time_json_scanners() {
        // 1. Repeated unclosed JSON objects for videoDetails / channelMetadataRenderer.
        let nested_objs = "{\"videoDetails\":{".repeat(5_000);
        assert_eq!(extract_json_object_title_field(&nested_objs, "videoDetails", "author"), None);

        // 2. Unclosed escaped-quote JSON string and repeated generic titles.
        let unclosed_escaped =
            format!("\"ownerChannelName\":\"{}", "\\\"ownerChannelName\\\":\\\"".repeat(2_000));
        assert_eq!(extract_json_string_title_field(&unclosed_escaped, "ownerChannelName"), None);
        let repeated_generic = "\"ownerChannelName\":\"YouTube\",".repeat(2_000);
        assert_eq!(extract_json_string_title_field(&repeated_generic, "ownerChannelName"), None);
    }

    #[test]
    fn test_parse_iso8601_duration_and_watch_metadata_fallbacks() {
        assert_eq!(parse_iso8601_duration_secs("PT1H2M3S"), Some(3_723));
        assert_eq!(parse_iso8601_duration_secs("PT15M33S"), Some(933));
        assert_eq!(parse_iso8601_duration_secs("PT45S"), Some(45));
        assert_eq!(parse_iso8601_duration_secs("PT2H"), Some(7_200));
        assert_eq!(parse_iso8601_duration_secs("P1DT1M"), Some(86_460));
        assert_eq!(parse_iso8601_duration_secs("PT0S"), None);
        assert_eq!(parse_iso8601_duration_secs("invalid"), None);

        let base = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();

        // 1. Primary <meta itemprop="duration"> + videoDetails JSON
        let html_meta = r#"<html><head>
            <title>Essence of Linear Algebra - YouTube</title>
            <meta itemprop="duration" content="PT15M33S">
            <meta property="og:image" content="https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg">
            <script>var ytInitialPlayerResponse = {"videoDetails":{
                "title":"Essence of Linear Algebra",
                "author":"3Blue1Brown",
                "shortDescription":"Line 1 https://3blue1brown.com\n\nLine 2",
                "lengthSeconds":"900"
            }};</script>
        </head><body></body></html>"#;
        let m1 = parse_youtube_watch_metadata(html_meta, &base);
        assert_eq!(m1.title.as_deref(), Some("Essence of Linear Algebra"));
        assert_eq!(m1.author.as_deref(), Some("3Blue1Brown"));
        assert_eq!(m1.description.as_deref(), Some("Line 1 https://3blue1brown.com\n\nLine 2"));
        assert_eq!(m1.duration_secs, Some(933));
        assert_eq!(
            m1.thumbnail_url.as_deref(),
            Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg")
        );

        // 2. Fallback to lengthSeconds when meta duration missing
        let html_len = r#"<html><head><title>Talk - YouTube</title></head><body>
            <span itemprop="author"><link itemprop="name" content="Systems Conf"></span>
            <script>var p = {"videoDetails":{"lengthSeconds":"1234"}};</script>
        </body></html>"#;
        let m2 = parse_youtube_watch_metadata(html_len, &base);
        assert_eq!(m2.title.as_deref(), Some("Talk"));
        assert_eq!(m2.author.as_deref(), Some("Systems Conf"));
        assert_eq!(m2.duration_secs, Some(1_234));

        // 3. Fallback to approxDurationMs
        let html_ms =
            r#"<html><body><script>var x = {"approxDurationMs":"65432"};</script></body></html>"#;
        let m3 = parse_youtube_watch_metadata(html_ms, &base);
        assert_eq!(m3.duration_secs, Some(65));
    }
}
