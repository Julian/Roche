use std::collections::HashSet;

use quick_xml::{Reader, events::Event};
use roche_core::url_guard::{
    parse_public_url, resolve_and_validate_thumbnail_url, validate_public_url,
};
use url::Url;

use super::{html::HtmlSanitizer, html_policy::meta_scan_ammonia_builder, xml_util};
use crate::util::media_urls::{
    extract_youtube_channel_id, extract_youtube_video_id, is_valid_youtube_channel_id,
    is_youtube_feed_url, is_youtube_host, youtube_feed_url_for_channel_id, youtube_thumbnail_url,
};

const YOUTUBE_JSON_SECTION_WINDOW: usize = 8_192;

#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct DiscoveredFeedMetadata {
    pub candidates: Vec<Url>,
    pub youtube_channel_id: Option<String>,
    pub youtube_channel_title: Option<String>,
    pub youtube_channel_avatar_url: Option<String>,
}

#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct YouTubeWatchMetadata {
    pub title: Option<String>,
    pub author: Option<String>,
    pub description: Option<String>,
    pub thumbnail_url: Option<String>,
    pub duration_secs: Option<i64>,
}

#[derive(Default)]
struct YouTubeDiscoveryBuckets {
    rss_links: Vec<Url>,
    canonical_links: Vec<Url>,
    meta_identifier: Vec<Url>,
    meta_channel_id: Vec<Url>,
    og_url: Vec<Url>,
    avatar_url: Option<String>,
    og_title: Option<String>,
    itemprop_name: Option<String>,
    meta_title: Option<String>,
    link_author: Option<String>,
}

/// Discovers candidate RSS/Atom/`YouTube` feed URLs and optional `YouTube` channel metadata
/// (channel ID + channel avatar) from an HTML document.
#[must_use]
pub fn discover_feed_metadata(raw_html: &str, base_url: &Url) -> DiscoveredFeedMetadata {
    let is_yt = is_youtube_host(base_url.host_str());
    let is_yt_video = is_yt && extract_youtube_video_id(base_url).is_some();

    let mut disc_builder = meta_scan_ammonia_builder(["link", "meta", "a"]);
    disc_builder
        .add_tag_attributes("link", &["rel", "type", "href", "itemprop", "content"])
        .add_tag_attributes("meta", &["itemprop", "property", "name", "content"])
        .add_tag_attributes("a", &["href"]);
    let normalized_html = disc_builder.clean(raw_html).to_string();

    let mut alt_links = Vec::new();
    let mut yt_buckets = YouTubeDiscoveryBuckets::default();
    let mut anchor_links = Vec::new();

    let mut reader = Reader::from_str(&normalized_html);
    reader.config_mut().check_end_names = false;

    loop {
        match reader.read_event() {
            Ok(Event::Start(tag) | Event::Empty(tag)) => {
                let name = tag.name();
                let name_bytes = name.as_ref();
                if name_bytes.eq_ignore_ascii_case("link") {
                    collect_link_feed_candidate(
                        &tag,
                        base_url,
                        is_yt,
                        &mut alt_links,
                        &mut yt_buckets,
                    );
                    if is_yt_video {
                        collect_watch_link_tag(&tag, &mut yt_buckets.link_author);
                    }
                } else if name_bytes.eq_ignore_ascii_case("meta") && is_yt {
                    collect_meta_youtube_candidate(&tag, base_url, !is_yt_video, &mut yt_buckets);
                } else if name_bytes.eq_ignore_ascii_case("a") && !is_yt {
                    collect_anchor_feed_candidate(&tag, base_url, &mut anchor_links);
                }
            }
            Ok(Event::Eof) | Err(_) => break,
            _ => {}
        }
    }

    let mut out = Vec::new();
    let mut seen = HashSet::new();
    let mut push_valid = |u: Url| {
        if validate_public_url(&u).is_ok() && seen.insert(u.as_str().to_owned()) {
            out.push(u);
        }
    };

    if is_yt {
        for u in order_youtube_discovery_candidates(
            raw_html,
            is_yt_video,
            yt_buckets.rss_links,
            yt_buckets.meta_channel_id,
            yt_buckets.canonical_links,
            yt_buckets.og_url,
            yt_buckets.meta_identifier,
        ) {
            push_valid(u);
        }
    } else {
        for u in alt_links.into_iter().chain(yt_buckets.rss_links).chain(anchor_links) {
            push_valid(u);
        }

        for rel_path in ["/feed.xml", "/rss.xml", "/atom.xml", "/index.xml", "/feed", "/rss"] {
            if let Ok(u) = base_url.join(rel_path) {
                push_valid(u);
            }
        }
    }

    out.truncate(8);

    let youtube_channel_id = out
        .iter()
        .filter(|u| is_youtube_feed_url(u))
        .find_map(|u| extract_youtube_channel_id(u.as_str()));
    let youtube_channel_title = if is_yt && youtube_channel_id.is_some() {
        extract_youtube_discovered_channel_title(
            raw_html,
            is_yt_video,
            yt_buckets.og_title.as_deref(),
            yt_buckets.itemprop_name.as_deref(),
            yt_buckets.meta_title.as_deref(),
            yt_buckets.link_author.as_deref(),
        )
    } else {
        None
    };

    DiscoveredFeedMetadata {
        candidates: out,
        youtube_channel_id,
        youtube_channel_title,
        youtube_channel_avatar_url: yt_buckets.avatar_url,
    }
}

