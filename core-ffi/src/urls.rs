// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

use roche_core::{
    boards::extract_hn_item_id,
    classify::{
        classify_url, extract_host_title, has_pdf_magic_header, infer_feed_type,
        is_direct_feed_url, is_likely_feed_url,
    },
    domain::{ContentType, EntryKind, FeedType},
    external_links::{
        external_identifier_display_label as core_external_identifier_display_label,
        external_identifier_url_for_kind, sanitize_youtube_music_token,
        strip_youtube_playlist_prefix, validate_branded_https_url_for_scheme,
    },
    feeds::{
        is_feed_proxy_host, is_svg_favicon_url, is_valid_favicon_response,
        resolve_and_validate_favicon_url, resolve_fallback_favicon_url, resolve_favicon_candidates,
        resolve_origin_favicon_url, upgrade_http_default_port_to_https,
    },
    identity::{canonicalize_sync_url, canonicalize_url_match_key},
    media_urls::{
        canonical_arxiv_abstract_url, canonicalize_youtube_web_url,
        extract_all_image_urls_from_html, extract_arxiv_id, extract_first_image_url_from_html,
        extract_youtube_channel_path_id, extract_youtube_feed_channel_id,
        extract_youtube_playlist_id_lenient, extract_youtube_video_id, is_arxiv_host,
        is_direct_audio_url, is_direct_video_url, is_emoji_image_url, is_non_thumbnail_url,
        is_valid_arxiv_id, is_valid_youtube_channel_id, is_valid_youtube_handle,
        is_valid_youtube_playlist_id, is_youtube_any_host, is_youtube_channel_or_feed,
        is_youtube_feed_url, resolve_article_image_url,
    },
    url_guard::{
        extract_clean_domain, extract_query_param, is_allowed_public_port, is_global_ip,
        is_local_pdf_url, is_loopback_host, is_public_host, is_syncable_item_url,
        is_syncable_public_url, is_syncable_tombstone, is_tailnet_only_host,
        is_tailscale_cgnat_ipv4, is_tailscale_host_or_ip, is_tailscale_ip_bytes,
        is_tailscale_ula_bytes, parse_public_url,
    },
};
use url::Url;

const AUDIO_EXTENSIONS: [&str; 8] =
    [".mp3", ".m4a", ".aac", ".ogg", ".oga", ".opus", ".wav", ".flac"];
const VIDEO_EXTENSIONS: [&str; 4] = [".mp4", ".m4v", ".webm", ".mov"];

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

fn parse_http_url(raw: &str) -> Option<Url> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let parsed = Url::parse(trimmed).ok()?;
    (matches!(parsed.scheme(), "http" | "https")
        && parsed.host_str().is_some_and(|h| !h.is_empty()))
    .then_some(parsed)
}

fn fallback_clean_path(raw: &str) -> String {
    raw.trim()
        .split('#')
        .next()
        .unwrap_or("")
        .split('?')
        .next()
        .unwrap_or("")
        .trim_end_matches('/')
        .to_ascii_lowercase()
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
    let parsed = Url::parse(raw.trim()).ok()?;
    let host = parsed.host_str().filter(|h| !h.is_empty())?.to_owned();
    let user_info = match (parsed.username(), parsed.password()) {
        ("", None) => None,
        (user, None) => Some(user.to_owned()),
        (user, Some(pass)) => Some(format!("{user}:{pass}")),
    };
    Some(FfiParsedUrl {
        scheme: parsed.scheme().to_owned(),
        user_info,
        host,
        port: parsed.port(),
        path: parsed.path().to_owned(),
        query: parsed.query().map(str::to_owned),
        fragment: parsed.fragment().map(str::to_owned),
    })
}

