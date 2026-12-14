// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::{
    boards::{
        DiscussionLink, extract_discussions_from_metadata_json, extract_discussions_with_hn_ids,
        extract_hn_item_id, merge_discussion_lists, merge_discussions_into_metadata_json,
        merge_discussions_json_array_strings,
    },
    classify::{
        extract_host_title, has_pdf_magic_header, infer_content_type_str, infer_feed_type_str,
        is_arxiv_paper_url_str, is_arxiv_url_str, is_direct_audio_url_str, is_direct_feed_url,
        is_direct_video_url_str, is_likely_feed_url, is_youtube_feed_url_str, is_youtube_url_str,
    },
    crdt::{
        extract_entry_edited_hlc, is_entry_user_edited, merge_entry_metadata_json_str,
        stamp_entry_edited_hlc,
    },
    domain::EntryKind,
    external_links::{
        external_identifier_display_label as core_external_identifier_display_label,
        external_identifier_url_for_kind, sanitize_youtube_music_token,
        strip_youtube_playlist_prefix, validate_branded_https_url_for_scheme,
    },
    feeds::{
        clean_non_placeholder_title, is_placeholder_feed_title, is_sync_placeholder_feed_title,
        is_url_placeholder_feed_title, resolve_subscribed_feed_title,
    },
    identity::{canonicalize_sync_url, canonicalize_url_match_key},
    media_urls::{
        canonical_arxiv_abstract_url_str, canonicalize_youtube_web_url,
        extract_all_image_urls_from_html, extract_arxiv_id, extract_first_image_url_from_html,
        extract_youtube_channel_path_id, extract_youtube_feed_channel_id,
        extract_youtube_playlist_id_lenient, extract_youtube_video_id_str, is_valid_arxiv_id,
        is_valid_youtube_channel_id, is_valid_youtube_handle, is_valid_youtube_playlist_id,
        is_valid_youtube_video_id, is_youtube_channel_or_feed, is_youtube_channel_page_url,
    },
    url_guard::{
        ParsedUrlParts, decode_percent_utf8, extract_clean_domain, extract_query_param,
        is_allowed_public_port, is_emoji_image_url, is_global_ip_bytes, is_loopback_host,
        is_non_thumbnail_url_str, is_public_host, is_public_ip_str, is_syncable_item_url,
        is_tailnet_only_host, is_tailscale_cgnat_ipv4, is_tailscale_host_or_ip,
        is_tailscale_ip_bytes, is_tailscale_ula_bytes, parse_hierarchical_url, parse_public_url,
        resolve_article_image_url, resolve_fallback_favicon_url, resolve_origin_favicon_url,
    },
};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiParsedUrl {
    pub scheme: String,
    pub user_info: Option<String>,
    pub host: String,
    pub port: Option<u16>,
    pub path: String,
    pub query: Option<String>,
    pub fragment: Option<String>,
}

