use std::collections::HashMap;

use url::Url;

use super::{
    favicon::{
        RawFaviconCandidate, collect_link_favicon_candidate, collect_meta_favicon_candidate,
        rank_favicon_candidates, resolve_public_base_href,
    },
    subscription_url::{
        FeedSubscriptionSchemeKind, is_feed_subscription_wrapper_url,
        unwrap_feed_subscription_url_with_kind,
    },
    youtube_html::{
        clean_youtube_channel_title, extract_youtube_channel_title_from_tags,
        order_youtube_discovery_candidates,
    },
};
use crate::{
    classify::{
        is_direct_feed_url, is_disallowed_json_api_path, is_non_feed_json_filename,
        is_podcast_feed_url,
    },
    html::{
        HtmlSanitizer,
        dom::{DomElement, DomNode, parse_html_document, walk_elements},
        policy::{META_CLEAN_CONTENT_TAGS, is_core_prose_block_tag_ignore_ascii_case},
    },
    html_escape::push_escaped_html,
    media_urls::{
        extract_youtube_channel_id, extract_youtube_playlist_id, extract_youtube_video_id,
        is_youtube_feed_url, is_youtube_host, resolve_and_validate_thumbnail_url,
        youtube_feed_url_for_channel_id,
    },
    url_guard::{parse_public_url, resolve_url_against_base, validate_public_url},
};

const FALLBACK_FEED_PATHS: [&str; 6] =
    ["/feed.xml", "/rss.xml", "/atom.xml", "/index.xml", "/feed", "/rss"];

/// Discovered RSS/Atom/`YouTube` feed candidates, clean page title, site favicon URL, and
/// optional `YouTube` channel metadata from an HTML document.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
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

const PODCAST_PAGE_HOST_SUFFIXES: [&str; 19] = [
    ".blubrry.net",
    ".blubrry.com",
    ".libsyn.com",
    ".simplecast.com",
    ".transistor.fm",
    ".buzzsprout.com",
    ".podbean.com",
    ".captivate.fm",
    ".fireside.fm",
    ".megaphone.fm",
    ".spreaker.com",
    ".acast.com",
    ".anchor.fm",
    ".redcircle.com",
    ".castos.com",
    ".podigee.io",
    ".omny.fm",
    ".art19.com",
    ".pinecast.com",
];

fn normalize_host_for_compare(url: &Url) -> Option<String> {
    let raw = url.host_str()?.trim_end_matches('.').to_ascii_lowercase();
    let stripped = raw.strip_prefix("www.").unwrap_or(&raw);
    (!stripped.is_empty()).then(|| stripped.to_owned())
}

fn same_site_host(a: &Url, b: &Url) -> bool {
    matches!(
        (normalize_host_for_compare(a), normalize_host_for_compare(b)),
        (Some(ha), Some(hb)) if ha == hb
    )
}

fn is_podcast_hosting_domain(base_url: &Url) -> bool {
    let Some(raw_host) = base_url.host_str() else {
        return false;
    };
    let host = raw_host.trim_end_matches('.').to_ascii_lowercase();
    PODCAST_PAGE_HOST_SUFFIXES.iter().any(|suffix| host == suffix[1..] || host.ends_with(suffix))
}

fn is_subscribe_or_podcast_segment(seg: &str) -> bool {
    seg == "subscribe"
        || seg.starts_with("subscribe-")
        || seg.ends_with("-subscribe")
        || seg == "podcast"
        || seg == "podcasts"
        || seg == "listen"
}

fn is_dedicated_podcast_or_subscribe_path(path: &str) -> bool {
    let segments: Vec<String> =
        path.split('/').filter(|s| !s.is_empty()).map(str::to_ascii_lowercase).collect();
    match segments.as_slice() {
        [only] => is_subscribe_or_podcast_segment(only),
        [first, second] => {
            is_subscribe_or_podcast_segment(first) && is_subscribe_or_podcast_segment(second)
        }
        _ => false,
    }
}

fn looks_like_podcast_or_subscribe_page(base_url: &Url) -> bool {
    is_podcast_hosting_domain(base_url) || is_dedicated_podcast_or_subscribe_path(base_url.path())
}

fn discovery_candidate_dedup_key(url: &Url) -> String {
    let host = url.host_str().unwrap_or("").trim_end_matches('.').to_ascii_lowercase();
    let port = url.port().map_or_else(String::new, |p| format!(":{p}"));
    let path = url.path().trim_end_matches('/');
    let query = url.query().map_or_else(String::new, |q| format!("?{q}"));
    format!("{host}{port}{path}{query}")
}