#[uniffi::export]
#[must_use]
pub fn url_canonicalize_match_key(raw: String) -> Option<String> {
    canonicalize_url_match_key(&raw)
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
pub fn url_is_local_pdf(raw: String) -> bool {
    is_local_pdf_url(&raw)
}

#[uniffi::export]
#[must_use]
pub fn url_is_syncable_public(raw_url: String) -> bool {
    is_syncable_public_url(&raw_url)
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
pub fn url_is_syncable_tombstone(entity_type: String, natural_key: String) -> bool {
    is_syncable_tombstone(&entity_type, &natural_key)
}

#[uniffi::export]
#[must_use]
pub fn url_is_public_host(raw_host: String) -> bool {
    is_public_host(&raw_host)
}

#[uniffi::export]
#[must_use]
pub fn url_is_public_ip_str(raw_ip: String) -> bool {
    let trimmed = raw_ip.trim();
    let unbracketed =
        trimmed.strip_prefix('[').and_then(|s| s.strip_suffix(']')).unwrap_or(trimmed);
    if unbracketed.is_empty() || unbracketed.contains('%') {
        return false;
    }
    unbracketed.parse::<IpAddr>().is_ok_and(is_global_ip)
}

#[uniffi::export]
#[must_use]
pub fn url_is_public_ip_bytes(bytes: Vec<u8>) -> bool {
    match bytes.as_slice() {
        [a, b, c, d] => is_global_ip(IpAddr::V4(Ipv4Addr::new(*a, *b, *c, *d))),
        slice => {
            <[u8; 16]>::try_from(slice).is_ok_and(|v6| is_global_ip(IpAddr::V6(Ipv6Addr::from(v6))))
        }
    }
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
    parse_http_url(&raw_url).is_some_and(|u| is_arxiv_host(u.host_str()))
}

#[uniffi::export]
#[must_use]
pub fn url_is_arxiv_paper(raw_url: String) -> bool {
    parse_http_url(&raw_url)
        .is_some_and(|u| is_arxiv_host(u.host_str()) && classify_url(&u) == ContentType::Paper)
}

#[uniffi::export]
#[must_use]
pub fn url_is_youtube(raw_url: String) -> bool {
    parse_http_url(&raw_url).is_some_and(|u| is_youtube_any_host(u.host_str()))
}

#[uniffi::export]
#[must_use]
pub fn url_is_youtube_feed(raw_url: String) -> bool {
    parse_http_url(&raw_url).is_some_and(|u| is_youtube_feed_url(&u))
}

#[uniffi::export]
#[must_use]
pub fn url_extract_youtube_video_id(raw_url: String) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    extract_youtube_video_id(&parsed)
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
    let feed_type = parse_http_url(&raw_url).map_or_else(
        || if is_youtube_channel_or_feed(&raw_url) { FeedType::Youtube } else { FeedType::Rss },
        |parsed| infer_feed_type(&parsed),
    );
    feed_type.as_str().to_owned()
}

#[uniffi::export]
#[must_use]
pub fn url_is_direct_audio(raw_url: String) -> bool {
    parse_http_url(&raw_url).map_or_else(
        || {
            let clean = fallback_clean_path(&raw_url);
            AUDIO_EXTENSIONS.iter().any(|ext| clean.ends_with(ext))
        },
        |u| is_direct_audio_url(&u),
    )
}

#[uniffi::export]
#[must_use]
pub fn url_is_direct_video(raw_url: String) -> bool {
    parse_http_url(&raw_url).map_or_else(
        || {
            let clean = fallback_clean_path(&raw_url);
            VIDEO_EXTENSIONS.iter().any(|ext| clean.ends_with(ext))
        },
        |u| is_direct_video_url(&u),
    )
}

#[uniffi::export]
#[must_use]
pub fn url_infer_content_type(raw_url: String) -> String {
    let content_type = parse_http_url(&raw_url).map_or_else(
        || {
            let clean = fallback_clean_path(&raw_url);
            let is_pdf_ext = std::path::Path::new(&clean)
                .extension()
                .is_some_and(|ext| ext.eq_ignore_ascii_case("pdf"));
            if is_pdf_ext || clean.ends_with("/pdf") {
                ContentType::Pdf
            } else if AUDIO_EXTENSIONS.iter().any(|ext| clean.ends_with(ext)) {
                ContentType::Audio
            } else if VIDEO_EXTENSIONS.iter().any(|ext| clean.ends_with(ext)) {
                ContentType::Video
            } else {
                ContentType::Article
            }
        },
        |u| classify_url(&u),
    );
    content_type.as_str().to_owned()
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
pub fn url_resolve_and_validate_favicon(raw: String, base_url: Option<String>) -> Option<String> {
    resolve_and_validate_favicon_url(&raw, base_url.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn url_is_svg_favicon(url: String) -> bool {
    is_svg_favicon_url(&url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_feed_proxy_host(host: String) -> bool {
    is_feed_proxy_host(&host)
}

#[uniffi::export]
#[must_use]
pub fn url_resolve_favicon_candidates(
    stored_icon_url: Option<String>,
    site_url: Option<String>,
    feed_url: Option<String>,
    item_url: Option<String>,
    https_only: bool,
    allow_svg: bool,
) -> Vec<String> {
    resolve_favicon_candidates(
        stored_icon_url.as_deref(),
        site_url.as_deref(),
        feed_url.as_deref(),
        item_url.as_deref(),
        https_only,
        allow_svg,
    )
}

#[uniffi::export]
#[must_use]
pub fn url_is_valid_raster_favicon_response(content_type: Option<String>, bytes: Vec<u8>) -> bool {
    is_valid_favicon_response(content_type.as_deref(), &bytes, false)
}

#[uniffi::export]
#[must_use]
pub fn url_upgrade_http_default_port_to_https(raw: String) -> Option<String> {
    upgrade_http_default_port_to_https(&raw)
}

#[uniffi::export]
#[must_use]
pub fn url_is_emoji_image(raw_url: String) -> bool {
    is_emoji_image_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_non_thumbnail(raw_url: String) -> bool {
    is_non_thumbnail_url(&raw_url)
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
    let parsed = Url::parse(raw_url.trim()).ok()?;
    canonical_arxiv_abstract_url(&parsed).map(String::from)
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

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn s(value: &str) -> String {
        value.to_owned()
    }

    #[test]
    fn ffi_urls_security_classification_and_placeholders() {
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
        assert!(url_is_public_ip_str(s("93.184.216.34")));
        assert!(url_is_public_ip_str(s("[2606:4700:4700::1111]")));
        assert!(!url_is_public_ip_str(s("0177.0.0.1")));
        assert!(!url_is_public_ip_str(s("2606:4700:4700::1111%eth0")));
        assert!(url_is_public_ip_bytes(vec![93, 184, 216, 34]));
        assert!(!url_is_public_ip_bytes(vec![127, 0, 0, 1]));
        assert!(!url_is_public_ip_bytes(vec![100, 64, 0, 1]));
        assert!(!url_is_public_ip_bytes(vec![1, 2, 3]));
        assert!(url_is_loopback_host(s("10.0.2.2"), true));
        assert!(!url_is_loopback_host(s("10.0.2.2"), false));
        assert!(url_is_tailnet_only_host(s("roche")));

        assert!(url_is_arxiv(s("https://arxiv.org/abs/2301.07041")));
        assert!(url_is_arxiv_paper(s("https://arxiv.org/abs/2301.07041")));
        assert!(!url_is_arxiv_paper(s("https://rss.arxiv.org/rss/cs.AI")));
        assert!(url_is_youtube(s("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ")));
        assert!(url_is_youtube_feed(s(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"
        )));
        assert_eq!(url_infer_content_type(s("https://arxiv.org/abs/2301.07041")), "paper");
        assert_eq!(url_infer_content_type(s("localpdf://doc.pdf")), "pdf");
        assert_eq!(url_infer_content_type(s("localpdf://doc-1")), "article");
        assert!(url_is_direct_audio(s("/episodes/ep1.mp3?token=1")));
        assert!(url_is_direct_video(s("https://cdn.example.com/clip.webm")));
        assert_eq!(url_infer_feed_type(s("https://rss.arxiv.org/rss/cs.AI")), "arxiv");
        assert_eq!(
            url_infer_feed_type(s("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ")),
            "youtube"
        );
        assert_eq!(url_infer_feed_type(s("@3Blue1Brown")), "youtube");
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
        // SSRF / tracking pixel / wp-smiley regression checks on Android FFI image extraction.
        let unsafe_html = concat!(
            r#"<img src="http://127.0.0.1/secret.png">"#,
            r#"<img src="http://169.254.169.254/latest.jpg">"#,
            r#"<img src="https://user:pass@cdn.example.com/creds.jpg">"#,
            r#"<img src="https://cdn.example.com/pixel.gif" width="1" height="1">"#,
            r#"<img class="wp-smiley" src="https://cdn.example.com/smile.png">"#,
            r#"<img src="https://cdn.example.com/real.webp">"#,
        );
        assert_eq!(
            url_extract_first_image_from_html(s(unsafe_html), Some(s("https://example.com/")))
                .as_deref(),
            Some("https://cdn.example.com/real.webp")
        );
        assert_eq!(
            url_extract_all_images_from_html(s(unsafe_html), Some(s("https://example.com/"))),
            vec!["https://cdn.example.com/real.webp".to_owned()]
        );
        assert_eq!(url_resolve_article_image(s("http://127.0.0.1/a.png"), None), None);
        assert_eq!(url_resolve_article_image(s("https://u:p@cdn.example.com/a.png"), None), None);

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
    }

    #[test]
    fn ffi_urls_local_pdf_length_limits_and_tombstone_filtering() {
        assert!(url_is_local_pdf(s("localpdf://doc-1")));
        assert!(url_is_local_pdf(s("  LOCALPDF://doc-2  ")));
        assert!(!url_is_local_pdf(s("https://example.com/doc.pdf")));

        let prefix = "https://example.com/";
        let exact_2048 = format!(
            "{prefix}{}",
            "a".repeat(roche_core::url_guard::MAX_SYNC_URL_LEN - prefix.len())
        );
        let over_2049 = format!("{exact_2048}a");
        assert!(url_is_syncable_public(exact_2048.clone()));
        assert!(!url_is_syncable_public(over_2049.clone()));
        assert!(url_is_syncable_item(exact_2048));
        assert!(!url_is_syncable_item(over_2049));

        assert!(url_is_syncable_tombstone(s("item"), s("manual\0https://example.com/post")));
        assert!(!url_is_syncable_tombstone(s("item"), s("manual\0localpdf://doc-1")));
        assert!(url_is_syncable_tombstone(s("feed"), s("https://example.com/rss.xml")));
        assert!(!url_is_syncable_tombstone(s("feed"), s("http://192.168.1.50/rss.xml")));
        assert!(url_is_syncable_tombstone(s("board"), s("hacker_news\0top")));
        assert!(!url_is_syncable_tombstone(s("collection_entry"), s("col-1\0localpdf://doc-1")));

        assert!(url_is_svg_favicon(s("https://example.com/mark.svg?v=1")));
        assert!(!url_is_svg_favicon(s("https://example.com/mark.ico")));
        assert!(url_is_feed_proxy_host(s("feeds.feedburner.com")));
        assert_eq!(
            url_resolve_and_validate_favicon(
                s("/favicon.ico"),
                Some(s("https://example.com/blog/"))
            )
            .as_deref(),
            Some("https://example.com/favicon.ico")
        );
        assert_eq!(
            url_resolve_favicon_candidates(
                Some(s("https://blog.example.com/icon.svg")),
                Some(s("https://blog.example.com/")),
                Some(s("https://feeds.feedburner.com/blog")),
                None,
                true,
                false,
            ),
            vec![
                "https://blog.example.com/favicon.ico",
                "https://blog.example.com/apple-touch-icon.png",
                "https://icons.duckduckgo.com/ip3/blog.example.com.ico",
            ]
        );
        assert!(url_is_valid_raster_favicon_response(
            Some(s("image/png")),
            vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]
        ));
        assert!(!url_is_valid_raster_favicon_response(
            Some(s("image/svg+xml")),
            b"<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".to_vec()
        ));
        assert_eq!(
            url_upgrade_http_default_port_to_https(s("http://example.com/favicon.ico")).as_deref(),
            Some("https://example.com/favicon.ico")
        );
        assert_eq!(
            url_upgrade_http_default_port_to_https(s("http://example.com:8080/favicon.ico")),
            None
        );
    }
}