fn order_youtube_discovery_candidates(
    raw_html: &str,
    is_yt_video: bool,
    rss_links: Vec<Url>,
    meta_channel_id: Vec<Url>,
    canonical_links: Vec<Url>,
    og_url: Vec<Url>,
    meta_identifier: Vec<Url>,
) -> Vec<Url> {
    let json_links = extract_youtube_json_feed_candidates(raw_html, is_yt_video);
    if is_yt_video {
        rss_links
            .into_iter()
            .chain(meta_channel_id)
            .chain(canonical_links)
            .chain(og_url)
            .chain(meta_identifier)
            .chain(json_links)
            .collect()
    } else {
        // Channel page priority:
        // 1. <link rel="alternate" type="application/rss+xml">
        // 2. <link rel="canonical" href=".../channel/UC...">
        // 3. <meta itemprop="identifier" content="UC...">
        // 4. <meta property="og:url" content=".../channel/UC...">
        // 5. Inline JSON (channelMetadataRenderer / externalId / browseId — never bare channelId)
        rss_links
            .into_iter()
            .chain(canonical_links)
            .chain(meta_identifier)
            .chain(og_url)
            .chain(json_links)
            .collect()
    }
}

fn clean_discovered_youtube_channel_title(raw: &str) -> Option<String> {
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

fn extract_youtube_discovered_channel_title(
    raw_html: &str,
    is_yt_video: bool,
    og_title: Option<&str>,
    itemprop_name: Option<&str>,
    meta_title: Option<&str>,
    link_author: Option<&str>,
) -> Option<String> {
    if is_yt_video {
        let json_author = slice_after_json_key(raw_html, "videoDetails")
            .and_then(|s| extract_json_string_for_key(s, "author"))
            .or_else(|| extract_json_string_for_key(raw_html, "ownerChannelName"));
        json_author
            .as_deref()
            .and_then(clean_discovered_youtube_channel_title)
            .or_else(|| link_author.and_then(clean_discovered_youtube_channel_title))
    } else {
        let json_title = slice_after_json_key(raw_html, "channelMetadataRenderer")
            .and_then(|s| extract_json_string_for_key(s, "title"));
        json_title
            .as_deref()
            .and_then(clean_discovered_youtube_channel_title)
            .or_else(|| og_title.and_then(clean_discovered_youtube_channel_title))
            .or_else(|| itemprop_name.and_then(clean_discovered_youtube_channel_title))
            .or_else(|| meta_title.and_then(clean_discovered_youtube_channel_title))
    }
}

fn collect_link_feed_candidate(
    tag: &quick_xml::events::BytesStart<'_>,
    base_url: &Url,
    is_yt: bool,
    alt_links: &mut Vec<Url>,
    yt_buckets: &mut YouTubeDiscoveryBuckets,
) {
    let mut rel: Option<String> = None;
    let mut mime: Option<String> = None;
    let mut href: Option<String> = None;
    let mut itemprop: Option<String> = None;
    for (key, val) in xml_util::iter_attrs(tag) {
        if key.eq_ignore_ascii_case("rel") {
            rel = Some(val);
        } else if key.eq_ignore_ascii_case("type") {
            mime = Some(val);
        } else if key.eq_ignore_ascii_case("href") {
            href = Some(val);
        } else if key.eq_ignore_ascii_case("itemprop") {
            itemprop = Some(val);
        }
    }
    let Some(raw_href) = href.map(|h| h.trim().to_owned()).filter(|h| !h.is_empty()) else {
        return;
    };
    let Ok(resolved) = base_url.join(&raw_href) else {
        return;
    };

    let is_alt = rel
        .as_deref()
        .is_some_and(|r| r.split_whitespace().any(|tok| tok.eq_ignore_ascii_case("alternate")));
    let is_canonical = rel
        .as_deref()
        .is_some_and(|r| r.split_whitespace().any(|tok| tok.eq_ignore_ascii_case("canonical")));
    let is_itemprop_url = itemprop.as_deref().is_some_and(|p| p.eq_ignore_ascii_case("url"));
    let mime_lower = mime.unwrap_or_default().to_ascii_lowercase();
    let is_feed_mime = mime_lower.contains("rss")
        || mime_lower.contains("atom")
        || mime_lower.contains("rdf")
        || mime_lower == "application/xml"
        || mime_lower == "text/xml";

    if is_yt
        && let Some(cid) = extract_youtube_channel_id(resolved.as_str())
        && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
    {
        if is_alt && (is_feed_mime || is_youtube_feed_url(&resolved)) {
            yt_buckets.rss_links.push(yt_url);
        } else if is_canonical || is_itemprop_url {
            yt_buckets.canonical_links.push(yt_url);
        } else if is_youtube_feed_url(&resolved) {
            yt_buckets.rss_links.push(yt_url);
        } else {
            yt_buckets.canonical_links.push(yt_url);
        }
        return;
    }

    if !is_alt {
        return;
    }
    if is_youtube_feed_url(&resolved) {
        alt_links.push(resolved);
        return;
    }
    let path_lower = resolved.path().to_ascii_lowercase();
    if is_feed_mime
        && !mime_lower.contains("oembed")
        && !mime_lower.contains("opensearch")
        && !path_lower.contains("/comments/feed")
    {
        alt_links.push(resolved);
    }
}

fn collect_meta_youtube_candidate(
    tag: &quick_xml::events::BytesStart<'_>,
    base_url: &Url,
    capture_channel_avatar: bool,
    yt_buckets: &mut YouTubeDiscoveryBuckets,
) {
    let mut keys: Vec<(String, String)> = Vec::new();
    let mut content: Option<String> = None;
    for (key, val) in xml_util::iter_attrs(tag) {
        if key.eq_ignore_ascii_case("itemprop")
            || key.eq_ignore_ascii_case("property")
            || key.eq_ignore_ascii_case("name")
        {
            let trimmed = val.trim();
            if !trimmed.is_empty() {
                keys.push((key.to_ascii_lowercase(), trimmed.to_owned()));
            }
        } else if key.eq_ignore_ascii_case("content") {
            content = Some(val);
        }
    }
    let Some(raw_content) = content.map(|c| c.trim().to_owned()).filter(|c| !c.is_empty()) else {
        return;
    };

    for (attr, k) in &keys {
        if k.eq_ignore_ascii_case("identifier") {
            if let Some(cid) = extract_youtube_channel_id(&raw_content)
                && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
            {
                yt_buckets.meta_identifier.push(yt_url);
            }
        } else if k.eq_ignore_ascii_case("channelId") {
            if let Some(cid) = extract_youtube_channel_id(&raw_content)
                && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
            {
                yt_buckets.meta_channel_id.push(yt_url);
            }
        } else if k.eq_ignore_ascii_case("og:url") {
            if let Some(cid) = extract_youtube_channel_id(&raw_content)
                && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
            {
                yt_buckets.og_url.push(yt_url);
            }
        } else if capture_channel_avatar
            && k.eq_ignore_ascii_case("og:image")
            && yt_buckets.avatar_url.is_none()
            && let Some(valid_avatar) =
                resolve_and_validate_thumbnail_url(&raw_content, Some(base_url))
        {
            yt_buckets.avatar_url = Some(valid_avatar);
        } else if capture_channel_avatar
            && k.eq_ignore_ascii_case("og:title")
            && yt_buckets.og_title.is_none()
            && let Some(clean) = clean_discovered_youtube_channel_title(&raw_content)
        {
            yt_buckets.og_title = Some(clean);
        } else if capture_channel_avatar
            && attr == "itemprop"
            && k.eq_ignore_ascii_case("name")
            && yt_buckets.itemprop_name.is_none()
            && let Some(clean) = clean_discovered_youtube_channel_title(&raw_content)
        {
            yt_buckets.itemprop_name = Some(clean);
        } else if capture_channel_avatar
            && attr == "name"
            && k.eq_ignore_ascii_case("title")
            && yt_buckets.meta_title.is_none()
            && let Some(clean) = clean_discovered_youtube_channel_title(&raw_content)
        {
            yt_buckets.meta_title = Some(clean);
        }
    }
}

fn collect_anchor_feed_candidate(
    tag: &quick_xml::events::BytesStart<'_>,
    base_url: &Url,
    anchor_links: &mut Vec<Url>,
) {
    let href = xml_util::find_attr_ignore_ascii_case(tag, "href");
    let Some(raw_href) = href.map(|h| h.trim().to_owned()).filter(|h| !h.is_empty()) else {
        return;
    };
    let Ok(resolved) = base_url.join(&raw_href) else {
        return;
    };
    let path = resolved.path().to_ascii_lowercase();
    let trimmed_path = path.trim_end_matches('/');
    let has_rss_ext =
        std::path::Path::new(&path).extension().is_some_and(|ext| ext.eq_ignore_ascii_case("rss"));
    let looks_like_feed = has_rss_ext
        || path.ends_with("/rss.xml")
        || path.ends_with("/atom.xml")
        || path.ends_with("/feed.xml")
        || path.ends_with("/index.xml")
        || trimmed_path.ends_with("/feed")
        || trimmed_path.ends_with("/rss")
        || trimmed_path.ends_with("/atom");
    if looks_like_feed && !path.contains("/comments/feed") {
        anchor_links.push(resolved);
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
        if let Some(section) = slice_after_json_key(raw_html, "videoDetails") {
            push_cid(extract_json_channel_id_for_key(section, "channelId"));
        }
        push_cid(extract_json_channel_id_for_key(raw_html, "channelId"));
        push_cid(extract_json_channel_id_for_key(raw_html, "externalId"));
    } else {
        if let Some(section) = slice_after_json_key(raw_html, "channelMetadataRenderer") {
            push_cid(extract_json_channel_id_for_key(section, "externalId"));
            push_cid(
                extract_json_string_for_key(section, "channelUrl")
                    .and_then(|u| extract_youtube_channel_id(&u)),
            );
        }
        push_cid(extract_json_channel_id_for_key(raw_html, "externalId"));
        push_cid(extract_json_channel_id_for_key(raw_html, "browseId"));
    }

    cids.into_iter().filter_map(|cid| youtube_feed_url_for_channel_id(&cid).ok()).collect()
}

fn slice_after_json_key<'a>(raw_html: &'a str, key: &str) -> Option<&'a str> {
    let needle = format!("\"{key}\"");
    let start = raw_html.find(&needle)?;
    let end = raw_html
        .floor_char_boundary(start.saturating_add(YOUTUBE_JSON_SECTION_WINDOW).min(raw_html.len()));
    Some(&raw_html[start..end])
}

