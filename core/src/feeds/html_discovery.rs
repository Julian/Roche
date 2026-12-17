use std::collections::HashSet;

use url::Url;

use super::{
    favicon::{
        RawFaviconCandidate, collect_link_favicon_candidate, collect_meta_favicon_candidate,
        rank_favicon_candidates, resolve_public_base_href,
    },
    youtube_html::{
        clean_youtube_channel_title, extract_channel_id_from_path_url,
        extract_feed_channel_id_from_href, extract_youtube_channel_id_from_tags,
        extract_youtube_channel_title_from_tags, order_youtube_discovery_candidates,
    },
};
use crate::{
    classify::is_direct_feed_url,
    html::{
        HtmlSanitizer,
        dom::{DomElement, DomNode, parse_html_document},
        policy::{META_CLEAN_CONTENT_TAGS, is_core_prose_block_tag_ignore_ascii_case},
    },
    html_escape::push_escaped_html,
    media_urls::{
        extract_youtube_channel_id, extract_youtube_playlist_id, extract_youtube_video_id,
        is_valid_youtube_channel_id, is_youtube_feed_url, is_youtube_host,
        resolve_and_validate_thumbnail_url, youtube_feed_url_for_channel_id,
    },
    url_guard::{parse_public_url, validate_public_url},
};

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
const SERVER_FALLBACK_FEED_PATHS: [&str; 6] =
    ["/feed.xml", "/rss.xml", "/atom.xml", "/index.xml", "/feed", "/rss"];

/// Discovered RSS/Atom/`YouTube` feed candidates, clean page title, site favicon URL, and
/// optional `YouTube` channel metadata from an HTML document.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct DiscoveredFeedMetadata {
    pub candidates: Vec<Url>,
    pub page_title: Option<String>,
    pub site_favicon_url: Option<String>,
    pub site_favicon_urls: Vec<String>,
    pub youtube_channel_id: Option<String>,
    pub youtube_channel_title: Option<String>,
    pub youtube_channel_avatar_url: Option<String>,
}

/// Converts a plain-text description into sanitized HTML paragraphs with `<br>` line breaks and
/// linkified public `http://` and `https://` URLs.
///
/// If the input already contains core block-level HTML markup (closing block tags such as `</p>`,
/// `</div>`, `</ul>`, `</pre>`, `</table>`, or `<br>` / `<br/>`), sanitizes it directly with
/// [`HtmlSanitizer::clean`] instead of double-wrapping it in `<p>`.
#[must_use]
pub fn format_plain_text_description_html(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if contains_block_html_tag(trimmed) {
        return HtmlSanitizer::clean(trimmed);
    }
    render_and_clean_plain_text_description(trimmed)
}

/// Converts a guaranteed plain-text description into sanitized HTML paragraphs.
///
/// Used for sources such as `YouTube` `<media:description>`: converts line breaks to `<br>`,
/// linkifies public `http://` / `https://` URLs, and always escapes angle-bracket markup even
/// when the text mentions tags like `<p>hello</p>`.
#[must_use]
pub fn format_strict_plain_text_description_html(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    render_and_clean_plain_text_description(trimmed)
}

fn render_and_clean_plain_text_description(trimmed: &str) -> String {
    let html = render_plain_text_description_html(trimmed);
    if html.is_empty() { String::new() } else { HtmlSanitizer::clean(&html) }
}