impl From<ParsedUrlParts> for FfiParsedUrl {
    fn from(parts: ParsedUrlParts) -> Self {
        Self {
            scheme: parts.scheme,
            user_info: parts.user_info,
            host: parts.host,
            port: parts.port,
            path: parts.path,
            query: parts.query,
            fragment: parts.fragment,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiDiscussionLink {
    pub source: String,
    pub url: String,
    pub external_id: Option<String>,
    pub label: Option<String>,
}

impl From<DiscussionLink> for FfiDiscussionLink {
    fn from(link: DiscussionLink) -> Self {
        Self {
            source: link.source,
            url: link.url,
            external_id: link.external_id,
            label: link.label,
        }
    }
}

impl From<FfiDiscussionLink> for DiscussionLink {
    fn from(link: FfiDiscussionLink) -> Self {
        Self {
            source: link.source,
            url: link.url,
            external_id: link.external_id,
            label: link.label,
        }
    }
}

// --- URL canonicalization, parsing, query helpers, and match keys ---

#[uniffi::export]
#[must_use]
pub fn url_canonicalize_sync(raw: String) -> String {
    canonicalize_sync_url(&raw)
}

#[uniffi::export]
#[must_use]
pub fn url_parse(raw: String) -> Option<FfiParsedUrl> {
    parse_hierarchical_url(&raw).map(FfiParsedUrl::from)
}

#[uniffi::export]
#[must_use]
pub fn url_canonicalize_match_key(raw: String) -> Option<String> {
    canonicalize_url_match_key(&raw)
}

#[uniffi::export]
#[must_use]
pub fn url_decode_percent_utf8(input: String) -> String {
    decode_percent_utf8(&input)
}

#[uniffi::export]
#[must_use]
pub fn url_extract_query_param(raw_query: String, key: String) -> Option<String> {
    extract_query_param(&raw_query, &key)
}

// --- SSRF, IP, loopback, and Tailscale validation ---

#[uniffi::export]
#[must_use]
pub const fn url_is_allowed_public_port(port: u16) -> bool {
    is_allowed_public_port(port)
}

#[uniffi::export]
#[must_use]
pub fn url_is_syncable_public(raw_url: String) -> bool {
    parse_public_url(&raw_url).is_ok()
}

#[uniffi::export]
#[must_use]
pub fn url_sanitize_public_http(raw_url: String) -> Option<String> {
    parse_public_url(&raw_url).ok().map(String::from)
}

#[uniffi::export]
#[must_use]
pub fn url_is_syncable_item(raw_url: String) -> bool {
    is_syncable_item_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_public_host(raw_host: String) -> bool {
    is_public_host(&raw_host)
}

#[uniffi::export]
#[must_use]
pub fn url_is_public_ip_str(raw_ip: String) -> bool {
    is_public_ip_str(&raw_ip)
}

#[uniffi::export]
#[must_use]
pub fn url_is_public_ip_bytes(bytes: Vec<u8>) -> bool {
    is_global_ip_bytes(&bytes)
}

#[uniffi::export]
#[must_use]
pub fn url_is_loopback_host(raw_host: String, allow_emulator_loopback: bool) -> bool {
    is_loopback_host(&raw_host, allow_emulator_loopback)
}

#[uniffi::export]
#[must_use]
pub fn url_is_tailscale_cgnat_ipv4(raw_host: String) -> bool {
    is_tailscale_cgnat_ipv4(&raw_host)
}

#[uniffi::export]
#[must_use]
pub fn url_is_tailnet_only_host(raw_host: String) -> bool {
    is_tailnet_only_host(&raw_host)
}

#[uniffi::export]
#[must_use]
pub fn url_is_tailscale_host_or_ip(raw_host: String) -> bool {
    is_tailscale_host_or_ip(&raw_host)
}

#[uniffi::export]
#[must_use]
pub fn url_is_tailscale_ip_bytes(bytes: Vec<u8>) -> bool {
    is_tailscale_ip_bytes(&bytes)
}

#[uniffi::export]
#[must_use]
pub fn url_is_tailscale_ula_bytes(bytes: Vec<u8>) -> bool {
    is_tailscale_ula_bytes(&bytes)
}

// --- URL classification, YouTube, arXiv, and PDF magic ---

#[uniffi::export]
#[must_use]
pub fn url_has_pdf_magic_header(bytes: Vec<u8>, max_leading_offset: u32) -> bool {
    let offset = usize::try_from(max_leading_offset).unwrap_or(usize::MAX);
    has_pdf_magic_header(&bytes, offset)
}

#[uniffi::export]
#[must_use]
pub fn url_is_youtube_channel_id(value: String) -> bool {
    is_valid_youtube_channel_id(value.trim())
}

#[uniffi::export]
#[must_use]
pub fn url_is_bare_youtube_handle(value: String) -> bool {
    is_valid_youtube_handle(value.trim())
}

#[uniffi::export]
#[must_use]
pub fn url_canonicalize_youtube_web(raw_url: String) -> String {
    canonicalize_youtube_web_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_extract_youtube_feed_channel_id(raw_url: String) -> Option<String> {
    extract_youtube_feed_channel_id(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_youtube_channel_page(raw_url: String) -> bool {
    is_youtube_channel_page_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_extract_youtube_channel_id(raw_input: String, match_path_only: bool) -> Option<String> {
    extract_youtube_channel_path_id(&raw_input, match_path_only)
}

#[uniffi::export]
#[must_use]
pub fn url_is_valid_youtube_playlist_id(candidate: String) -> bool {
    is_valid_youtube_playlist_id(&candidate)
}

#[uniffi::export]
#[must_use]
pub fn url_extract_youtube_playlist_id(raw_url: String) -> Option<String> {
    extract_youtube_playlist_id_lenient(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_youtube_channel_or_feed(raw_input: String) -> bool {
    is_youtube_channel_or_feed(&raw_input)
}

#[uniffi::export]
#[must_use]
pub fn url_is_arxiv(raw_url: String) -> bool {
    is_arxiv_url_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_arxiv_paper(raw_url: String) -> bool {
    is_arxiv_paper_url_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_youtube(raw_url: String) -> bool {
    is_youtube_url_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_youtube_feed(raw_url: String) -> bool {
    is_youtube_feed_url_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_valid_youtube_video_id(candidate: String) -> bool {
    is_valid_youtube_video_id(&candidate)
}

#[uniffi::export]
#[must_use]
pub fn url_extract_youtube_video_id(raw_url: String) -> Option<String> {
    extract_youtube_video_id_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_direct_feed(raw_url: String) -> bool {
    is_direct_feed_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_likely_feed(raw_url: String) -> bool {
    is_likely_feed_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_infer_feed_type(raw_url: String) -> String {
    infer_feed_type_str(&raw_url).as_str().to_owned()
}

#[uniffi::export]
#[must_use]
pub fn url_is_direct_audio(raw_url: String) -> bool {
    is_direct_audio_url_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_direct_video(raw_url: String) -> bool {
    is_direct_video_url_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_infer_content_type(raw_url: String) -> String {
    infer_content_type_str(&raw_url).as_str().to_owned()
}

#[uniffi::export]
#[must_use]
pub fn url_extract_host_title(raw_url: String) -> String {
    extract_host_title(&raw_url)
}

// --- Domains, favicons, thumbnails, and HTML image extraction ---

#[uniffi::export]
#[must_use]
pub fn url_extract_clean_domain(raw_url: String) -> String {
    extract_clean_domain(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_resolve_origin_favicon(raw_url: String) -> Option<String> {
    resolve_origin_favicon_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_resolve_fallback_favicon(raw_url: String) -> Option<String> {
    resolve_fallback_favicon_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_emoji_image(raw_url: String) -> bool {
    is_emoji_image_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_non_thumbnail(raw_url: String) -> bool {
    is_non_thumbnail_url_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_resolve_article_image(raw_url: String, base_url: Option<String>) -> Option<String> {
    resolve_article_image_url(&raw_url, base_url.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn url_extract_first_image_from_html(html: String, base_url: Option<String>) -> Option<String> {
    extract_first_image_url_from_html(&html, base_url.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn url_extract_all_images_from_html(html: String, base_url: Option<String>) -> Vec<String> {
    extract_all_image_urls_from_html(&html, base_url.as_deref())
}

// --- Discussion links and entry metadata CRDT helpers ---

#[uniffi::export]
#[must_use]
pub fn discussions_parse_from_metadata(metadata_json: String) -> Vec<FfiDiscussionLink> {
    extract_discussions_from_metadata_json(&metadata_json)
        .into_iter()
        .map(FfiDiscussionLink::from)
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn discussions_extract_for_entry(
    metadata_json: String,
    hacker_news_id: Option<String>,
) -> Vec<FfiDiscussionLink> {
    let hn_ids: Vec<String> = hacker_news_id.into_iter().collect();
    extract_discussions_with_hn_ids(&metadata_json, &hn_ids)
        .into_iter()
        .map(FfiDiscussionLink::from)
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn discussions_merge_lists(
    existing: Vec<FfiDiscussionLink>,
    incoming: Vec<FfiDiscussionLink>,
) -> Vec<FfiDiscussionLink> {
    let ex_core: Vec<DiscussionLink> = existing.into_iter().map(DiscussionLink::from).collect();
    let inc_core: Vec<DiscussionLink> = incoming.into_iter().map(DiscussionLink::from).collect();
    merge_discussion_lists(&ex_core, &inc_core).into_iter().map(FfiDiscussionLink::from).collect()
}

#[uniffi::export]
#[must_use]
pub fn discussions_merge_into_metadata(
    existing_metadata_json: Option<String>,
    link: FfiDiscussionLink,
) -> String {
    let base =
        existing_metadata_json.as_deref().map(str::trim).filter(|s| !s.is_empty()).unwrap_or("{}");
    let source = {
        let trimmed = link.source.trim().to_ascii_lowercase();
        if trimmed.is_empty() { "hacker_news".to_owned() } else { trimmed }
    };
    let core_link =
        DiscussionLink { source, url: link.url, external_id: link.external_id, label: link.label };
    merge_discussions_into_metadata_json(base, &[core_link])
}

#[uniffi::export]
#[must_use]
pub fn discussions_merge_json_arrays(existing_json: String, incoming_json: String) -> String {
    merge_discussions_json_array_strings(&existing_json, &incoming_json)
}

#[uniffi::export]
#[must_use]
pub fn metadata_extract_edited_hlc(metadata_json: String) -> Option<String> {
    extract_entry_edited_hlc(&metadata_json)
}

#[uniffi::export]
#[must_use]
pub fn metadata_is_user_edited(metadata_json: String) -> bool {
    is_entry_user_edited(&metadata_json)
}

#[uniffi::export]
#[must_use]
pub fn metadata_stamp_edited_hlc(metadata_json: Option<String>, hlc: String) -> String {
    let base = metadata_json.as_deref().unwrap_or("{}");
    stamp_entry_edited_hlc(base, &hlc)
}

#[uniffi::export]
#[must_use]
pub fn metadata_merge_entry_json(
    existing_json: String,
    incoming_json: Option<String>,
    incoming_wins: bool,
) -> String {
    merge_entry_metadata_json_str(&existing_json, incoming_json.as_deref(), incoming_wins)
}

// --- External identifier URLs, arXiv, and Hacker News helpers ---

#[uniffi::export]
#[must_use]
pub fn external_identifier_url(
    scheme: String,
    value: String,
    entry_kind: Option<String>,
) -> Option<String> {
    let parsed_kind = entry_kind
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|raw| EntryKind::parse_flexible(raw).unwrap_or(EntryKind::Article));
    external_identifier_url_for_kind(&scheme, &value, parsed_kind)
}

#[uniffi::export]
#[must_use]
pub fn external_identifier_display_label(scheme: String) -> String {
    core_external_identifier_display_label(&scheme)
}

#[uniffi::export]
#[must_use]
pub fn external_validate_branded_https_url(scheme: String, raw_url: String) -> Option<String> {
    validate_branded_https_url_for_scheme(&scheme, &raw_url)
}

#[uniffi::export]
#[must_use]
pub fn external_extract_hn_item_id(raw: String) -> Option<String> {
    extract_hn_item_id(&raw)
}

#[uniffi::export]
#[must_use]
pub fn external_is_valid_arxiv_id(candidate: String) -> bool {
    is_valid_arxiv_id(&candidate)
}

#[uniffi::export]
#[must_use]
pub fn external_extract_arxiv_id(url_or_id: String) -> Option<String> {
    extract_arxiv_id(&url_or_id)
}

#[uniffi::export]
#[must_use]
pub fn external_canonical_arxiv_abstract_url(raw_url: String) -> Option<String> {
    canonical_arxiv_abstract_url_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn external_sanitize_youtube_music_token(raw: String) -> String {
    sanitize_youtube_music_token(&raw)
}

#[uniffi::export]
#[must_use]
pub fn external_strip_youtube_playlist_prefix(id: String) -> String {
    strip_youtube_playlist_prefix(&id).to_owned()
}

// --- Feed title placeholder helpers ---

#[uniffi::export]
#[must_use]
pub fn feed_is_url_placeholder_title(title: Option<String>, feed_url: String) -> bool {
    is_url_placeholder_feed_title(title.as_deref().unwrap_or(""), &feed_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_is_sync_placeholder_title(title: Option<String>, feed_url: String) -> bool {
    is_sync_placeholder_feed_title(title.as_deref(), &feed_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_is_placeholder_title(title: Option<String>, feed_url: String) -> bool {
    is_placeholder_feed_title(title.as_deref(), &feed_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_clean_non_placeholder_title(
    raw_title: Option<String>,
    primary_url: String,
    secondary_url: String,
) -> Option<String> {
    clean_non_placeholder_title(raw_title.as_deref(), &primary_url, &secondary_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_resolve_subscribed_title(
    existing_title: String,
    existing_url: String,
    clean_title_override: Option<String>,
    fallback_title: String,
) -> String {
    resolve_subscribed_feed_title(
        &existing_title,
        &existing_url,
        clean_title_override.as_deref(),
        &fallback_title,
    )
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn s(value: &str) -> String {
        value.to_owned()
    }

    #[test]
    fn ffi_urls_security_classification_discussions_and_placeholders() {
        assert_eq!(
            url_canonicalize_sync(s("HTTPS://Example.COM:443/a/../b")),
            "https://example.com/b"
        );
        let parsed = url_parse(s("https://example.com:8443/feed.xml?a=1#top")).unwrap();
        assert_eq!(parsed.scheme, "https");
        assert_eq!(parsed.host, "example.com");
        assert_eq!(parsed.port, Some(8443));
        assert_eq!(parsed.path, "/feed.xml");
        assert_eq!(parsed.query.as_deref(), Some("a=1"));
        assert_eq!(parsed.fragment.as_deref(), Some("top"));

        assert_eq!(
            url_canonicalize_match_key(s("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"))
                .as_deref(),
            Some("https://youtube.com/watch?v=dQw4w9WgXcQ")
        );

        assert!(url_is_syncable_public(s("https://example.com/rss.xml")));
        assert!(!url_is_syncable_public(s("http://127.0.0.1/rss.xml")));
        assert!(url_is_syncable_item(s("http://127.0.0.1:8080/article")));
        assert!(!url_is_syncable_item(s("localpdf://doc-1")));
        assert!(url_is_public_ip_bytes(vec![93, 184, 216, 34]));
        assert!(!url_is_public_ip_bytes(vec![127, 0, 0, 1]));
        assert!(url_is_loopback_host(s("10.0.2.2"), true));
        assert!(!url_is_loopback_host(s("10.0.2.2"), false));
        assert!(url_is_tailnet_only_host(s("roche")));

        assert_eq!(url_infer_content_type(s("https://arxiv.org/abs/2301.07041")), "paper");
        assert_eq!(url_infer_feed_type(s("https://rss.arxiv.org/rss/cs.AI")), "arxiv");
        assert!(url_has_pdf_magic_header(b"xx%PDF-1.7".to_vec(), 8));

        assert_eq!(
            url_resolve_fallback_favicon(s("https://www.example.com/feed.xml")).as_deref(),
            Some("https://icons.duckduckgo.com/ip3/example.com.ico")
        );
        assert_eq!(
            url_extract_first_image_from_html(
                s(r#"<img src="/hero.jpg">"#),
                Some(s("https://example.com/post/")),
            )
            .as_deref(),
            Some("https://example.com/hero.jpg")
        );

        let stamped = metadata_stamp_edited_hlc(None, s("001780315200000-0001-peer-a"));
        assert!(metadata_is_user_edited(stamped.clone()));
        assert_eq!(
            metadata_extract_edited_hlc(stamped.clone()).as_deref(),
            Some("001780315200000-0001-peer-a")
        );
        let with_disc = discussions_merge_into_metadata(
            Some(stamped),
            FfiDiscussionLink {
                source: s("hacker_news"),
                url: s("https://news.ycombinator.com/item?id=42"),
                external_id: Some(s("42")),
                label: Some(s("Hacker News")),
            },
        );
        let parsed_links = discussions_parse_from_metadata(with_disc);
        assert_eq!(parsed_links.len(), 1);
        assert_eq!(parsed_links[0].url, "https://news.ycombinator.com/item?id=42");

        assert_eq!(
            external_identifier_url(s("imdb"), s("tt0079944"), Some(s("movie"))).as_deref(),
            Some("https://www.imdb.com/title/tt0079944/")
        );
        assert_eq!(external_identifier_display_label(s("hacker-news")), "Hacker News");
        assert_eq!(
            external_canonical_arxiv_abstract_url(s("https://arxiv.org/pdf/2301.07041v2.PDF"))
                .as_deref(),
            Some("https://arxiv.org/abs/2301.07041")
        );

        let yt_feed =
            s("https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw");
        assert!(feed_is_placeholder_title(Some(s("youtube.com")), yt_feed.clone()));
        assert!(!feed_is_placeholder_title(Some(s("3Blue1Brown")), yt_feed));
    }
}