fn extract_json_string_for_key(haystack: &str, key: &str) -> Option<String> {
    let needle = format!("\"{key}\"");
    let mut search_start = 0usize;
    while let Some(rel) = haystack[search_start..].find(&needle) {
        let after_key = search_start + rel + needle.len();
        let rest = &haystack[after_key..];
        let trimmed = rest.trim_start();
        if let Some(after_colon) = trimmed.strip_prefix(':') {
            let value_start = after_colon.trim_start();
            if let Some(decoded) = parse_leading_json_string(value_start) {
                return Some(decoded);
            }
        }
        search_start = after_key;
    }
    None
}

fn extract_json_channel_id_for_key(haystack: &str, key: &str) -> Option<String> {
    let needle = format!("\"{key}\"");
    let mut search_start = 0usize;
    while let Some(rel) = haystack[search_start..].find(&needle) {
        let after_key = search_start + rel + needle.len();
        let rest = &haystack[after_key..];
        let trimmed = rest.trim_start();
        if let Some(after_colon) = trimmed.strip_prefix(':') {
            let value_start = after_colon.trim_start();
            if let Some(decoded) = parse_leading_json_string(value_start)
                && is_valid_youtube_channel_id(&decoded)
            {
                return Some(decoded);
            }
        }
        search_start = after_key;
    }
    None
}