/// Discovers candidate feed URLs, page title, and optional `YouTube` channel metadata.
///
/// Parses the HTML document in a single `html5ever` DOM pass to extract RSS/Atom/`YouTube` feed
/// candidates, clean page title, and `YouTube` channel ID, title, and avatar URL.
#[must_use]
pub fn discover_feed_metadata(raw_html: &str, base_url: &Url) -> DiscoveredFeedMetadata {
    let is_yt = is_youtube_host(base_url.host_str());
    let is_yt_video = is_yt && extract_youtube_video_id(base_url).is_some();
    let is_yt_playlist = is_yt && extract_youtube_playlist_id(base_url.as_str()).is_some();
    let tags = collect_discovery_tags(raw_html, Some(base_url));

    let mut out = Vec::new();
    let mut seen = HashSet::new();
    let mut push_valid = |u: Url| {
        if !u.as_str().eq_ignore_ascii_case(base_url.as_str())
            && validate_public_url(&u).is_ok()
            && seen.insert(u.as_str().to_owned())
        {
            out.push(u);
        }
    };

    if is_yt {
        for u in order_youtube_discovery_candidates(raw_html, is_yt_video, &tags) {
            push_valid(u);
        }
    } else {
        for u in
            tags.server_alt_links.iter().cloned().chain(tags.server_anchor_links.iter().cloned())
        {
            push_valid(u);
        }
        for rel_path in SERVER_FALLBACK_FEED_PATHS {
            if let Ok(u) = base_url.join(rel_path) {
                push_valid(u);
            }
        }
        for u in tags.server_comment_alt_links.iter().cloned() {
            push_valid(u);
        }
    }

    out.truncate(8);

    let youtube_channel_id = out
        .iter()
        .filter(|u| is_youtube_feed_url(u))
        .find_map(|u| extract_youtube_channel_id(u.as_str()));
    let youtube_channel_title = if is_yt && !is_yt_playlist && youtube_channel_id.is_some() {
        extract_youtube_channel_title_from_tags(raw_html, is_yt_video, &tags)
    } else {
        None
    };
    let (page_title, youtube_channel_avatar_url) = (
        tags.citation_title.or(tags.raw_og_title).or(tags.html_title),
        if is_yt && !is_yt_video && !is_yt_playlist { tags.og_image_thumbnail } else { None },
    );
    let site_favicon_urls = rank_favicon_candidates(tags.favicon_candidates);
    let site_favicon_url = site_favicon_urls.first().cloned();

    DiscoveredFeedMetadata {
        candidates: out,
        page_title,
        site_favicon_url,
        site_favicon_urls,
        youtube_channel_id,
        youtube_channel_title,
        youtube_channel_avatar_url,
    }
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
    let is_video_page = parsed_base.as_ref().and_then(extract_youtube_video_id).is_some();
    let tags = collect_discovery_tags(raw_html, parsed_base.as_ref());
    let youtube_feed = extract_youtube_channel_id_from_tags(raw_html, is_video_page, &tags)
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

/// Builds common origin fallback RSS/Atom probe URLs (`/feed`, `/rss.xml`, `/atom.xml`, etc.) for
/// a validated public HTTP(S) page URL, rejecting private/loopback/tailnet/credentialed URLs.
#[must_use]
fn build_origin_fallback_feed_urls(base_url: &str) -> Vec<String> {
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

fn resolve_html_url(raw: &str, base: Option<&Url>) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    match Url::parse(trimmed) {
        Ok(url) => Some(url),
        Err(url::ParseError::RelativeUrlWithoutBase) => base?.join(trimmed).ok(),
        Err(_) => None,
    }
}

#[derive(Default)]
pub(super) struct DiscoveryTags {
    pub(super) primary_alternates: Vec<String>,
    pub(super) comment_alternates: Vec<String>,
    pub(super) anchor_feeds: Vec<String>,
    pub(super) server_alt_links: Vec<Url>,
    pub(super) server_comment_alt_links: Vec<Url>,
    pub(super) server_anchor_links: Vec<Url>,
    pub(super) yt_rss_links: Vec<Url>,
    pub(super) yt_canonical_links: Vec<Url>,
    pub(super) yt_meta_channel_ids: Vec<Url>,
    pub(super) yt_meta_identifiers: Vec<Url>,
    pub(super) yt_og_urls: Vec<Url>,
    pub(super) rss_alternate_channel_id: Option<String>,
    pub(super) canonical_channel_id: Option<String>,
    pub(super) meta_itemprop_channel_id: Option<String>,
    pub(super) meta_identifier_or_channel_id: Option<String>,
    pub(super) og_url_channel_id: Option<String>,
    pub(super) og_image_https: Option<String>,
    pub(super) og_image_thumbnail: Option<String>,
    pub(super) citation_title: Option<String>,
    pub(super) raw_og_title: Option<String>,
    pub(super) html_title: Option<String>,
    pub(super) og_title: Option<String>,
    pub(super) meta_itemprop_name: Option<String>,
    pub(super) meta_name_title: Option<String>,
    pub(super) author_link_name: Option<String>,
    pub(super) any_link_name: Option<String>,
    pub(super) favicon_candidates: Vec<RawFaviconCandidate>,
}

struct DiscoveryWalkState {
    effective_base: Option<Url>,
    is_yt_base: bool,
    saw_base_href: bool,
    favicon_order: usize,
    tags: DiscoveryTags,
}

pub(super) fn collect_discovery_tags(raw_html: &str, base_url: Option<&Url>) -> DiscoveryTags {
    let doc = parse_html_document(raw_html);
    let mut state = DiscoveryWalkState {
        effective_base: base_url.cloned(),
        is_yt_base: base_url.is_some_and(|u| is_youtube_host(u.host_str())),
        saw_base_href: false,
        favicon_order: 0,
        tags: DiscoveryTags::default(),
    };
    walk_discovery_nodes(&doc.nodes, false, &mut state);
    state.tags
}

fn walk_discovery_nodes(nodes: &[DomNode], inside_author: bool, state: &mut DiscoveryWalkState) {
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
            "title" if state.tags.html_title.is_none() => {
                let clean = crate::math::normalize_plain_text(&el.plain_text());
                if !clean.is_empty() {
                    state.tags.html_title = Some(clean);
                }
            }
            "base" => {
                // HTML5 specifies only the first `<base href>` element sets the document base URL.
                if !state.saw_base_href
                    && let Some(href) = el.attr("href")
                {
                    state.saw_base_href = true;
                    if let Some(resolved) =
                        resolve_public_base_href(href, state.effective_base.as_ref())
                    {
                        state.effective_base = Some(resolved);
                    }
                }
            }
            "link" => {
                let fav_order = state.favicon_order;
                state.favicon_order += 1;
                collect_link_favicon_candidate(
                    el,
                    state.effective_base.as_ref(),
                    fav_order,
                    &mut state.tags.favicon_candidates,
                );
                handle_link_element(
                    el,
                    state.effective_base.as_ref(),
                    state.is_yt_base,
                    inside_author,
                    &mut state.tags,
                );
            }
            "meta" => {
                let fav_order = state.favicon_order;
                state.favicon_order += 1;
                collect_meta_favicon_candidate(
                    el,
                    state.effective_base.as_ref(),
                    fav_order,
                    &mut state.tags.favicon_candidates,
                );
                handle_meta_element(el, state.effective_base.as_ref(), &mut state.tags);
            }
            "a" => {
                handle_anchor_element(el, state.effective_base.as_ref(), &mut state.tags);
            }
            _ => {}
        }

        if !el.children.is_empty() {
            walk_discovery_nodes(&el.children, child_inside_author, state);
        }
    }
}