fn is_comments_feed_url(url: &Url, title_lower: Option<&str>) -> bool {
    let path_lower = url.path().trim_end_matches('/').to_ascii_lowercase();
    let url_lower = url.as_str().to_ascii_lowercase();
    path_lower.contains("/comments/feed")
        || path_lower.contains("/feeds/comments/")
        || path_lower.ends_with("/feed/comments")
        || path_lower.contains("/feed/comments/")
        || url_lower.contains("comments-rss")
        || title_lower.is_some_and(|t| t.contains("comments"))
}

fn resolve_and_unwrap_candidate_href(
    raw_href: &str,
    base: Option<&Url>,
) -> Option<(Url, Option<FeedSubscriptionSchemeKind>)> {
    let trimmed = raw_href.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Some((unwrapped, kind)) = unwrap_feed_subscription_url_with_kind(trimmed) {
        let parsed = Url::parse(&unwrapped).ok()?;
        return Some((parsed, Some(kind)));
    }
    let resolved = resolve_html_url(trimmed, base)?;
    if let Some((unwrapped, kind)) = unwrap_feed_subscription_url_with_kind(resolved.as_str()) {
        let parsed = Url::parse(&unwrapped).ok()?;
        return Some((parsed, Some(kind)));
    }
    Some((resolved, None))
}

fn collect_ranked_feed_candidates(
    raw_html: &str,
    base_url: &Url,
    is_yt: bool,
    is_yt_video: bool,
    tags: &DiscoveryTags,
) -> Vec<Url> {
    let mut out: Vec<Url> = Vec::new();
    let mut index_by_key: HashMap<String, usize> = HashMap::new();
    let base_key = discovery_candidate_dedup_key(base_url);
    let mut push_valid = |mut u: Url| {
        u.set_fragment(None);
        if u.as_str().eq_ignore_ascii_case(base_url.as_str())
            || is_feed_subscription_wrapper_url(&u)
            || validate_public_url(&u).is_err()
        {
            return;
        }
        let key = discovery_candidate_dedup_key(&u);
        if key == base_key {
            return;
        }
        if let Some(&existing_idx) = index_by_key.get(&key) {
            if out[existing_idx].scheme() == "http"
                && u.scheme() == "https"
                && out[existing_idx].port().is_none()
                && u.port().is_none()
            {
                out[existing_idx] = u;
            }
            return;
        }
        index_by_key.insert(key, out.len());
        out.push(u);
    };

    if is_yt {
        for u in order_youtube_discovery_candidates(raw_html, is_yt_video, tags) {
            push_valid(u);
        }
    } else if looks_like_podcast_or_subscribe_page(base_url) {
        let is_podcast_host = is_podcast_hosting_domain(base_url);
        for u in &tags.podcast_alt_links {
            push_valid(u.clone());
        }
        let mut deferred_podcast_anchors = Vec::new();
        for cand in &tags.podcast_anchor_links {
            if cand.from_subscription_wrapper
                || same_site_host(&cand.url, base_url)
                || is_podcast_host
            {
                push_valid(cand.url.clone());
            } else {
                deferred_podcast_anchors.push(cand.url.clone());
            }
        }
        for u in &tags.alt_links {
            push_valid(u.clone());
        }
        push_json_feed_candidates(tags, &mut push_valid);
        for u in deferred_podcast_anchors {
            push_valid(u);
        }
        for u in &tags.anchor_links {
            push_valid(u.clone());
        }
        push_fallback_and_comment_candidates(base_url, &tags.comment_alt_links, &mut push_valid);
    } else {
        for u in &tags.alt_links {
            push_valid(u.clone());
        }
        for u in &tags.podcast_alt_links {
            push_valid(u.clone());
        }
        push_json_feed_candidates(tags, &mut push_valid);
        for same_site in [true, false] {
            for u in tags.anchor_links.iter().filter(|u| same_site_host(u, base_url) == same_site) {
                push_valid(u.clone());
            }
            for cand in tags
                .podcast_anchor_links
                .iter()
                .filter(|cand| same_site_host(&cand.url, base_url) == same_site)
            {
                push_valid(cand.url.clone());
            }
        }
        push_fallback_and_comment_candidates(base_url, &tags.comment_alt_links, &mut push_valid);
    }

    out.truncate(8);
    out
}

fn push_json_feed_candidates(tags: &DiscoveryTags, push_valid: &mut impl FnMut(Url)) {
    for u in &tags.json_feed_alt_links {
        push_valid(u.clone());
    }
    for u in &tags.json_alt_links {
        push_valid(u.clone());
    }
}