fn parse_leading_json_string(input: &str) -> Option<String> {
    if !input.starts_with('"') {
        return None;
    }
    let bytes = input.as_bytes();
    let mut idx = 1usize;
    let mut escaped = false;
    while idx < bytes.len() {
        let b = bytes[idx];
        if escaped {
            escaped = false;
        } else if b == b'\\' {
            escaped = true;
        } else if b == b'"' {
            let literal = &input[..=idx];
            return serde_json::from_str::<String>(literal).ok();
        }
        idx += 1;
    }
    None
}

fn extract_json_u64_for_key(haystack: &str, key: &str) -> Option<u64> {
    let needle = format!("\"{key}\"");
    let mut search_start = 0usize;
    while let Some(rel) = haystack[search_start..].find(&needle) {
        let after_key = search_start + rel + needle.len();
        let rest = &haystack[after_key..];
        let trimmed = rest.trim_start();
        if let Some(after_colon) = trimmed.strip_prefix(':') {
            let val = after_colon.trim_start();
            if let Some(s) = parse_leading_json_string(val)
                && let Ok(n) = s.trim().parse::<u64>()
            {
                return Some(n);
            }
            let digits_end = val.bytes().take_while(u8::is_ascii_digit).count();
            if digits_end > 0
                && let Ok(n) = val[..digits_end].parse::<u64>()
            {
                return Some(n);
            }
        }
        search_start = after_key;
    }
    None
}

/// Parses an ISO 8601 duration string such as `PT1H2M3S`, `PT15M33S`, `PT45S`, or `P1DT2H3M4S`
/// into whole seconds, returning `None` for invalid or zero durations.
#[must_use]
pub fn parse_iso8601_duration_secs(raw: &str) -> Option<i64> {
    let s = raw.trim().to_ascii_uppercase();
    let rest = s.strip_prefix('P')?;
    if rest.is_empty() {
        return None;
    }
    let mut total: i64 = 0;
    let mut in_time = false;
    let mut saw_component = false;
    let mut num_buf = String::new();

    for ch in rest.chars() {
        if ch == 'T' {
            if in_time || !num_buf.is_empty() {
                return None;
            }
            in_time = true;
            continue;
        }
        if ch.is_ascii_digit() {
            num_buf.push(ch);
            continue;
        }
        if num_buf.is_empty() {
            return None;
        }
        let val: i64 = num_buf.parse().ok()?;
        num_buf.clear();
        let mult: i64 = match (in_time, ch) {
            (false, 'D') => 86_400,
            (true, 'H') => 3_600,
            (true, 'M') => 60,
            (true, 'S') => 1,
            _ => return None,
        };
        total = total.checked_add(val.checked_mul(mult)?)?;
        saw_component = true;
    }

    if !num_buf.is_empty() || !saw_component || total <= 0 {
        return None;
    }
    Some(total)
}

#[derive(Default)]
struct WatchHeadTags {
    meta_duration: Option<i64>,
    og_title: Option<String>,
    name_title: Option<String>,
    html_title: Option<String>,
    link_author: Option<String>,
    meta_author: Option<String>,
    meta_desc: Option<String>,
    og_image: Option<String>,
}