fn handle_link_element(
    el: &DomElement,
    base: Option<&Url>,
    is_yt_base: bool,
    inside_author: bool,
    out: &mut DiscoveryTags,
) {
    if el.attr("itemprop").is_some_and(|v| v.trim().eq_ignore_ascii_case("name"))
        && let Some(content) = el.attr("content")
        && let Some(clean) = clean_youtube_channel_title(content)
    {
        if inside_author && out.author_link_name.is_none() {
            out.author_link_name = Some(clean.clone());
        }
        if out.any_link_name.is_none() {
            out.any_link_name = Some(clean);
        }
    }

    let Some(raw_href) = el.attr("href") else {
        return;
    };
    let Some(resolved) = resolve_html_url(raw_href, base) else {
        return;
    };

    let rel_raw = el.attr("rel").unwrap_or("");
    let mut has_alternate = false;
    let mut has_feed = false;
    let mut has_canonical = false;
    for tok in rel_raw.split_whitespace() {
        if tok.eq_ignore_ascii_case("alternate") {
            has_alternate = true;
        } else if tok.eq_ignore_ascii_case("feed") {
            has_feed = true;
        } else if tok.eq_ignore_ascii_case("canonical") {
            has_canonical = true;
        }
    }

    let is_itemprop_url = el.attr("itemprop").is_some_and(|p| p.trim().eq_ignore_ascii_case("url"));
    let raw_type = el.attr("type").unwrap_or("");
    let mime_lower = raw_type.to_ascii_lowercase();
    let mime_essence = mime_lower.split(';').next().unwrap_or("").trim();

    if has_canonical && out.canonical_channel_id.is_none() {
        out.canonical_channel_id = extract_channel_id_from_path_url(resolved.as_str());
    }

    if has_alternate
        && out.rss_alternate_channel_id.is_none()
        && matches!(mime_essence, "application/rss+xml" | "application/atom+xml")
    {
        out.rss_alternate_channel_id = extract_feed_channel_id_from_href(resolved.as_str());
    }

    let is_server_feed_mime = mime_lower.contains("rss")
        || mime_lower.contains("atom")
        || mime_lower.contains("rdf")
        || mime_essence == "application/xml"
        || mime_essence == "text/xml";

    if is_yt_base
        && let Some(cid) = extract_youtube_channel_id(resolved.as_str())
        && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
    {
        if (has_alternate && (is_server_feed_mime || is_youtube_feed_url(&resolved)))
            || (!has_canonical && !is_itemprop_url && is_youtube_feed_url(&resolved))
        {
            out.yt_rss_links.push(yt_url);
        } else {
            out.yt_canonical_links.push(yt_url);
        }
    } else if has_alternate || has_feed {
        let path_lower = resolved.path().to_ascii_lowercase();
        let url_lower = resolved.as_str().to_ascii_lowercase();
        let title_lower = el.attr("title").unwrap_or("").to_ascii_lowercase();
        if is_youtube_feed_url(&resolved) {
            out.server_alt_links.push(resolved.clone());
        } else if is_server_feed_mime
            && !mime_lower.contains("oembed")
            && !mime_lower.contains("opensearch")
        {
            let is_comments = path_lower.contains("/comments/feed")
                || path_lower.contains("/feeds/comments/")
                || url_lower.contains("comments-rss")
                || title_lower.contains("comments");
            if is_comments {
                out.server_comment_alt_links.push(resolved.clone());
            } else {
                out.server_alt_links.push(resolved.clone());
            }
        }
    }

    if (has_alternate || has_feed) && FEED_LINK_MIME_TYPES.contains(&mime_essence) {
        let title_lower = el.attr("title").unwrap_or("").to_ascii_lowercase();
        let resolved_str = resolved.to_string();
        let is_comments = resolved_str.to_ascii_lowercase().contains("comments/feed")
            || title_lower.contains("comments");
        if is_comments {
            out.comment_alternates.push(resolved_str);
        } else {
            out.primary_alternates.push(resolved_str);
        }
    }
}