fn push_fallback_and_comment_candidates(
    base_url: &Url,
    comment_alt_links: &[Url],
    push_valid: &mut impl FnMut(Url),
) {
    for rel_path in FALLBACK_FEED_PATHS {
        if let Ok(u) = base_url.join(rel_path) {
            push_valid(u);
        }
    }
    for u in comment_alt_links {
        push_valid(u.clone());
    }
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
    let out = collect_ranked_feed_candidates(raw_html, base_url, is_yt, is_yt_video, &tags);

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
        if is_yt && !is_yt_video && !is_yt_playlist {
            tags.og_image_thumbnail.filter(|u| u.starts_with("https://"))
        } else {
            None
        },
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

fn resolve_html_url(raw: &str, base: Option<&Url>) -> Option<Url> {
    resolve_url_against_base(raw, base)
}

pub(super) struct PodcastAnchorCandidate {
    pub(super) url: Url,
    pub(super) from_subscription_wrapper: bool,
}

#[derive(Default)]
pub(super) struct DiscoveryTags {
    pub(super) podcast_alt_links: Vec<Url>,
    pub(super) alt_links: Vec<Url>,
    pub(super) json_feed_alt_links: Vec<Url>,
    pub(super) json_alt_links: Vec<Url>,
    pub(super) comment_alt_links: Vec<Url>,
    pub(super) podcast_anchor_links: Vec<PodcastAnchorCandidate>,
    pub(super) anchor_links: Vec<Url>,
    pub(super) yt_rss_links: Vec<Url>,
    pub(super) yt_canonical_links: Vec<Url>,
    pub(super) yt_meta_channel_ids: Vec<Url>,
    pub(super) yt_meta_identifiers: Vec<Url>,
    pub(super) yt_og_urls: Vec<Url>,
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
    let Some((resolved, wrapper_kind)) = resolve_and_unwrap_candidate_href(raw_href, base) else {
        return;
    };
    if is_feed_subscription_wrapper_url(&resolved) {
        return;
    }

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

    let is_xml_feed_mime = mime_lower.contains("rss")
        || mime_lower.contains("atom")
        || mime_lower.contains("rdf")
        || mime_essence == "application/xml"
        || mime_essence == "text/xml";
    let is_explicit_json_feed_mime = mime_essence == "application/feed+json";
    let is_heuristic_json_mime = (has_alternate || has_feed) && mime_essence == "application/json";
    let is_non_feed_discovery_mime =
        mime_lower.contains("oembed") || mime_lower.contains("opensearch");

    if is_yt_base
        && let Some(cid) = extract_youtube_channel_id(resolved.as_str())
        && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
    {
        if (has_alternate && (is_xml_feed_mime || is_youtube_feed_url(&resolved)))
            || (!has_canonical && !is_itemprop_url && is_youtube_feed_url(&resolved))
        {
            out.yt_rss_links.push(yt_url);
        } else {
            out.yt_canonical_links.push(yt_url);
        }
    } else if has_alternate || has_feed {
        let title_lower = el.attr("title").unwrap_or("").to_ascii_lowercase();
        if is_youtube_feed_url(&resolved) {
            out.alt_links.push(resolved);
        } else if (is_xml_feed_mime || wrapper_kind.is_some()) && !is_non_feed_discovery_mime {
            if is_comments_feed_url(&resolved, Some(&title_lower)) {
                out.comment_alt_links.push(resolved);
            } else if wrapper_kind == Some(FeedSubscriptionSchemeKind::Podcast)
                || is_podcast_feed_url(&resolved)
            {
                out.podcast_alt_links.push(resolved);
            } else {
                out.alt_links.push(resolved);
            }
        } else if is_explicit_json_feed_mime && !is_non_feed_discovery_mime {
            if is_comments_feed_url(&resolved, Some(&title_lower)) {
                out.comment_alt_links.push(resolved);
            } else {
                out.json_feed_alt_links.push(resolved);
            }
        } else if is_heuristic_json_mime
            && !is_non_feed_discovery_mime
            && is_heuristic_json_feed_alternate(&resolved, &title_lower)
        {
            if is_comments_feed_url(&resolved, Some(&title_lower)) {
                out.comment_alt_links.push(resolved);
            } else {
                out.json_alt_links.push(resolved);
            }
        }
    }
}

fn title_has_feed_word_token(title_lower: &str) -> bool {
    title_lower.split(|c: char| !c.is_ascii_alphanumeric()).any(|tok| {
        matches!(
            tok,
            "feed" | "feeds" | "jsonfeed" | "rss" | "atom" | "podcast" | "podcasts" | "syndication"
        )
    })
}

fn is_heuristic_json_feed_alternate(url: &Url, title_lower: &str) -> bool {
    let clean_path = url.path().trim_end_matches('/').to_ascii_lowercase();
    if is_disallowed_json_api_path(&clean_path)
        || clean_path.contains("/oembed")
        || is_non_feed_json_filename(&clean_path)
    {
        return false;
    }
    if is_direct_feed_url(url.as_str()) {
        return true;
    }
    title_has_feed_word_token(title_lower)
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
    } else if key.eq_ignore_ascii_case("identifier") {
        if let Some(cid) = extract_youtube_channel_id(trimmed)
            && let Ok(yt_url) = youtube_feed_url_for_channel_id(&cid)
        {
            out.yt_meta_identifiers.push(yt_url);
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
    let Some((resolved, wrapper_kind)) = resolve_and_unwrap_candidate_href(raw_href, base) else {
        return;
    };
    if is_feed_subscription_wrapper_url(&resolved) || is_comments_feed_url(&resolved, None) {
        return;
    }
    if wrapper_kind == Some(FeedSubscriptionSchemeKind::Podcast) || is_podcast_feed_url(&resolved) {
        out.podcast_anchor_links.push(PodcastAnchorCandidate {
            url: resolved,
            from_subscription_wrapper: wrapper_kind == Some(FeedSubscriptionSchemeKind::Podcast),
        });
    } else if wrapper_kind == Some(FeedSubscriptionSchemeKind::GenericFeed)
        || is_direct_feed_url(resolved.as_str())
    {
        out.anchor_links.push(resolved);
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
        let clean_url = crate::url_guard::trim_trailing_url_punctuation(raw_url);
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

const MAX_APPLE_PODCAST_ID_DIGITS: usize = 20;

fn extract_overcast_itunes_id_from_url(url: &Url) -> Option<String> {
    let host = url.host_str()?.trim().trim_end_matches('.').to_ascii_lowercase();
    if !matches!(host.as_str(), "overcast.fm" | "www.overcast.fm") {
        return None;
    }
    let first_seg = url.path().split('/').find(|s| !s.is_empty())?;
    let prefix = first_seg.get(..6)?;
    if !prefix.eq_ignore_ascii_case("itunes") {
        return None;
    }
    let digits = first_seg.get(6..)?;
    let valid = !digits.is_empty()
        && digits.len() <= MAX_APPLE_PODCAST_ID_DIGITS
        && digits.bytes().all(|b| b.is_ascii_digit())
        && digits.bytes().any(|b| b != b'0');
    valid.then(|| digits.to_owned())
}

/// Extracts an Overcast `/itunes<digits>` show ID from `<a>` or `<link>` `href` attributes.
///
/// Uses the `html5ever` DOM parser, ignoring `<script>`, `<style>`, `<template>`, HTML comments,
/// and non-`href` attributes such as `data-href`.
#[must_use]
pub fn extract_overcast_itunes_id_from_html(raw_html: &str, base_url: &Url) -> Option<String> {
    let doc = parse_html_document(raw_html);
    let mut found = None;
    walk_elements(&doc.nodes, &["script", "style", "template"], &mut |el| {
        if !matches!(el.tag.as_str(), "a" | "link") {
            return true;
        }
        let Some(raw_href) = el.attr("href").map(str::trim).filter(|s| !s.is_empty()) else {
            return true;
        };
        if let Ok(resolved) = base_url.join(raw_href)
            && let Some(apple_id) = extract_overcast_itunes_id_from_url(&resolved)
        {
            found = Some(apple_id);
            return false;
        }
        true
    });
    found
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::{url_guard::trim_trailing_url_punctuation, xml_util::decode_html_entities};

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
    fn test_discover_feed_metadata_enforces_ssrf_and_first_base_href() {
        for blocked in [
            "http://127.0.0.1:8080/page",
            "https://user:pass@169.254.169.254/",
            "https://nas.tail123.ts.net/blog",
        ] {
            let base = Url::parse(blocked).unwrap();
            assert_eq!(
                discover_feed_metadata("<html></html>", &base).candidates,
                Vec::<Url>::new()
            );
        }

        let public_base = Url::parse("https://blog.example.com/posts/1").unwrap();
        assert_eq!(
            discover_feed_metadata("<html></html>", &public_base)
                .candidates
                .first()
                .map(Url::as_str),
            Some("https://blog.example.com/feed.xml")
        );

        // Per HTML5 only the first `<base href>` sets document base.
        let html = r#"<html><head>
            <base href="https://first.example.com/">
            <base href="https://second.example.com/">
            <link rel="alternate" type="application/atom+xml" href="feed.xml">
        </head></html>"#;
        let origin = Url::parse("https://origin.example.com/").unwrap();
        let discovered = discover_feed_metadata(html, &origin);
        assert_eq!(
            discovered.candidates.first().map(Url::as_str),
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
    fn test_discover_feed_metadata_priorities() {
        let html = r#"<!DOCTYPE html><html><head>
            <link rel="alternate" type="application/rss+xml" title="Comments Feed" href="/comments/feed/">
            <link rel="alternate" type="application/atom+xml" title="Main Feed" href="/atom.xml">
        </head><body>
            <a href="/blog/rss.xml">RSS</a>
        </body></html>"#;
        let base = Url::parse("https://blog.example.com/posts/").unwrap();
        let candidates: Vec<String> =
            discover_feed_metadata(html, &base).candidates.into_iter().map(String::from).collect();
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

    #[test]
    fn test_discover_podcast_subscribe_page_unwraps_dedups_and_ranks_ahead_of_wp_blog_feed() {
        // Real-world Blubrry PowerPress / WordPress podcast subscribe page:
        // generic `<link rel="alternate" href=".../feed/">` mentions "Podcast" in the site title,
        // while subscribe buttons link subscribeonandroid.com, pcast://, http://, and /feed/podcast/.
        let base =
            Url::parse("https://oxfordacademic.blubrry.net/subscribe-to-the-vsi-podcast/").unwrap();
        let html = r#"<!DOCTYPE html><html><head>
            <title>Subscribe to the VSI Podcast</title>
            <link rel="alternate" type="application/rss+xml"
                  title="Very Short Introductions Podcast » Feed"
                  href="https://oxfordacademic.blubrry.net/feed/">
            <link rel="alternate" type="application/rss+xml"
                  title="Very Short Introductions Podcast » Comments Feed"
                  href="https://oxfordacademic.blubrry.net/comments/feed/">
        </head><body>
            <a href="http://oxfordacademic.blubrry.net/feed/podcast">HTTP RSS</a>
            <a href="https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/">Subscribe on Android</a>
            <a href="pcast://oxfordacademic.blubrry.net/feed/podcast/">Apple Podcasts</a>
            <a href="https://oxfordacademic.blubrry.net/feed/podcast/">RSS</a>
            <a href="https://subscribeonandroid.com/">Empty Wrapper</a>
            <a href="https://subscribeonandroid.com/127.0.0.1/feed/podcast/">SSRF Wrapper</a>
            <a href="pcast://user:pass@evil.example.com/feed.xml">Creds Wrapper</a>
        </body></html>"#;

        let meta = discover_feed_metadata(html, &base);
        let urls: Vec<&str> = meta.candidates.iter().map(Url::as_str).collect();
        assert_eq!(
            urls.first().copied(),
            Some("https://oxfordacademic.blubrry.net/feed/podcast/"),
            "explicit podcast feed must rank #1 and upgrade HTTP duplicate to HTTPS: {urls:?}"
        );
        assert_eq!(
            urls.iter().filter(|u| u.contains("/feed/podcast")).count(),
            1,
            "duplicate subscribe buttons must collapse to one candidate: {urls:?}"
        );
        assert!(urls.contains(&"https://oxfordacademic.blubrry.net/feed/"));
        assert!(!urls.iter().any(|u| u.contains("subscribeonandroid.com")));
        assert!(!urls.iter().any(|u| u.contains("127.0.0.1")));
        assert!(!urls.iter().any(|u| u.contains("user:pass")));

        // External podcast host behind WordPress subscribe page also outranks generic `/feed/`
        let ext_base = Url::parse("https://myshow.example.com/subscribe/").unwrap();
        let ext_html = r#"<!DOCTYPE html><html><head>
            <link rel="alternate" type="application/rss+xml" title="My Show » Feed" href="/feed/">
        </head><body>
            <a href="//subscribeonandroid.com/feeds.simplecast.com/abc123">Android</a>
            <a href="itpc://feeds.simplecast.com/abc123">Apple</a>
            <a href="feed:https://myshow.example.com/blog/rss.xml">Blog Feed</a>
        </body></html>"#;
        let ext_meta = discover_feed_metadata(ext_html, &ext_base);
        assert_eq!(
            ext_meta.candidates.first().map(Url::as_str),
            Some("https://feeds.simplecast.com/abc123")
        );
        assert!(
            ext_meta
                .candidates
                .iter()
                .any(|u| u.as_str() == "https://myshow.example.com/blog/rss.xml")
        );

        // Standard blog article mentioning a friend's third-party podcast feed MUST keep
        // the blog's own `<link rel="alternate">` at #1!
        let blog_post = Url::parse("https://blog.example.com/2026/05/my-notes/").unwrap();
        let blog_html = r#"<!DOCTYPE html><html><head>
            <title>Weekly Notes</title>
            <link rel="alternate" type="application/atom+xml" title="My Blog" href="/atom.xml">
        </head><body>
            <p>Check out <a href="https://feeds.megaphone.fm/friends-show">this show</a>.</p>
        </body></html>"#;
        let blog_meta = discover_feed_metadata(blog_html, &blog_post);
        assert_eq!(
            blog_meta.candidates.first().map(Url::as_str),
            Some("https://blog.example.com/atom.xml")
        );
    }

    #[test]
    fn test_blog_discovery_not_hijacked_by_body_or_footer_podcast_links() {
        // 1. Blog post mentioning third-party pcast:// and subscribeonandroid.com links in body
        let post_url = Url::parse("https://blog.example.com/posts/show-notes/").unwrap();
        let post_with_wrappers = r#"<!DOCTYPE html><html><head>
            <title>Show Notes</title>
            <link rel="alternate" type="application/atom+xml" title="Blog" href="/atom.xml">
        </head><body>
            <a href="pcast://other.example.org/feed.xml">Apple</a>
            <a href="https://subscribeonandroid.com/other.example.org/feed.xml">Android</a>
        </body></html>"#;
        assert_eq!(
            discover_feed_metadata(post_with_wrappers, &post_url)
                .candidates
                .first()
                .map(Url::as_str),
            Some("https://blog.example.com/atom.xml")
        );

        // 2. Dated blog post titled "My Favorite Podcasts" linking a third-party podcast feed
        let dated_url =
            Url::parse("https://blog.example.com/2026/05/my-favorite-podcasts/").unwrap();
        let favorite_podcasts_html = r#"<!DOCTYPE html><html><head>
            <title>My Favorite Podcasts</title>
            <link rel="alternate" type="application/rss+xml" title="Blog RSS" href="/rss.xml">
        </head><body>
            <a href="https://feeds.megaphone.fm/friends-show">Listen</a>
        </body></html>"#;
        assert_eq!(
            discover_feed_metadata(favorite_podcasts_html, &dated_url)
                .candidates
                .first()
                .map(Url::as_str),
            Some("https://blog.example.com/rss.xml")
        );

        // 3. Blog homepage with primary `<link rel="alternate" href="/feed/">` and secondary
        //    footer `<a href="/feed/podcast/">` + secondary `<link rel="alternate" href="/feed/podcast/">`
        let blog_home = Url::parse("https://blog.example.com/").unwrap();
        let blog_with_footer_pod = r#"<!DOCTYPE html><html><head>
            <title>My Engineering Blog</title>
            <link rel="alternate" type="application/rss+xml" title="Blog Feed" href="/feed/">
            <link rel="alternate" type="application/rss+xml" title="Bonus Podcast" href="/feed/podcast/">
        </head><body>
            <footer><a href="/feed/podcast/">Podcast RSS</a></footer>
        </body></html>"#;
        let home_candidates = discover_feed_metadata(blog_with_footer_pod, &blog_home).candidates;
        assert_eq!(
            home_candidates.first().map(Url::as_str),
            Some("https://blog.example.com/feed/")
        );
        assert!(
            home_candidates.iter().any(|u| u.as_str() == "https://blog.example.com/feed/podcast/")
        );

        // 4. Minimal custom-domain podcast page with NO `<link rel="alternate">` still ranks
        //    its podcast anchor #1.
        let minimal_pod = Url::parse("https://mypod.example.com/").unwrap();
        let minimal_html = r#"<!DOCTYPE html><html><head><title>My Pod</title></head>
            <body><a href="/feed/podcast/">Subscribe RSS</a></body></html>"#;
        assert_eq!(
            discover_feed_metadata(minimal_html, &minimal_pod).candidates.first().map(Url::as_str),
            Some("https://mypod.example.com/feed/podcast/")
        );

        // 5. Blog with NO `<link rel="alternate">` that links its own `<a href="/feed.xml">RSS</a>`
        //    and mentions third-party podcasts in the article body must rank its own feed #1.
        let no_alt_post = Url::parse("https://blog.example.com/posts/listening-list/").unwrap();
        let no_alt_html = r#"<!DOCTYPE html><html><head><title>Listening List</title></head>
            <body>
                <article>
                    <p>Check out <a href="https://feeds.megaphone.fm/friends-show">Megaphone</a>,
                    <a href="pcast://other.example.org/feed.xml">Apple</a>, and
                    <a href="https://subscribeonandroid.com/other.example.org/feed.xml">Android</a>.</p>
                </article>
                <footer><a href="/feed.xml">RSS</a></footer>
            </body></html>"#;
        let no_alt_candidates = discover_feed_metadata(no_alt_html, &no_alt_post).candidates;
        assert_eq!(
            no_alt_candidates.first().map(Url::as_str),
            Some("https://blog.example.com/feed.xml")
        );
    }

    #[test]
    fn test_discover_json_feed_links_and_ignore_wp_json_and_api_endpoints() {
        let base = Url::parse("https://blog.example.org/").unwrap();

        // 1. Explicit `application/feed+json` is discovered as primary candidate
        let json_only = r#"<!DOCTYPE html><html><head>
            <title>JSON Blog</title>
            <link rel="alternate" type="application/feed+json; charset=utf-8" title="JSON Blog" href="/feed.json">
        </head><body></body></html>"#;
        let meta1 = discover_feed_metadata(json_only, &base);
        assert_eq!(
            meta1.candidates.first().map(Url::as_str),
            Some("https://blog.example.org/feed.json")
        );

        // 2. WordPress REST API `wp-json`, oEmbed JSON, and generic API/manifest JSON links are IGNORED
        let wp_html = r#"<!DOCTYPE html><html><head>
            <title>WP Site</title>
            <link rel="alternate" title="JSON" type="application/json" href="https://blog.example.org/wp-json/wp/v2/posts/123">
            <link rel="alternate" title="JSON Feed" type="application/json" href="https://blog.example.org/wp-json/wp/v2/posts">
            <link rel="alternate" type="application/json+oembed" href="https://blog.example.org/wp-json/oembed/1.0/embed">
            <link rel="alternate" type="application/json" href="https://blog.example.org/api/v1/posts.json">
            <link rel="alternate" type="application/json" title="Manifest Feed" href="https://blog.example.org/manifest.json">
            <link rel="alternate" type="application/rss+xml" title="Blog RSS" href="/feed/">
        </head><body></body></html>"#;
        let wp_meta = discover_feed_metadata(wp_html, &base);
        let wp_urls: Vec<&str> = wp_meta.candidates.iter().map(Url::as_str).collect();
        assert_eq!(wp_urls.first().copied(), Some("https://blog.example.org/feed/"));
        assert!(!wp_urls.iter().any(|u| u.contains("wp-json")), "must ignore wp-json: {wp_urls:?}");
        assert!(!wp_urls.iter().any(|u| u.contains("/api/")), "must ignore /api/: {wp_urls:?}");
        assert!(
            !wp_urls.iter().any(|u| u.contains("manifest.json")),
            "must ignore manifest.json: {wp_urls:?}"
        );

        // 3. Explicit RSS/Atom XML ranks ahead of `application/feed+json` and heuristic
        //    `application/json` (even when JSON links appear first or point to `/podcast.json`)
        let mixed_html = r#"<!DOCTYPE html><html><head>
            <link rel="alternate" type="application/json" title="Podcast JSON" href="/podcast.json">
            <link rel="alternate" type="application/json" title="JSON Feed" href="/custom-json-endpoint">
            <link rel="alternate" type="application/feed+json" title="Explicit JSON Feed" href="/feed.json">
            <link rel="alternate" type="application/rss+xml" title="RSS Feed" href="/rss.xml">
        </head><body></body></html>"#;
        let mixed_meta = discover_feed_metadata(mixed_html, &base);
        let mixed_urls: Vec<&str> = mixed_meta.candidates.iter().map(Url::as_str).collect();
        assert_eq!(mixed_urls.first().copied(), Some("https://blog.example.org/rss.xml"));
        assert_eq!(mixed_urls.get(1).copied(), Some("https://blog.example.org/feed.json"));
        assert_eq!(mixed_urls.get(2).copied(), Some("https://blog.example.org/podcast.json"));
        assert_eq!(
            mixed_urls.get(3).copied(),
            Some("https://blog.example.org/custom-json-endpoint")
        );

        // 4. JSON Feed 1.0 `type="application/json"` with rel="feed" or rel="alternate" as sole feed ranks #1
        let v10_only = r#"<!DOCTYPE html><html><head>
            <link rel="feed" type="application/json" href="/feeds/json">
        </head><body></body></html>"#;
        assert_eq!(
            discover_feed_metadata(v10_only, &base).candidates.first().map(Url::as_str),
            Some("https://blog.example.org/feeds/json")
        );

        // 5. Hugo `/index.json`, Shopify `.json`, and substring title traps ("User Feedback",
        //    "Anatomy of a Compiler") MUST NOT be mistaken for JSON Feeds
        let false_positive_html = r#"<!DOCTYPE html><html><head>
            <link rel="alternate" type="application/json" href="/index.json">
            <link rel="alternate" type="application/json" title="User Feedback" href="/feedback.json">
            <link rel="alternate" type="application/json" title="Anatomy of a Compiler" href="/anatomy.json">
            <link rel="alternate" type="application/json" href="/products/shirt.json">
        </head><body></body></html>"#;
        let fp_urls: Vec<String> = discover_feed_metadata(false_positive_html, &base)
            .candidates
            .into_iter()
            .map(String::from)
            .collect();
        for excluded in ["/index.json", "/feedback.json", "/anatomy.json", "/products/shirt.json"] {
            assert!(
                !fp_urls.iter().any(|u| u.ends_with(excluded)),
                "must not treat {excluded} as JSON feed: {fp_urls:?}"
            );
        }
    }

    #[test]
    fn test_discover_live_oxford_blubrry_vsi_subscribe_page_ranks_slug_channel_first_and_dedups() {
        let base =
            Url::parse("https://oxfordacademic.blubrry.net/subscribe-to-the-vsi-podcast/").unwrap();
        let html = r#"<!DOCTYPE html><html><head>
            <title>Subscribe to the VSI Podcast — Oxford Academic</title>
            <link rel="alternate" type="application/rss+xml"
                  title="Oxford Academic » Feed"
                  href="https://oxfordacademic.blubrry.net/feed/">
            <link rel="alternate" type="application/rss+xml"
                  title="Oxford Academic » Comments Feed"
                  href="https://oxfordacademic.blubrry.net/comments/feed/">
            <link rel="alternate" type="application/json"
                  href="https://oxfordacademic.blubrry.net/wp-json/wp/v2/pages/123">
        </head><body>
            <main>
                <article>
                    <h1>Subscribe to the Very Short Introductions Podcast</h1>
                    <a href="https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/">Subscribe on Android</a>
                    <a href="https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8">Google Podcasts</a>
                    <a href="https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/">RSS Feed</a>
                    <a href="https://podcasts.google.com/feed/">Broken Empty Google Podcasts</a>
                    <a href="https://podcasts.google.com/feed/!!!">Broken Invalid Google Podcasts</a>
                    <a href="https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9mZWVkLnhtbA">SSRF Google Podcasts</a>
                </article>
            </main>
            <aside class="sidebar">
                <a href="https://oxfordacademic.blubrry.net/feed/podcast/">Oxford Academic All Podcasts RSS</a>
                <a href="https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/">Subscribe on Android (All)</a>
            </aside>
        </body></html>"#;

        let meta = discover_feed_metadata(html, &base);
        let urls: Vec<&str> = meta.candidates.iter().map(Url::as_str).collect();
        let expected_vsi =
            "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/";
        let expected_sidebar = "https://oxfordacademic.blubrry.net/feed/podcast/";
        assert_eq!(
            urls.first().copied(),
            Some(expected_vsi),
            "VSI PowerPress channel must rank #1 ahead of sidebar /feed/podcast/ and /feed/: {urls:?}"
        );
        assert_eq!(
            urls.iter().filter(|&&u| u == expected_vsi).count(),
            1,
            "subscribeonandroid, podcasts.google.com, and direct VSI link must deduplicate: {urls:?}"
        );
        assert_eq!(
            urls.get(1).copied(),
            Some(expected_sidebar),
            "sidebar /feed/podcast/ should appear once after primary channel: {urls:?}"
        );
        assert_eq!(
            urls.iter().filter(|&&u| u == expected_sidebar).count(),
            1,
            "sidebar direct + subscribeonandroid links must deduplicate: {urls:?}"
        );
        assert!(urls.contains(&"https://oxfordacademic.blubrry.net/feed/"));
        assert!(!urls.iter().any(|u| u.contains("podcasts.google.com")));
        assert!(!urls.iter().any(|u| u.contains("subscribeonandroid.com")));
        assert!(!urls.iter().any(|u| u.contains("127.0.0.1")));
        assert!(!urls.iter().any(|u| u.contains("wp-json")));
    }

    #[test]
    fn extract_overcast_itunes_id_uses_html5_dom_and_ignores_traps() {
        let base = Url::parse("https://overcast.fm/+AbCdEf").unwrap();

        // Ignores <script> containing `<` comparison, HTML comments, and `data-href`
        let tricky = r#"<!DOCTYPE html><html><head>
            <script>if (a < b) { location.href = "/itunes111111"; }</script>
            <!-- <a href="/itunes222222">commented</a> -->
        </head><body>
            <a data-href="/itunes999999" href="/about">Not real</a>
            <a title="1 > 0" href="/itunes123456/show">Real Show</a>
        </body></html>"#;
        assert_eq!(extract_overcast_itunes_id_from_html(tricky, &base).as_deref(), Some("123456"));

        // Supports unquoted href attributes and rejects non-overcast hosts & all-zero IDs
        let unquoted = r#"<html><body>
            <a href="https://evil.example.com/itunes777">Evil</a>
            <a href="/itunes0000">Zeros</a>
            <a href=/itunes987654>Unquoted</a>
        </body></html>"#;
        assert_eq!(
            extract_overcast_itunes_id_from_html(unquoted, &base).as_deref(),
            Some("987654")
        );
    }
}