fn scan_watch_head_tags(raw_html: &str, base_url: &Url) -> WatchHeadTags {
    let mut meta_builder = meta_scan_ammonia_builder(["meta", "link", "title"]);
    meta_builder
        .add_tag_attributes("meta", &["itemprop", "property", "name", "content"])
        .add_tag_attributes("link", &["itemprop", "content", "href"]);
    let normalized = meta_builder.clean(raw_html).to_string();

    let mut acc = WatchHeadTags::default();
    let mut reader = Reader::from_str(&normalized);
    reader.config_mut().check_end_names = false;
    let mut in_title = false;
    let mut title_buf = String::new();

    loop {
        match reader.read_event() {
            Ok(Event::Start(tag)) => {
                let name = tag.name();
                let name_bytes = name.as_ref();
                if name_bytes.eq_ignore_ascii_case("title") {
                    in_title = true;
                    title_buf.clear();
                } else if name_bytes.eq_ignore_ascii_case("meta") {
                    collect_watch_meta_tag(&tag, base_url, &mut acc);
                } else if name_bytes.eq_ignore_ascii_case("link") {
                    collect_watch_link_tag(&tag, &mut acc.link_author);
                }
            }
            Ok(Event::Empty(tag)) => {
                let name = tag.name();
                let name_bytes = name.as_ref();
                if name_bytes.eq_ignore_ascii_case("meta") {
                    collect_watch_meta_tag(&tag, base_url, &mut acc);
                } else if name_bytes.eq_ignore_ascii_case("link") {
                    collect_watch_link_tag(&tag, &mut acc.link_author);
                }
            }
            Ok(Event::Text(text)) if in_title => {
                title_buf.push_str(&xml_util::decode_text(&text));
            }
            Ok(Event::GeneralRef(entity)) if in_title => {
                title_buf.push_str(&xml_util::decode_entity(&entity));
            }
            Ok(Event::End(tag)) if tag.name().as_ref().eq_ignore_ascii_case("title") => {
                in_title = false;
                if acc.html_title.is_none() {
                    let trimmed = title_buf.trim();
                    let stripped = trimmed.strip_suffix(" - YouTube").unwrap_or(trimmed).trim();
                    if !stripped.is_empty() && !stripped.eq_ignore_ascii_case("YouTube") {
                        acc.html_title = Some(stripped.to_owned());
                    }
                }
            }
            Ok(Event::Eof) | Err(_) => break,
            _ => {}
        }
    }
    acc
}

/// Extracts lightweight metadata (title, channel/author, description, thumbnail, duration) from a
/// `YouTube` watch page HTML response without spawning `yt-dlp`.
#[must_use]
pub fn parse_youtube_watch_metadata(raw_html: &str, base_url: &Url) -> YouTubeWatchMetadata {
    let head = scan_watch_head_tags(raw_html, base_url);
    let video_details = slice_after_json_key(raw_html, "videoDetails");
    let json_title = video_details
        .and_then(|s| extract_json_string_for_key(s, "title"))
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty());
    let json_author = video_details
        .and_then(|s| extract_json_string_for_key(s, "author"))
        .or_else(|| extract_json_string_for_key(raw_html, "ownerChannelName"))
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty());
    let json_desc = video_details
        .and_then(|s| extract_json_string_for_key(s, "shortDescription"))
        .map(|s| s.trim().to_owned())
        .filter(|s| !s.is_empty());

    let duration_secs = head
        .meta_duration
        .or_else(|| {
            video_details
                .and_then(|s| extract_json_u64_for_key(s, "lengthSeconds"))
                .or_else(|| extract_json_u64_for_key(raw_html, "lengthSeconds"))
                .and_then(|secs| i64::try_from(secs).ok())
                .filter(|&secs| secs > 0)
        })
        .or_else(|| {
            extract_json_u64_for_key(raw_html, "approxDurationMs")
                .map(|ms| ms / 1_000)
                .and_then(|secs| i64::try_from(secs).ok())
                .filter(|&secs| secs > 0)
        });

    let title = json_title.or(head.og_title).or(head.name_title).or(head.html_title);
    let author = json_author.or(head.link_author).or(head.meta_author);
    let description = json_desc.or(head.meta_desc);
    let thumbnail_url = head.og_image.or_else(|| youtube_thumbnail_url(base_url));

    YouTubeWatchMetadata { title, author, description, thumbnail_url, duration_secs }
}

fn collect_watch_meta_tag(
    tag: &quick_xml::events::BytesStart<'_>,
    base_url: &Url,
    acc: &mut WatchHeadTags,
) {
    let mut keys = Vec::new();
    let mut content: Option<String> = None;
    for (key, val) in xml_util::iter_attrs(tag) {
        if key.eq_ignore_ascii_case("itemprop")
            || key.eq_ignore_ascii_case("property")
            || key.eq_ignore_ascii_case("name")
        {
            let trimmed = val.trim();
            if !trimmed.is_empty() {
                keys.push(trimmed.to_ascii_lowercase());
            }
        } else if key.eq_ignore_ascii_case("content") {
            content = Some(val);
        }
    }
    let Some(val) = content.map(|c| c.trim().to_owned()).filter(|c| !c.is_empty()) else {
        return;
    };

    for k in keys {
        match k.as_str() {
            "duration" if acc.meta_duration.is_none() => {
                acc.meta_duration = parse_iso8601_duration_secs(&val);
            }
            "og:title" if acc.og_title.is_none() => {
                acc.og_title = Some(val.clone());
            }
            "title" if acc.name_title.is_none() => {
                acc.name_title = Some(val.clone());
            }
            "author" if acc.meta_author.is_none() => {
                acc.meta_author = Some(val.clone());
            }
            "description" | "og:description" if acc.meta_desc.is_none() => {
                acc.meta_desc = Some(val.clone());
            }
            "og:image" if acc.og_image.is_none() => {
                acc.og_image = resolve_and_validate_thumbnail_url(&val, Some(base_url));
            }
            _ => {}
        }
    }
}