fn handle_meta_element(el: &DomElement, base: Option<&Url>, out: &mut DiscoveryTags) {
    let Some(content) = el.attr("content") else {
        return;
    };
    let trimmed = content.trim();
    if trimmed.is_empty() {
        return;
    }

    for (attr, raw_key) in &el.attrs {
        let key = raw_key.trim();
        if key.is_empty() {
            continue;
        }
        if attr.eq_ignore_ascii_case("itemprop") {
            handle_itemprop_meta_attr(key, trimmed, out);
        } else if attr.eq_ignore_ascii_case("property") || attr.eq_ignore_ascii_case("name") {
            handle_named_meta_attr(attr, key, trimmed, base, out);
        }
    }
}

fn handle_itemprop_meta_attr(key: &str, trimmed: &str, out: &mut DiscoveryTags) {
    if key.eq_ignore_ascii_case("channelId") {
        if let Some(cid) = extract_youtube_channel_id(trimmed)
            && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
        {
            out.yt_meta_channel_ids.push(yt_url);
        }
        if is_valid_youtube_channel_id(trimmed) {
            if out.meta_itemprop_channel_id.is_none() {
                out.meta_itemprop_channel_id = Some(trimmed.to_owned());
            }
            if out.meta_identifier_or_channel_id.is_none() {
                out.meta_identifier_or_channel_id = Some(trimmed.to_owned());
            }
        }
    } else if key.eq_ignore_ascii_case("identifier") {
        if let Some(cid) = extract_youtube_channel_id(trimmed)
            && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
        {
            out.yt_meta_identifiers.push(yt_url);
        }
        if out.meta_identifier_or_channel_id.is_none() && is_valid_youtube_channel_id(trimmed) {
            out.meta_identifier_or_channel_id = Some(trimmed.to_owned());
        }
    } else if key.eq_ignore_ascii_case("name")
        && out.meta_itemprop_name.is_none()
        && let Some(clean) = clean_youtube_channel_title(trimmed)
    {
        out.meta_itemprop_name = Some(clean);
    }
}

