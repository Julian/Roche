use roche_core::{
    boards::extract_hn_item_id,
    catalog_url::{ClassifiedCatalogUrl, classify_catalog_url as core_classify_catalog_url},
    classify::{
        extract_host_title, has_pdf_magic_header, infer_content_type_str, infer_feed_type_str,
        is_arxiv_paper_url_str, is_arxiv_url_str, is_direct_audio_url_str, is_direct_feed_url,
        is_direct_video_url_str, is_likely_feed_url, is_youtube_feed_url_str, is_youtube_url_str,
    },
    domain::{EntryKind, FeedType},
    external_links::{
        external_identifier_display_label as core_external_identifier_display_label,
        external_identifier_url_for_kind, sanitize_youtube_music_token,
        strip_youtube_playlist_prefix, validate_branded_https_url_for_scheme,
    },
    feeds::{
        build_favicon_probe_candidates, is_feed_subscription_wrapper_url, is_svg_favicon_url,
        is_valid_favicon_response, resolve_and_validate_favicon_url, resolve_favicon_candidates,
        resolve_favicon_homepage_url, unwrap_feed_subscription_url,
    },
    identity::{canonicalize_sync_url, canonicalize_url_match_key},
    media_urls::{
        arxiv_html_url, canonical_arxiv_abstract_url, canonicalize_youtube_web_url,
        extract_all_image_urls_from_html, extract_arxiv_id, extract_first_image_url_from_html,
        extract_preview_thumbnail_from_html, extract_youtube_feed_channel_id,
        extract_youtube_playlist_id_lenient, extract_youtube_video_id, is_non_thumbnail_url,
        is_valid_arxiv_id, is_valid_youtube_channel_id, is_valid_youtube_handle,
        is_youtube_channel_or_feed, youtube_thumbnail_url_str,
    },
    url_guard::{
        extract_clean_domain, extract_query_param, is_allowed_public_port,
        is_disallowed_server_ip_bytes, is_global_ip_bytes, is_global_resolved_ip_bytes,
        is_loopback_host, is_public_host, is_syncable_item_url, is_syncable_public_url,
        is_syncable_tombstone, is_tailnet_only_host, is_tailscale_cgnat_ipv4,
        is_tailscale_host_or_ip, is_tailscale_ip_bytes, is_tailscale_ula_bytes, parse_public_url,
    },
};
use url::Url;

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
pub fn url_canonicalize_match_keys_batch(urls: Vec<String>) -> Vec<Option<String>> {
    urls.iter().map(|url| canonicalize_url_match_key(url)).collect()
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
pub fn url_is_public_ip_bytes(bytes: Vec<u8>) -> bool {
    is_global_ip_bytes(&bytes)
}

#[uniffi::export]
#[must_use]
pub fn url_is_public_resolved_ip_bytes(bytes: Vec<u8>) -> bool {
    is_global_resolved_ip_bytes(&bytes)
}

#[uniffi::export]
#[must_use]
pub fn url_is_disallowed_server_ip_bytes(bytes: Vec<u8>) -> bool {
    is_disallowed_server_ip_bytes(&bytes)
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
pub fn url_extract_youtube_video_id(raw_url: String) -> Option<String> {
    let parsed = Url::parse(raw_url.trim()).ok()?;
    extract_youtube_video_id(&parsed)
}

#[uniffi::export]
#[must_use]
pub fn url_youtube_thumbnail(raw_url: String) -> Option<String> {
    youtube_thumbnail_url_str(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_unwrap_feed_subscription(raw_url: String) -> Option<String> {
    unwrap_feed_subscription_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_is_subscription_wrapper(raw_url: String) -> bool {
    let Ok(parsed) = Url::parse(raw_url.trim()) else {
        return false;
    };
    is_feed_subscription_wrapper_url(&parsed)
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
pub fn url_resolve_favicon_homepage(
    feed_type: FeedType,
    feed_url: String,
    site_url: Option<String>,
    https_only: bool,
) -> Option<String> {
    let parsed_feed = parse_public_url(&feed_url).ok();
    resolve_favicon_homepage_url(feed_type, parsed_feed.as_ref(), site_url.as_deref(), https_only)
        .map(String::from)
}

#[uniffi::export]
#[must_use]
pub fn url_build_favicon_probe_candidates(
    initial_candidates: Vec<String>,
    homepage_url: Option<String>,
    max_candidates: u32,
    https_only: bool,
    allow_svg: bool,
) -> Vec<String> {
    let parsed_home = homepage_url.as_deref().and_then(|u| parse_public_url(u).ok());
    let limit = usize::try_from(max_candidates).unwrap_or(usize::MAX);
    build_favicon_probe_candidates(
        &initial_candidates,
        parsed_home.as_ref(),
        limit,
        https_only,
        allow_svg,
    )
}

#[uniffi::export]
#[must_use]
pub fn url_is_non_thumbnail(raw_url: String) -> bool {
    is_non_thumbnail_url(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn url_extract_first_image_from_html(html: String, base_url: Option<String>) -> Option<String> {
    extract_first_image_url_from_html(&html, base_url.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn url_extract_preview_thumbnail_from_html(
    html: String,
    base_url: Option<String>,
) -> Option<String> {
    let parsed_base = base_url.as_deref().and_then(|b| Url::parse(b.trim()).ok());
    extract_preview_thumbnail_from_html(&html, parsed_base.as_ref())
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
pub fn external_classify_catalog_url(raw_url: String) -> Option<ClassifiedCatalogUrl> {
    core_classify_catalog_url(&raw_url)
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
pub fn external_arxiv_html_url(url_or_id: String) -> Option<String> {
    arxiv_html_url(&url_or_id).map(String::from)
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
#[expect(clippy::unwrap_used)]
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
        assert!(url_is_public_host(s("93.184.216.34")));
        assert!(url_is_public_host(s("[2606:4700:4700::1111]")));
        assert!(!url_is_public_host(s("0177.0.0.1")));
        assert!(!url_is_public_host(s("2606:4700:4700::1111%eth0")));
        assert!(url_is_public_ip_bytes(vec![93, 184, 216, 34]));
        assert!(!url_is_public_ip_bytes(vec![127, 0, 0, 1]));
        assert!(!url_is_public_ip_bytes(vec![100, 64, 0, 1]));
        assert!(!url_is_public_ip_bytes(vec![1, 2, 3]));
        assert!(!url_is_disallowed_server_ip_bytes(vec![192, 168, 1, 10]));
        assert!(url_is_disallowed_server_ip_bytes(vec![127, 0, 0, 1]));
        assert!(url_is_disallowed_server_ip_bytes(vec![169, 254, 169, 254]));
        assert!(url_is_disallowed_server_ip_bytes(vec![1, 2, 3]));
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

        assert_eq!(
            external_identifier_url(s("imdb"), s("tt0079944"), Some(s("movie"))).as_deref(),
            Some("https://www.imdb.com/title/tt0079944/")
        );
        assert_eq!(external_identifier_display_label(s("hacker-news")), "Hacker News");
        let classified = external_classify_catalog_url(s(
            "https://www.goodreads.com/book/show/50202953-piranesi",
        ))
        .unwrap();
        assert_eq!(classified.scheme_key, "goodreads");
        assert_eq!(classified.inferred_kind, Some(EntryKind::Book));
        assert_eq!(classified.identifier_scheme.as_deref(), Some("goodreads"));
        assert_eq!(classified.identifier_value.as_deref(), Some("50202953-piranesi"));
        assert!(external_classify_catalog_url(s("https://blog.example.com/post")).is_none());
        assert_eq!(
            external_canonical_arxiv_abstract_url(s("https://arxiv.org/pdf/2301.07041v2.PDF"))
                .as_deref(),
            Some("https://arxiv.org/abs/2301.07041")
        );
    }

    #[test]
    fn ffi_urls_local_epub_scheme_and_content_type() {
        assert!(!url_is_syncable_item(s("localepub://book-1")));
        assert!(!url_is_syncable_public(s("localepub://book-1")));
        assert!(!url_is_syncable_tombstone(s("item"), s("manual\0localepub://book-1")));
        assert!(!url_is_syncable_tombstone(s("entry"), s("localepub://book-1")));
        assert!(!url_is_syncable_tombstone(s("collection_entry"), s("col-1\0localepub://book-1")));
        assert_eq!(url_infer_content_type(s("localepub://book.epub")), "epub");
        assert_eq!(url_infer_content_type(s("localepub://book-1")), "article");
    }

    #[test]
    fn ffi_url_is_public_resolved_ip_bytes_allows_nat64_public_ipv4() {
        assert!(url_is_public_resolved_ip_bytes(vec![93, 184, 216, 34]));
        assert!(!url_is_public_resolved_ip_bytes(vec![127, 0, 0, 1]));
        assert!(url_is_public_resolved_ip_bytes(vec![
            0x00, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0, 93, 184, 216, 34
        ]));
        assert!(!url_is_public_resolved_ip_bytes(vec![
            0x00, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1
        ]));
        assert!(!url_is_public_resolved_ip_bytes(vec![
            0x00, 0x64, 0xff, 0x9b, 0, 1, 0, 0, 0, 0, 0, 0, 93, 184, 216, 34
        ]));
        assert!(!url_is_public_resolved_ip_bytes(vec![1, 2, 3]));
    }

    #[test]
    fn ffi_urls_arxiv_html_url() {
        assert_eq!(
            external_arxiv_html_url(s("https://arxiv.org/abs/2612.32252")).as_deref(),
            Some("https://arxiv.org/html/2612.32252")
        );
        assert_eq!(
            external_arxiv_html_url(s("https://arxiv.org/pdf/2612.32252v1.pdf")).as_deref(),
            Some("https://arxiv.org/html/2612.32252v1")
        );
        assert_eq!(
            external_arxiv_html_url(s("https://arxiv.org/html/2612.32252v1/")).as_deref(),
            Some("https://arxiv.org/html/2612.32252v1")
        );
        assert_eq!(external_arxiv_html_url(s("https://example.com/abs/2612.32252")), None);
        assert_eq!(external_arxiv_html_url(s("example.com")), None);
    }

    #[test]
    fn ffi_urls_youtube_and_preview_thumbnail_extraction() {
        assert_eq!(
            url_youtube_thumbnail(s("https://youtu.be/dQw4w9WgXcQ?t=42")).as_deref(),
            Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")
        );
        assert_eq!(url_youtube_thumbnail(s("https://example.com/video")), None);
        assert_eq!(
            url_extract_youtube_feed_channel_id(s("UCYO_jab_esuFRV4b17AJtAw")).as_deref(),
            Some("UCYO_jab_esuFRV4b17AJtAw")
        );
        assert_eq!(
            url_extract_youtube_feed_channel_id(s(
                "https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw/videos"
            ))
            .as_deref(),
            Some("UCYO_jab_esuFRV4b17AJtAw")
        );
        assert_eq!(
            url_extract_youtube_feed_channel_id(s(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"
            ))
            .as_deref(),
            Some("UCYO_jab_esuFRV4b17AJtAw")
        );
        assert_eq!(
            url_extract_youtube_feed_channel_id(s(
                "https://www.youtube.com/watch?channel_id=UCYO_jab_esuFRV4b17AJtAw"
            )),
            None
        );
        assert_eq!(
            url_extract_preview_thumbnail_from_html(
                s(concat!(
                    r#"<html><head>"#,
                    r#"<meta property="og:image" content="http://cdn.example.com/card.jpg">"#,
                    r#"<meta property="og:image:secure_url" content="https://cdn.example.com/card.jpg">"#,
                    r#"</head><body><img src="https://cdn.example.com/body.jpg"></body></html>"#,
                )),
                Some(s("https://example.com/post")),
            )
            .as_deref(),
            Some("https://cdn.example.com/card.jpg")
        );
        assert_eq!(
            url_extract_preview_thumbnail_from_html(
                s(
                    r#"<html><head><title>No meta</title></head><body><img src="https://cdn.example.com/body.jpg"></body></html>"#
                ),
                Some(s("https://example.com/post")),
            ),
            None
        );
    }

    #[test]
    fn ffi_urls_length_limits_tombstone_and_favicon_filtering() {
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
        assert!(!url_is_syncable_tombstone(s("item"), s("manual\0localepub://book-1")));
        assert!(url_is_syncable_tombstone(s("feed"), s("https://example.com/rss.xml")));
        assert!(!url_is_syncable_tombstone(s("feed"), s("http://192.168.1.50/rss.xml")));
        assert!(url_is_syncable_tombstone(s("board"), s("hacker_news\0top")));
        assert!(!url_is_syncable_tombstone(s("collection_entry"), s("col-1\0localpdf://doc-1")));
        assert!(!url_is_syncable_tombstone(s("collection_entry"), s("col-1\0localepub://book-1")));

        assert!(url_is_svg_favicon(s("https://example.com/mark.svg?v=1")));
        assert!(!url_is_svg_favicon(s("https://example.com/mark.ico")));
        assert!(url_is_non_thumbnail(s("https://s.w.org/images/core/emoji/15/72x72/1f600.png")));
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
            url_resolve_favicon_homepage(
                FeedType::Arxiv,
                s("https://export.arxiv.org/rss/cs.AI"),
                Some(s("https://export.arxiv.org/rss/cs.AI")),
                true,
            )
            .as_deref(),
            Some("https://arxiv.org/")
        );
        assert_eq!(
            url_build_favicon_probe_candidates(
                vec![s("/icon.svg"), s("http://example.com/icon.png")],
                Some(s("https://example.com/blog/")),
                6,
                true,
                false,
            ),
            vec![
                "https://example.com/icon.png",
                "https://example.com/favicon.ico",
                "https://example.com/apple-touch-icon.png",
            ]
        );
    }

    #[test]
    fn ffi_url_canonicalize_match_keys_batch_matches_single_item() {
        assert_eq!(url_canonicalize_match_keys_batch(vec![]), Vec::<Option<String>>::new());

        let inputs = vec![
            s("http://www.Example.COM/2026/post/?utm_source=rss&ref=hn#top"),
            s("https://youtu.be/dQw4w9WgXcQ?si=abc"),
            s("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
            s("https://arxiv.org/pdf/2301.07041v2.pdf"),
            s("https://example.com/2026/post"),
            String::new(),
            s("   "),
            s("localpdf://doc-1"),
            s("https://user:pass@example.com/secret"),
            s("not a url"),
            s("ftp://example.com/file"),
        ];

        let expected: Vec<Option<String>> =
            inputs.iter().map(|url| url_canonicalize_match_key(url.clone())).collect();
        let actual = url_canonicalize_match_keys_batch(inputs);
        assert_eq!(actual.len(), expected.len());
        assert_eq!(actual, expected);
        assert_eq!(
            actual,
            vec![
                Some(s("https://example.com/2026/post")),
                Some(s("https://youtube.com/watch?v=dQw4w9WgXcQ")),
                Some(s("https://youtube.com/watch?v=dQw4w9WgXcQ")),
                Some(s("https://arxiv.org/abs/2301.07041")),
                Some(s("https://example.com/2026/post")),
                None,
                None,
                None,
                None,
                None,
                None,
            ]
        );
    }

    #[test]
    fn ffi_subscription_unwrap_and_podcast_url_classification() {
        assert_eq!(
            url_unwrap_feed_subscription(s(
                "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/"
            ))
            .as_deref(),
            Some("https://oxfordacademic.blubrry.net/feed/podcast/")
        );
        assert_eq!(
            url_unwrap_feed_subscription(s("pcast://feeds.megaphone.fm/vergecast")).as_deref(),
            Some("https://feeds.megaphone.fm/vergecast")
        );
        assert_eq!(
            url_unwrap_feed_subscription(s("feed:http://blog.example.com/rss.xml")).as_deref(),
            Some("http://blog.example.com/rss.xml")
        );
        assert_eq!(
            url_unwrap_feed_subscription(s(
                "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8"
            ))
            .as_deref(),
            Some("https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/")
        );
        assert_eq!(url_unwrap_feed_subscription(s("https://podcasts.google.com/feed/")), None);
        assert_eq!(url_unwrap_feed_subscription(s("https://podcasts.google.com/feed/!!!")), None);
        assert_eq!(url_unwrap_feed_subscription(s("https://subscribeonandroid.com/")), None);
        assert_eq!(url_unwrap_feed_subscription(s("https://example.com/feed.xml")), None);

        assert!(url_is_subscription_wrapper(s("https://subscribeonandroid.com/")));
        assert!(url_is_subscription_wrapper(s("http://www.subscribeonandroid.com./about")));
        assert!(!url_is_subscription_wrapper(s("https://subscribeonandroid.com../about")));
        assert!(!url_is_subscription_wrapper(s("ftp://subscribeonandroid.com/about")));
        assert!(url_is_subscription_wrapper(s("https://podcasts.google.com/feed/")));
        assert!(url_is_subscription_wrapper(s("https://podcasts.google.com./feed/")));
        assert!(!url_is_subscription_wrapper(s("https://podcasts.google.com../feed/")));
        assert!(url_is_subscription_wrapper(s("https://podcasts.google.com/feed/!!!")));
        assert!(url_is_subscription_wrapper(s("https://podcasts.google.com/feed")));
        assert!(!url_is_subscription_wrapper(s("https://podcasts.google.com/about")));
        assert!(!url_is_subscription_wrapper(s("https://example.com/feed.xml")));

        // Unwrapped SSRF/credentialed targets stay rejected by syncable security checks
        let unwrapped_local =
            url_unwrap_feed_subscription(s("https://subscribeonandroid.com/127.0.0.1/feed.xml"))
                .unwrap();
        assert!(!url_is_syncable_public(unwrapped_local));
        let unwrapped_gpod_local = url_unwrap_feed_subscription(s(
            "https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9mZWVkLnhtbA",
        ))
        .unwrap();
        assert!(!url_is_syncable_public(unwrapped_gpod_local));
        let unwrapped_creds =
            url_unwrap_feed_subscription(s("pcast://user:pass@example.com/feed.xml")).unwrap();
        assert!(!url_is_syncable_public(unwrapped_creds.clone()));
        assert!(!url_is_syncable_item(unwrapped_creds));

        assert!(url_is_direct_feed(s("https://oxfordacademic.blubrry.net/feed/podcast/")));
        assert!(url_is_direct_feed(s(
            "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
        )));
        assert_eq!(
            url_infer_feed_type(s(
                "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
            )),
            "podcast"
        );
        assert!(url_is_likely_feed(s(
            "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8"
        )));
        assert!(!url_is_direct_feed(s("https://podcasts.google.com/feed/")));
        assert!(!url_is_direct_feed(s(
            "https://oxfordacademic.blubrry.net/subscribe-to-the-vsi-podcast/"
        )));
        assert!(url_is_likely_feed(s(
            "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/"
        )));
        assert_eq!(
            url_infer_feed_type(s("https://oxfordacademic.blubrry.net/feed/podcast/")),
            "podcast"
        );
        assert_eq!(url_infer_feed_type(s("feed://blog.example.com/rss.xml")), "rss");
        assert!(!url_is_likely_feed(s("https://example.com/podcast/episode-1")));
    }
}