fn collect_watch_link_tag(
    tag: &quick_xml::events::BytesStart<'_>,
    link_author: &mut Option<String>,
) {
    if link_author.is_some() {
        return;
    }
    let mut is_name = false;
    let mut content: Option<String> = None;
    for (key, val) in xml_util::iter_attrs(tag) {
        if key.eq_ignore_ascii_case("itemprop") && val.trim().eq_ignore_ascii_case("name") {
            is_name = true;
        } else if key.eq_ignore_ascii_case("content") {
            content = Some(val);
        }
    }
    if is_name && let Some(author) = content.map(|c| c.trim().to_owned()).filter(|c| !c.is_empty())
    {
        *link_author = Some(author);
    }
}

/// Converts a plain-text description (such as `YouTube` `<media:description>` or `shortDescription`)
/// into sanitized HTML paragraphs (`<p>` / `<br>`) with escaped HTML entities and linkified
/// public `http://` / `https://` URLs.
#[must_use]
pub fn format_plain_text_description_html(raw: &str) -> String {
    let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");
    let trimmed = normalized.trim();
    if trimmed.is_empty() {
        return String::new();
    }

    let mut paragraphs: Vec<Vec<&str>> = Vec::new();
    let mut current: Vec<&str> = Vec::new();
    for line in trimmed.split('\n') {
        if line.trim().is_empty() {
            if !current.is_empty() {
                paragraphs.push(std::mem::take(&mut current));
            }
        } else {
            current.push(line);
        }
    }
    if !current.is_empty() {
        paragraphs.push(current);
    }

    let mut html = String::with_capacity(trimmed.len().saturating_add(64));
    for para in paragraphs {
        html.push_str("<p>");
        for (idx, line) in para.iter().enumerate() {
            if idx > 0 {
                html.push_str("<br>");
            }
            push_linkified_escaped_line(&mut html, line);
        }
        html.push_str("</p>");
    }

    HtmlSanitizer::clean(&html)
}

fn push_linkified_escaped_line(out: &mut String, line: &str) {
    let mut cursor = 0usize;
    while cursor < line.len() {
        let rest = &line[cursor..];
        let next_http = rest.find("http://");
        let next_https = rest.find("https://");
        let Some(rel_start) = (match (next_http, next_https) {
            (Some(a), Some(b)) => Some(a.min(b)),
            (Some(a), None) | (None, Some(a)) => Some(a),
            (None, None) => None,
        }) else {
            push_html_escaped(out, rest);
            break;
        };

        let url_start = cursor + rel_start;
        push_html_escaped(out, &line[cursor..url_start]);

        let url_slice = &line[url_start..];
        let raw_end = url_slice
            .find(|c: char| c.is_whitespace() || matches!(c, '<' | '>' | '"' | '\''))
            .unwrap_or(url_slice.len());
        let raw_candidate = &url_slice[..raw_end];
        let trimmed_candidate = trim_trailing_url_punctuation(raw_candidate);
        let trailing = &raw_candidate[trimmed_candidate.len()..];

        if let Ok(valid_url) = parse_public_url(trimmed_candidate) {
            out.push_str("<a href=\"");
            push_html_escaped(out, valid_url.as_str());
            out.push_str("\">");
            push_html_escaped(out, trimmed_candidate);
            out.push_str("</a>");
        } else {
            push_html_escaped(out, trimmed_candidate);
        }
        push_html_escaped(out, trailing);
        cursor = url_start + raw_end;
    }
}

fn trim_trailing_url_punctuation(raw: &str) -> &str {
    let mut end = raw.len();
    while end > 0 {
        let ch = raw[..end].chars().next_back().unwrap_or(' ');
        let should_strip = match ch {
            '.' | ',' | ';' | ':' | '!' | '?' => true,
            ')' => {
                let slice = &raw[..end];
                slice.matches(')').count() > slice.matches('(').count()
            }
            ']' => {
                let slice = &raw[..end];
                slice.matches(']').count() > slice.matches('[').count()
            }
            '}' => {
                let slice = &raw[..end];
                slice.matches('}').count() > slice.matches('{').count()
            }
            _ => false,
        };
        if should_strip {
            end -= ch.len_utf8();
        } else {
            break;
        }
    }
    &raw[..end]
}