fn handle_named_meta_attr(
    attr: &str,
    key: &str,
    trimmed: &str,
    base: Option<&Url>,
    out: &mut DiscoveryTags,
) {
    if key.eq_ignore_ascii_case("og:url") {
        let resolved = resolve_html_url(trimmed, base);
        let candidate = resolved.as_ref().map_or(trimmed, Url::as_str);
        if let Some(cid) = extract_youtube_channel_id(candidate)
            && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
        {
            out.yt_og_urls.push(yt_url);
        }
        if out.og_url_channel_id.is_none() {
            out.og_url_channel_id = extract_channel_id_from_path_url(candidate).or_else(|| {
                extract_youtube_channel_id(candidate).filter(|_| candidate.contains("/channel/"))
            });
        }
    } else if key.eq_ignore_ascii_case("og:image") {
        if let Some(thumb) = resolve_and_validate_thumbnail_url(trimmed, base) {
            let prefer_over_existing = out.og_image_thumbnail.as_deref().is_none_or(|existing| {
                !existing.starts_with("https://") && thumb.starts_with("https://")
            });
            if prefer_over_existing {
                out.og_image_thumbnail = Some(thumb);
            }
        }
        if out.og_image_https.is_none()
            && let Some(resolved) = resolve_html_url(trimmed, base)
            && validate_public_url(&resolved).is_ok()
            && resolved.scheme() == "https"
        {
            out.og_image_https = Some(resolved.into());
        }
    } else if key.eq_ignore_ascii_case("citation_title") {
        if out.citation_title.is_none() {
            let clean = crate::math::normalize_plain_text(trimmed);
            if !clean.is_empty() {
                out.citation_title = Some(clean);
            }
        }
    } else if key.eq_ignore_ascii_case("og:title") {
        if out.raw_og_title.is_none() {
            let clean = crate::math::normalize_plain_text(trimmed);
            if !clean.is_empty() {
                out.raw_og_title = Some(clean);
            }
        }
        if out.og_title.is_none()
            && let Some(clean) = clean_youtube_channel_title(trimmed)
        {
            out.og_title = Some(clean);
        }
    } else if attr.eq_ignore_ascii_case("name")
        && key.eq_ignore_ascii_case("title")
        && out.meta_name_title.is_none()
        && let Some(clean) = clean_youtube_channel_title(trimmed)
    {
        out.meta_name_title = Some(clean);
    }
}

fn handle_anchor_element(el: &DomElement, base: Option<&Url>, out: &mut DiscoveryTags) {
    let Some(raw_href) = el.attr("href") else {
        return;
    };
    let Some(resolved) = resolve_html_url(raw_href, base) else {
        return;
    };
    let resolved_str = resolved.as_str();
    if is_direct_feed_url(resolved_str) {
        out.anchor_feeds.push(resolved_str.to_owned());
    }
    let path = resolved.path().to_ascii_lowercase();
    let trimmed_path = path.trim_end_matches('/');
    let has_rss_ext =
        std::path::Path::new(&path).extension().is_some_and(|ext| ext.eq_ignore_ascii_case("rss"));
    let looks_like_feed = is_direct_feed_url(resolved_str)
        || has_rss_ext
        || path.ends_with("/rss.xml")
        || path.ends_with("/atom.xml")
        || path.ends_with("/feed.xml")
        || path.ends_with("/index.xml")
        || trimmed_path.ends_with("/feed")
        || trimmed_path.ends_with("/rss")
        || trimmed_path.ends_with("/atom");
    let is_comments = path.contains("/comments/feed")
        || path.contains("/feeds/comments/")
        || resolved_str.to_ascii_lowercase().contains("comments-rss");
    if looks_like_feed && !is_comments {
        out.server_anchor_links.push(resolved);
    }
}

fn contains_block_html_tag(text: &str) -> bool {
    let bytes = text.as_bytes();
    let mut pos = 0usize;
    while let Some(rel) = memchr::memchr(b'<', &bytes[pos..]) {
        let lt = pos + rel;
        let mut i = lt + 1;
        let is_closing = i < bytes.len() && bytes[i] == b'/';
        if is_closing {
            i += 1;
        }
        let name_start = i;
        while i < bytes.len() && bytes[i].is_ascii_alphanumeric() {
            i += 1;
        }
        let name = &text[name_start..i];
        if !name.is_empty() {
            if is_closing {
                if is_core_prose_block_tag_ignore_ascii_case(name) {
                    let mut j = i;
                    while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                        j += 1;
                    }
                    if j < bytes.len() && bytes[j] == b'>' {
                        return true;
                    }
                }
            } else if name.eq_ignore_ascii_case("br") {
                let mut j = i;
                while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                    j += 1;
                }
                if j < bytes.len() && bytes[j] == b'/' {
                    j += 1;
                }
                if j < bytes.len() && bytes[j] == b'>' {
                    return true;
                }
            }
        }
        pos = lt + 1;
    }
    false
}

fn render_plain_text_description_html(trimmed: &str) -> String {
    let normalized = trimmed.replace("\r\n", "\n").replace('\r', "\n");
    let paragraphs = split_blank_line_paragraphs(&normalized);
    if paragraphs.is_empty() {
        return String::new();
    }

    let mut out = String::with_capacity(normalized.len() + paragraphs.len() * 16);
    for paragraph in &paragraphs {
        out.push_str("<p>");
        for (l_idx, line) in paragraph.split('\n').enumerate() {
            if l_idx > 0 {
                out.push_str("<br>");
            }
            push_escaped_and_linkified_line(&mut out, line);
        }
        out.push_str("</p>");
    }
    out
}

fn split_blank_line_paragraphs(normalized: &str) -> Vec<String> {
    let mut paragraphs = Vec::new();
    let mut current_lines: Vec<&str> = Vec::new();
    for line in normalized.split('\n') {
        if line.trim().is_empty() {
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

fn trim_trailing_url_punctuation(raw: &str) -> &str {
    // Pre-compute excess unmatched closing delimiters in one O(N) pass so stripping trailing
    // `)` / `]` / `}` runs in O(N) total time (open delimiters are never stripped from the right).
    let mut excess_paren: isize = 0;
    let mut excess_bracket: isize = 0;
    let mut excess_brace: isize = 0;
    for &b in raw.as_bytes() {
        match b {
            b'(' => excess_paren -= 1,
            b')' => excess_paren += 1,
            b'[' => excess_bracket -= 1,
            b']' => excess_bracket += 1,
            b'{' => excess_brace -= 1,
            b'}' => excess_brace += 1,
            _ => {}
        }
    }

    let mut end = raw.len();
    while end > 0 {
        let ch = raw[..end].chars().next_back().unwrap_or(' ');
        let should_strip = match ch {
            '.' | ',' | ';' | ':' | '!' | '?' => true,
            ')' if excess_paren > 0 => {
                excess_paren -= 1;
                true
            }
            ']' if excess_bracket > 0 => {
                excess_bracket -= 1;
                true
            }
            '}' if excess_brace > 0 => {
                excess_brace -= 1;
                true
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
            push_escaped_html(out, rest);
            break;
        };
        if rel_start > 0 {
            push_escaped_html(out, &rest[..rel_start]);
        }
        let url_start = cursor + rel_start;
        let url_slice = &line[url_start..];
        let raw_len = url_slice
            .find(|ch: char| ch.is_whitespace() || matches!(ch, '<' | '>' | '"' | '\''))
            .unwrap_or(url_slice.len());
        let raw_url = &url_slice[..raw_len];
        let clean_url = trim_trailing_url_punctuation(raw_url);
        let suffix = &raw_url[clean_url.len()..];

        if !clean_url.is_empty() && parse_public_url(clean_url).is_ok() {
            out.push_str("<a href=\"");
            push_escaped_html(out, clean_url);
            out.push_str("\">");
            push_escaped_html(out, clean_url);
            out.push_str("</a>");
        } else {
            push_escaped_html(out, clean_url);
        }
        if !suffix.is_empty() {
            push_escaped_html(out, suffix);
        }
        cursor = url_start + raw_len;
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::xml_util::decode_html_entities;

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
    fn test_format_plain_text_description_html_paragraphs_links_and_block_sanitization() {
        let input =
            "First line\nSecond line https://example.com/a.\n\nThird line http://127.0.0.1/bad";
        let html = format_plain_text_description_html(input);
        assert_eq!(
            html,
            "<p>First line<br>Second line <a href=\"https://example.com/a\" rel=\"noopener noreferrer\">https://example.com/a</a>.</p><p>Third line http://127.0.0.1/bad</p>"
        );

        let existing = "<p>Already <b>HTML</b></p>";
        assert_eq!(format_plain_text_description_html(existing), existing);
        // Existing block HTML is still sanitized (script stripped, safe tags preserved).
        assert_eq!(
            format_plain_text_description_html("<p>Safe</p><script>alert(1)</script>"),
            "<p>Safe</p>"
        );
        // Unclosed `<p` without `>` or `< p >` with space after `<` is plain text, not HTML.
        assert_eq!(
            format_plain_text_description_html("compare a <p and b"),
            "<p>compare a &lt;p and b</p>"
        );
        assert_eq!(
            format_plain_text_description_html("math: x < p && y > z"),
            "<p>math: x &lt; p &amp;&amp; y &gt; z</p>"
        );
        // Plain-text generics (`Option<P>`) and CLI/prose placeholders (`<address>`, `<header>`,
        // `<main>`, `<summary>`, `<form>`) must be treated as plain text, not raw HTML.
        assert_eq!(
            format_plain_text_description_html("Implement Option<P>\n\nDocs: https://example.com"),
            "<p>Implement Option&lt;P&gt;</p><p>Docs: <a href=\"https://example.com/\" rel=\"noopener noreferrer\">https://example.com</a></p>"
        );
        assert_eq!(
            format_plain_text_description_html(
                "Usage: mytool <address> <header> <main> <summary> <form>\nhttps://example.com"
            ),
            "<p>Usage: mytool &lt;address&gt; &lt;header&gt; &lt;main&gt; &lt;summary&gt; &lt;form&gt;<br><a href=\"https://example.com/\" rel=\"noopener noreferrer\">https://example.com</a></p>"
        );
        // Explicit `<br>` / `<br/>` / `<br />` and closing block tags are sanitized as HTML.
        assert_eq!(
            format_plain_text_description_html("Line 1<br />Line 2<script>bad()</script>"),
            "Line 1<br>Line 2"
        );
        // Strict plain-text mode escapes even explicit `<p>hello</p>` markup (e.g. YouTube
        // coding tutorial `<media:description>`).
        assert_eq!(
            format_strict_plain_text_description_html(
                "HTML tutorial: write <p>hello</p>\nhttps://example.com"
            ),
            "<p>HTML tutorial: write &lt;p&gt;hello&lt;/p&gt;<br><a href=\"https://example.com/\" rel=\"noopener noreferrer\">https://example.com</a></p>"
        );
        assert_eq!(format_plain_text_description_html("   "), "");
        assert_eq!(format_strict_plain_text_description_html("   "), "");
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
    fn test_adversarial_linear_time_linkifier() {
        // Linkifier with 10,000 URLs and 20,000 trailing unmatched parens runs in linear time.
        let many_urls = "https://a.co ".repeat(10_000);
        let linked = format_plain_text_description_html(&many_urls);
        assert!(linked.starts_with("<p><a href=\"https://a.co/\" rel=\"noopener noreferrer\">"));

        let trailing_parens = format!("https://a.co/{}", ")".repeat(20_000));
        let linked_parens = format_plain_text_description_html(&trailing_parens);
        assert!(linked_parens.starts_with(
            "<p><a href=\"https://a.co/\" rel=\"noopener noreferrer\">https://a.co/</a>)))"
        ));
        assert_eq!(
            trim_trailing_url_punctuation(
                "https://en.wikipedia.org/wiki/Rust_(programming_language))"
            ),
            "https://en.wikipedia.org/wiki/Rust_(programming_language)"
        );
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

    #[test]
    fn test_discover_feed_metadata_extracts_clean_page_title_and_guards_playlists() {
        // 1. Page title priority: citation_title > og:title > <title> (skipping <svg><title>)
        let blog_base = Url::parse("https://blog.example.org/").unwrap();
        let html_title_only = r#"<!DOCTYPE html><html><head>
            <svg><title>Icon Title</title></svg>
            <title>  Systems   Notes  </title>
            <link rel="feed" type="application/rss+xml" href="/index.xml">
        </head><body></body></html>"#;
        let meta1 = discover_feed_metadata(html_title_only, &blog_base);
        assert_eq!(meta1.page_title.as_deref(), Some("Systems Notes"));
        assert_eq!(
            meta1.candidates.first().map(Url::as_str),
            Some("https://blog.example.org/index.xml")
        );

        let html_og_and_citation = r#"<!DOCTYPE html><html><head>
            <title>Wrapper — Journal</title>
            <meta property="og:title" content="OG Paper Title">
            <meta name="citation_title" content="Canonical Citation Title">
        </head><body></body></html>"#;
        let meta2 = discover_feed_metadata(html_og_and_citation, &blog_base);
        assert_eq!(meta2.page_title.as_deref(), Some("Canonical Citation Title"));

        let html_og_over_title = r#"<!DOCTYPE html><html><head>
            <title>Post — Blog</title>
            <meta property="og:title" content="Clean Post Title">
        </head><body></body></html>"#;
        let meta3 = discover_feed_metadata(html_og_over_title, &blog_base);
        assert_eq!(meta3.page_title.as_deref(), Some("Clean Post Title"));

        // 2. YouTube playlist page must not leak first video og:image as channel avatar
        let playlist_base =
            Url::parse("https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab")
                .unwrap();
        let playlist_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:title" content="Essence of linear algebra - YouTube">
            <meta property="og:image" content="https://i.ytimg.com/vi/fNk_zzaMoSs/maxresdefault.jpg">
            <link rel="canonical" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
        </head><body></body></html>"#;
        let playlist_meta = discover_feed_metadata(playlist_html, &playlist_base);
        assert_eq!(playlist_meta.youtube_channel_avatar_url, None);
        assert_eq!(playlist_meta.youtube_channel_title, None);

        // 3. Base URL itself is never echoed back as a fallback candidate
        let feed_html_base = Url::parse("https://blog.example.org/feed.xml").unwrap();
        let feed_meta =
            discover_feed_metadata("<html><body>Not XML</body></html>", &feed_html_base);
        assert!(
            !feed_meta.candidates.iter().any(|u| u.as_str() == "https://blog.example.org/feed.xml")
        );

        // 4. Comment alternates (by title or query) never hijack primary feed, and .atom anchors work
        let comments_html = r#"<!DOCTYPE html><html><head>
            <link rel="alternate" type="application/rss+xml" title="Blog » Comments Feed" href="/?feed=comments-rss2">
            <link rel="alternate" type="application/rss+xml" title="Blog Posts" href="/?feed=rss2">
        </head><body><a href="/posts.atom">Atom</a></body></html>"#;
        let comments_meta = discover_feed_metadata(comments_html, &blog_base);
        assert_eq!(
            comments_meta.candidates.first().map(Url::as_str),
            Some("https://blog.example.org/?feed=rss2")
        );
        assert!(
            comments_meta
                .candidates
                .iter()
                .any(|u| u.as_str() == "https://blog.example.org/posts.atom")
        );

        // 5. Valid HTTPS raster og:image beats earlier HTTP og:image, while HTTPS .svg is rejected
        let yt_chan_base = Url::parse("https://www.youtube.com/@ChannelHttps").unwrap();
        let yt_avatar_html = r#"<!DOCTYPE html><html><head>
            <meta property="og:image" content="http://yt3.googleusercontent.com/insecure.jpg">
            <meta property="og:image" content="https://yt3.googleusercontent.com/icon.svg">
            <meta property="og:image" content="https://yt3.googleusercontent.com/secure.jpg">
            <link rel="canonical" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
        </head><body></body></html>"#;
        let yt_avatar_meta = discover_feed_metadata(yt_avatar_html, &yt_chan_base);
        assert_eq!(
            yt_avatar_meta.youtube_channel_avatar_url.as_deref(),
            Some("https://yt3.googleusercontent.com/secure.jpg")
        );

        // 6. YouTube video page extracts externalChannelId JSON fallback
        let yt_watch_base = Url::parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ").unwrap();
        let yt_ext_html = r#"<html><body><script>var x = {"externalChannelId":"UCuAXFkgsw1L7xaCfnd5JJOw"};</script></body></html>"#;
        let yt_ext_meta = discover_feed_metadata(yt_ext_html, &yt_watch_base);
        assert_eq!(yt_ext_meta.youtube_channel_id.as_deref(), Some("UCuAXFkgsw1L7xaCfnd5JJOw"));

        // 7. Discovery page titles strip HTML tags and decode entities
        let html_meta = discover_feed_metadata(
            r#"<html><head><meta property="og:title" content="&lt;i&gt;Nature&lt;/i&gt; &amp;mdash; News"></head></html>"#,
            &blog_base,
        );
        assert_eq!(html_meta.page_title.as_deref(), Some("Nature — News"));
    }
}