fn push_html_escaped(out: &mut String, text: &str) {
    for ch in text.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            _ => out.push(ch),
        }
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_discover_youtube_channel_page_priority_and_ignores_featured_channel_id() {
        let base = Url::parse("https://www.youtube.com/@3Blue1Brown").unwrap();

        // Channel HTML containing featured/recommended "channelId" BEFORE the real channel's
        // "externalId" / "channelMetadataRenderer" must NOT pick the featured channel!
        let html_json_only = r#"<!DOCTYPE html><html><head>
            <meta property="og:image" content="https://yt3.googleusercontent.com/ytc/avatar-3b1b=s900">
            <script>var ytInitialData = {"featured":{"channelId":"UCFEATURED00000000000001"},
            "metadata":{"channelMetadataRenderer":{"externalId":"UCYO_jab_esuFRV4b17AJtAw",
            "channelUrl":"https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw"}}};</script>
        </head><body></body></html>"#;

        let meta = discover_feed_metadata(html_json_only, &base);
        assert_eq!(meta.candidates, HtmlSanitizer::discover_feed_candidates(html_json_only, &base));
        assert_eq!(meta.youtube_channel_id.as_deref(), Some("UCYO_jab_esuFRV4b17AJtAw"));
        assert_eq!(
            meta.candidates.first().map(Url::as_str),
            Some("https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw")
        );
        assert_eq!(
            meta.youtube_channel_avatar_url.as_deref(),
            Some("https://yt3.googleusercontent.com/ytc/avatar-3b1b=s900")
        );
        assert!(
            !meta.candidates.iter().any(|u| u.as_str().contains("UCFEATURED00000000000001")),
            "featured channelId must never be returned on channel pages"
        );

        // Priority check: rss link > canonical > itemprop="identifier" > og:url > externalId
        let html_priority = r#"<!DOCTYPE html><html><head>
            <meta property="og:url" content="https://www.youtube.com/channel/UC4444444444444444444444">
            <meta itemprop="identifier" content="UC3333333333333333333333">
            <link rel="canonical" href="https://www.youtube.com/channel/UC2222222222222222222222">
            <link rel="alternate" type="application/rss+xml" title="RSS"
                  href="https://www.youtube.com/feeds/videos.xml?channel_id=UC1111111111111111111111">
        </head><body></body></html>"#;
        let prio = discover_feed_metadata(html_priority, &base);
        let ids: Vec<_> =
            prio.candidates.iter().filter_map(|u| extract_youtube_channel_id(u.as_str())).collect();
        assert_eq!(
            ids,
            vec![
                "UC1111111111111111111111",
                "UC2222222222222222222222",
                "UC3333333333333333333333",
                "UC4444444444444444444444",
            ]
        );
    }

    #[test]
    fn test_discover_youtube_video_page_uses_video_details_channel_id_and_skips_video_thumb_as_avatar()
     {
        let base = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
        let html = r#"<!DOCTYPE html><html><head>
            <meta property="og:image" content="https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg">
            <script>var ytInitialPlayerResponse = {"videoDetails":{"videoId":"dQw4w9WgXcQ","channelId":"UCuAXFkgsw1L7xaCfnd5JJOw"}};</script>
        </head><body></body></html>"#;

        let meta = discover_feed_metadata(html, &base);
        assert_eq!(meta.youtube_channel_id.as_deref(), Some("UCuAXFkgsw1L7xaCfnd5JJOw"));
        assert_eq!(
            meta.candidates.first().map(Url::as_str),
            Some("https://www.youtube.com/feeds/videos.xml?channel_id=UCuAXFkgsw1L7xaCfnd5JJOw")
        );
        assert!(
            meta.youtube_channel_avatar_url.is_none(),
            "video thumbnail og:image must not be mistaken for channel avatar"
        );
    }

    #[test]
    fn test_parse_iso8601_duration_and_watch_metadata_fallbacks() {
        assert_eq!(parse_iso8601_duration_secs("PT1H2M3S"), Some(3723));
        assert_eq!(parse_iso8601_duration_secs("PT15M33S"), Some(933));
        assert_eq!(parse_iso8601_duration_secs("PT45S"), Some(45));
        assert_eq!(parse_iso8601_duration_secs("PT2H"), Some(7200));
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
        assert_eq!(m2.duration_secs, Some(1234));

        // 3. Fallback to approxDurationMs
        let html_ms =
            r#"<html><body><script>var x = {"approxDurationMs":"65432"};</script></body></html>"#;
        let m3 = parse_youtube_watch_metadata(html_ms, &base);
        assert_eq!(m3.duration_secs, Some(65));
    }

    #[test]
    fn test_format_plain_text_description_html_escapes_and_linkifies() {
        let raw = "Watch more at https://example.com/path_(1).\nCode: a < b & c > d\n<script>alert(1)</script>\n\nPrivate http://127.0.0.1/admin ignored.";
        let formatted = format_plain_text_description_html(raw);
        assert!(formatted.contains(
            r#"<a href="https://example.com/path_(1)" rel="noopener noreferrer">https://example.com/path_(1)</a>."#
        ));
        assert!(formatted.contains("a &lt; b &amp; c &gt; d"));
        assert!(formatted.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assert!(!formatted.contains("<script>"));
        assert!(formatted.contains("<br>"));
        assert!(formatted.contains("</p><p>"));
        assert!(!formatted.contains("href=\"http://127.0.0.1"));
        assert!(formatted.contains("http://127.0.0.1/admin"));
    }

    #[test]
    fn test_non_youtube_blog_with_rel_me_youtube_channel_resolves_to_blog_rss() {
        let base = Url::parse("https://blog.example/").unwrap();
        let html = r#"<!DOCTYPE html><html><head>
            <link rel="me" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
            <meta property="og:url" content="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
            <link rel="alternate" type="application/rss+xml" title="Blog RSS" href="/feed.xml">
        </head><body><p>Hello</p></body></html>"#;

        let meta = discover_feed_metadata(html, &base);
        assert_eq!(meta.candidates.first().map(Url::as_str), Some("https://blog.example/feed.xml"));
        assert!(
            !meta.candidates.iter().any(is_youtube_feed_url),
            "rel=me YouTube link on a non-YouTube blog must not hijack RSS discovery: {:?}",
            meta.candidates
        );
        assert_eq!(meta.youtube_channel_id, None);
        assert_eq!(meta.youtube_channel_title, None);
    }

    #[test]
    fn test_discover_youtube_channel_title_from_channel_and_video_pages() {
        let chan_base = Url::parse("https://www.youtube.com/@3Blue1Brown").unwrap();
        let chan_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="3Blue1Brown">
            <link rel="canonical" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
            <script>var ytInitialData = {"metadata":{"channelMetadataRenderer":{"title":"3Blue1Brown","externalId":"UCYO_jab_esuFRV4b17AJtAw"}}};</script>
        </head><body></body></html>"#;
        let chan_meta = discover_feed_metadata(chan_html, &chan_base);
        assert_eq!(chan_meta.youtube_channel_title.as_deref(), Some("3Blue1Brown"));

        let og_only_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="Computerphile - YouTube">
            <link rel="canonical" href="https://www.youtube.com/channel/UC9-y-6csu5WGm29I7JiwpnA">
        </head><body></body></html>"#;
        let og_meta = discover_feed_metadata(og_only_html, &chan_base);
        assert_eq!(og_meta.youtube_channel_title.as_deref(), Some("Computerphile"));

        // Video watch page: MUST extract channel author, NEVER the video's og:title!
        let watch_base = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
        let watch_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="Never Gonna Give You Up">
            <script>var ytInitialPlayerResponse = {"videoDetails":{"videoId":"dQw4w9WgXcQ","title":"Never Gonna Give You Up","author":"Rick Astley","channelId":"UCuAXFkgsw1L7xaCfnd5JJOw"}};</script>
        </head><body></body></html>"#;
        let watch_meta = discover_feed_metadata(watch_html, &watch_base);
        assert_eq!(watch_meta.youtube_channel_title.as_deref(), Some("Rick Astley"));

        // Video watch page without JSON author falls back to <link itemprop="name"> and still never uses og:title
        let watch_no_author_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="Some Video Title">
            <script>var ytInitialPlayerResponse = {"videoDetails":{"videoId":"dQw4w9WgXcQ","channelId":"UCuAXFkgsw1L7xaCfnd5JJOw"}};</script>
        </head><body></body></html>"#;
        let watch_no_author = discover_feed_metadata(watch_no_author_html, &watch_base);
        assert_eq!(watch_no_author.youtube_channel_title, None);

        let watch_link_author_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="Some Video Title">
            <script>var ytInitialPlayerResponse = {"videoDetails":{"videoId":"dQw4w9WgXcQ","channelId":"UCuAXFkgsw1L7xaCfnd5JJOw"}};</script>
        </head><body>
            <span itemprop="author"><link itemprop="name" content="Systems Conf"></span>
        </body></html>"#;
        let watch_link_author = discover_feed_metadata(watch_link_author_html, &watch_base);
        assert_eq!(watch_link_author.youtube_channel_title.as_deref(), Some("Systems Conf"));

        // Consent/interstitial page without a discovered channel ID MUST return None (never "Before you continue to YouTube")
        let consent_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="Before you continue to YouTube">
            <title>Before you continue to YouTube</title>
        </head><body></body></html>"#;
        let consent_meta = discover_feed_metadata(consent_html, &chan_base);
        assert_eq!(consent_meta.youtube_channel_id, None);
        assert_eq!(consent_meta.youtube_channel_title, None);

        // Earlier generic <meta itemprop="name" content="YouTube"> must NOT shadow the real channel name,
        // and HTML entities / JSON unicode escapes must decode cleanly
        let meta_order_html = r#"<!DOCTYPE html><html><head>
            <meta itemprop="name" content="YouTube">
            <meta itemprop="name" content="Q&amp;A &#39;Live&#39; - YouTube">
            <link rel="canonical" href="https://www.youtube.com/channel/UC9-y-6csu5WGm29I7JiwpnA">
        </head><body></body></html>"#;
        let meta_order = discover_feed_metadata(meta_order_html, &chan_base);
        assert_eq!(meta_order.youtube_channel_title.as_deref(), Some("Q&A 'Live'"));

        let json_escape_html = r#"<!DOCTYPE html><html><head>
            <link rel="canonical" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
            <script>var ytInitialData = {"metadata":{"channelMetadataRenderer":{"title":"Ben \"Benny\" \u0026 Friends","externalId":"UCYO_jab_esuFRV4b17AJtAw"}}};</script>
        </head><body></body></html>"#;
        let json_escape_meta = discover_feed_metadata(json_escape_html, &chan_base);
        assert_eq!(
            json_escape_meta.youtube_channel_title.as_deref(),
            Some("Ben \"Benny\" & Friends")
        );
    }
}
