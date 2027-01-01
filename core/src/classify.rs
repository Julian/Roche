use url::Url;

use crate::{
    domain::{ContentType, FeedType},
    feeds::subscription_url::{
        FeedSubscriptionSchemeKind, is_feed_subscription_wrapper_url, unwrap_feed_subscription_url,
        unwrap_feed_subscription_url_with_kind,
    },
    media_urls::{
        arxiv_pdf_url, extract_youtube_playlist_id_lenient, extract_youtube_video_id,
        is_arxiv_host, is_direct_audio_path, is_direct_audio_url, is_direct_epub_path,
        is_direct_epub_url, is_direct_pdf_path, is_direct_pdf_url, is_direct_video_path,
        is_direct_video_url, is_youtube_any_host, is_youtube_channel_or_feed, is_youtube_feed_url,
    },
};

const FEED_PATH_SUFFIXES: [&str; 16] = [
    ".xml",
    ".rss",
    ".atom",
    "/rss",
    "/feed",
    "/atom",
    "/feed/podcast",
    "/feed/mp3",
    "/feed/atom",
    "/feed/rss",
    "/feed/rss2",
    "/feed/rdf",
    "/podcast/rss",
    "/podcast/feed",
    "/podcasts/rss",
    "/podcasts/feed",
];
const PODCAST_PATH_SUFFIXES: [&str; 8] = [
    "/feed/podcast",
    "/feed/mp3",
    "/podcast/rss",
    "/podcast/feed",
    "/podcasts/rss",
    "/podcasts/feed",
    "/podcast.xml",
    "/podcast.rss",
];
const KNOWN_PODCAST_FEED_HOSTS: [&str; 27] = [
    "feeds.megaphone.fm",
    "feeds.simplecast.com",
    "feeds.transistor.fm",
    "feeds.buzzsprout.com",
    "rss.buzzsprout.com",
    "feeds.libsyn.com",
    "feeds.acast.com",
    "rss.acast.com",
    "feeds.captivate.fm",
    "feeds.fireside.fm",
    "feeds.redcircle.com",
    "feeds.podbean.com",
    "feed.podbean.com",
    "feeds.spreaker.com",
    "rss.art19.com",
    "feeds.soundcloud.com",
    "feeds.blubrry.com",
    "feeds.castos.com",
    "feeds.podigee.io",
    "feeds.pacific-content.com",
    "feeds.podtrac.com",
    "feeds.audioboom.com",
    "feeds.alitu.com",
    "feeds.zencast.fm",
    "feeds.pinecast.com",
    "rss.whooshkaa.com",
    "rss.castbox.fm",
];
const KNOWN_GENERIC_FEED_HOSTS: [&str; 4] =
    ["feeds.feedburner.com", "feeds2.feedburner.com", "feedproxy.google.com", "feeds.npr.org"];
const JSON_FEED_FILENAMES: [&str; 5] =
    ["feed.json", "rss.json", "atom.json", "podcast.json", "jsonfeed.json"];
const NON_FEED_JSON_FILENAMES: [&str; 13] = [
    "api.json",
    "package.json",
    "manifest.json",
    "asset-manifest.json",
    "data.json",
    "config.json",
    "settings.json",
    "swagger.json",
    "openapi.json",
    "search.json",
    "search-index.json",
    "oembed.json",
    "schema.json",
];
pub(crate) const NON_FEED_WEB_EXTENSIONS: [&str; 22] = [
    "html", "htm", "xhtml", "php", "asp", "aspx", "jsp", "css", "js", "json", "png", "jpg", "jpeg",
    "gif", "webp", "avif", "svg", "ico", "pdf", "epub", "txt", "zip",
];
const DEFAULT_SAVED_HOST: &str = "Saved Link";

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

fn is_arxiv_feed_url(url: &Url) -> bool {
    let Some(raw_host) = url.host_str() else {
        return false;
    };
    let host = raw_host.trim_end_matches('.').to_ascii_lowercase();
    let clean_path = url.path().trim_end_matches('/').to_ascii_lowercase();
    match host.as_str() {
        "rss.arxiv.org" => true,
        "export.arxiv.org" if clean_path == "/api/query" => true,
        "arxiv.org" | "www.arxiv.org" | "export.arxiv.org" => clean_path.starts_with("/rss/"),
        _ => false,
    }
}

#[must_use]
pub fn classify_url(url: &Url) -> ContentType {
    if arxiv_pdf_url(url).is_some() {
        ContentType::Paper
    } else if extract_youtube_video_id(url).is_some() || is_direct_video_url(url) {
        ContentType::Video
    } else if is_direct_pdf_url(url) {
        ContentType::Pdf
    } else if is_direct_epub_url(url) {
        ContentType::Epub
    } else if is_direct_audio_url(url) {
        ContentType::Audio
    } else {
        ContentType::Article
    }
}

#[must_use]
pub fn resolve_pdf_url(url: &Url) -> Option<Url> {
    arxiv_pdf_url(url).or_else(|| is_direct_pdf_url(url).then(|| url.clone()))
}

#[must_use]
pub fn resolve_epub_url(url: &Url) -> Option<Url> {
    is_direct_epub_url(url).then(|| url.clone())
}

/// Returns the byte offset of the `%PDF-` magic header when it begins at offset
/// `0..=max_leading_offset`, or `None` otherwise.
#[must_use]
pub(crate) fn find_pdf_header_offset(bytes: &[u8], max_leading_offset: usize) -> Option<usize> {
    const PDF_MAGIC: &[u8; 5] = b"%PDF-";
    if bytes.len() < PDF_MAGIC.len() {
        return None;
    }
    let scan_end = bytes.len().min(max_leading_offset.saturating_add(PDF_MAGIC.len()));
    memchr::memmem::find(&bytes[..scan_end], PDF_MAGIC)
}

pub use crate::epub::is_valid_epub_bytes;

#[must_use]
pub fn is_valid_pdf_bytes(bytes: &[u8]) -> bool {
    has_pdf_magic_header(bytes, 0)
}

/// Returns `true` when `bytes` contains the `%PDF-` magic header starting at offset `0..=max_leading_offset`.
#[must_use]
pub fn has_pdf_magic_header(bytes: &[u8], max_leading_offset: usize) -> bool {
    find_pdf_header_offset(bytes, max_leading_offset).is_some()
}

fn has_non_feed_web_extension(clean_path: &str) -> bool {
    if is_direct_audio_path(clean_path) || is_direct_video_path(clean_path) {
        return true;
    }
    let last_segment = clean_path.rsplit('/').next().unwrap_or("");
    let Some((_, ext)) = last_segment.rsplit_once('.') else {
        return false;
    };
    NON_FEED_WEB_EXTENSIONS.contains(&ext)
}

fn has_path_segment(clean_path: &str, expected: &str) -> bool {
    clean_path.split('/').any(|seg| seg == expected)
}

pub(crate) fn is_disallowed_json_api_path(clean_path: &str) -> bool {
    has_path_segment(clean_path, "wp-json") || has_path_segment(clean_path, "api")
}

pub(crate) fn is_non_feed_json_filename(clean_path: &str) -> bool {
    let last_segment = clean_path.rsplit('/').next().unwrap_or("");
    NON_FEED_JSON_FILENAMES.contains(&last_segment)
}

fn is_json_feed_path(clean_path: &str) -> bool {
    if clean_path.is_empty() || is_disallowed_json_api_path(clean_path) {
        return false;
    }
    if clean_path.ends_with("/feed/json")
        || clean_path.ends_with("/feeds/json")
        || clean_path.ends_with("/podcast/json")
        || clean_path.ends_with("/podcasts/json")
    {
        return true;
    }
    let last_segment = clean_path.rsplit('/').next().unwrap_or("");
    if JSON_FEED_FILENAMES.contains(&last_segment) {
        return true;
    }
    (clean_path.starts_with("/feeds/") || clean_path.contains("/feed/podcast/"))
        && std::path::Path::new(last_segment)
            .extension()
            .is_some_and(|ext| ext.eq_ignore_ascii_case("json"))
        && !NON_FEED_JSON_FILENAMES.contains(&last_segment)
}

fn is_podcast_json_feed_path(clean_path: &str) -> bool {
    if clean_path.is_empty() || is_disallowed_json_api_path(clean_path) {
        return false;
    }
    let last_segment = clean_path.rsplit('/').next().unwrap_or("");
    last_segment == "podcast.json"
        || clean_path.ends_with("/podcast/json")
        || clean_path.ends_with("/podcasts/json")
        || clean_path.ends_with("/podcast/feed.json")
        || clean_path.ends_with("/podcasts/feed.json")
        || (clean_path.contains("/feed/podcast/") && is_json_feed_path(clean_path))
}

fn has_feed_query_param(url: &Url, podcast_only: bool) -> bool {
    let clean_path = url.path().trim_end_matches('/').to_ascii_lowercase();
    let disallow_json = is_disallowed_json_api_path(&clean_path);
    url.query_pairs().any(|(k, v)| {
        if !k.eq_ignore_ascii_case("feed") {
            return false;
        }
        let val = v.trim().to_ascii_lowercase();
        if podcast_only {
            val == "podcast"
        } else {
            matches!(val.as_str(), "rss" | "rss2" | "atom" | "rdf" | "podcast")
                || (!disallow_json && matches!(val.as_str(), "json" | "jsonfeed"))
        }
    })
}

fn is_direct_feed_path(clean_path: &str) -> bool {
    is_json_feed_path(clean_path)
        || FEED_PATH_SUFFIXES.iter().any(|suffix| clean_path.ends_with(suffix))
        || (clean_path.contains("/feed/podcast/") && !has_non_feed_web_extension(clean_path))
        || (clean_path.starts_with("/feeds/") && !has_non_feed_web_extension(clean_path))
}

fn is_blubrry_hosted_podcast_feed_path(host: &str, clean_path: &str) -> bool {
    let is_blubrry_subdomain = host
        .strip_suffix(".blubrry.net")
        .is_some_and(|sub| !sub.is_empty() && !sub.starts_with('.') && !sub.ends_with('.'));
    if !is_blubrry_subdomain || has_non_feed_web_extension(clean_path) {
        return false;
    }
    let Some(slug) = clean_path.strip_prefix("/feed/") else {
        return false;
    };
    !slug.is_empty()
        && !slug.contains('/')
        && !matches!(slug, "rss" | "rss2" | "atom" | "rdf" | "json" | "comments")
}

#[must_use]
pub(crate) fn is_podcast_feed_url(url: &Url) -> bool {
    if is_youtube_any_host(url.host_str())
        || is_arxiv_host(url.host_str())
        || is_feed_subscription_wrapper_url(url)
    {
        return false;
    }
    let Some(raw_host) = url.host_str() else {
        return false;
    };
    let host = raw_host.trim_end_matches('.').to_ascii_lowercase();
    let clean_path = url.path().trim_end_matches('/').to_ascii_lowercase();
    let has_clean_feed_path = !clean_path.is_empty()
        && !clean_path.starts_with("/~")
        && (!has_non_feed_web_extension(&clean_path) || is_json_feed_path(&clean_path));
    if KNOWN_PODCAST_FEED_HOSTS.contains(&host.as_str()) && has_clean_feed_path {
        return true;
    }
    if is_blubrry_hosted_podcast_feed_path(&host, &clean_path) {
        return true;
    }
    if host == "anchor.fm" && clean_path.starts_with("/s/") && clean_path.ends_with("/podcast/rss")
    {
        return true;
    }
    if (host == "omnycontent.com" || host.ends_with(".omnycontent.com"))
        && std::path::Path::new(&clean_path)
            .extension()
            .is_some_and(|ext| ext.eq_ignore_ascii_case("rss"))
    {
        return true;
    }
    if is_podcast_json_feed_path(&clean_path) {
        return true;
    }
    if !has_non_feed_web_extension(&clean_path)
        && (PODCAST_PATH_SUFFIXES.iter().any(|suffix| clean_path.ends_with(suffix))
            || clean_path.contains("/feed/podcast/"))
    {
        return true;
    }
    has_feed_query_param(url, true)
}

fn is_direct_http_feed_url(url: &Url) -> bool {
    if is_feed_subscription_wrapper_url(url) {
        return false;
    }
    if is_youtube_any_host(url.host_str()) {
        return is_youtube_feed_url(url);
    }
    if is_arxiv_host(url.host_str()) {
        return is_arxiv_feed_url(url);
    }
    if is_podcast_feed_url(url) {
        return true;
    }
    let Some(raw_host) = url.host_str() else {
        return false;
    };
    let host = raw_host.trim_end_matches('.').to_ascii_lowercase();
    let clean_path = url.path().trim_end_matches('/').to_ascii_lowercase();
    if KNOWN_GENERIC_FEED_HOSTS.contains(&host.as_str())
        && !clean_path.is_empty()
        && !clean_path.starts_with("/~")
        && (!has_non_feed_web_extension(&clean_path) || is_json_feed_path(&clean_path))
    {
        return true;
    }
    is_direct_feed_path(&clean_path) || has_feed_query_param(url, false)
}

fn infer_feed_type_unwrapped(url: &Url) -> FeedType {
    if is_arxiv_host(url.host_str()) {
        FeedType::Arxiv
    } else if is_youtube_any_host(url.host_str()) {
        FeedType::Youtube
    } else if is_podcast_feed_url(url) {
        FeedType::Podcast
    } else {
        FeedType::Rss
    }
}

fn infer_feed_type_from_unwrapped(raw_url: &str) -> Option<FeedType> {
    let (unwrapped, kind) = unwrap_feed_subscription_url_with_kind(raw_url)?;
    if let Ok(parsed) = Url::parse(&unwrapped) {
        let inner = infer_feed_type_unwrapped(&parsed);
        if inner != FeedType::Rss {
            return Some(inner);
        }
    }
    Some(if kind == FeedSubscriptionSchemeKind::Podcast {
        FeedType::Podcast
    } else {
        FeedType::Rss
    })
}

#[must_use]
pub(crate) fn infer_feed_type(url: &Url) -> FeedType {
    infer_feed_type_from_unwrapped(url.as_str()).unwrap_or_else(|| infer_feed_type_unwrapped(url))
}

/// Returns `true` when `raw_url` parses as an HTTP(S) URL hosted on an arXiv domain.
#[must_use]
pub fn is_arxiv_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).is_some_and(|u| is_arxiv_host(u.host_str()))
}

/// Returns `true` when `raw_url` parses as an HTTP(S) arXiv paper URL (`/abs/` or `/pdf/`).
#[must_use]
pub fn is_arxiv_paper_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url)
        .is_some_and(|u| is_arxiv_host(u.host_str()) && classify_url(&u) == ContentType::Paper)
}

/// Returns `true` when `raw_url` parses as an HTTP(S) URL hosted on a `YouTube` domain.
#[must_use]
pub fn is_youtube_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).is_some_and(|u| is_youtube_any_host(u.host_str()))
}

/// Returns `true` when `raw_url` parses as an HTTP(S) `YouTube` Atom feed URL.
#[must_use]
pub fn is_youtube_feed_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).is_some_and(|u| is_youtube_feed_url(&u))
}

/// Infers the [`FeedType`] for a raw URL, subscription wrapper URL, or `YouTube` handle/channel
/// input string.
#[must_use]
pub fn infer_feed_type_str(raw_url: &str) -> FeedType {
    if let Some(inferred) = infer_feed_type_from_unwrapped(raw_url) {
        return inferred;
    }
    parse_http_url(raw_url).map_or_else(
        || if is_youtube_channel_or_feed(raw_url) { FeedType::Youtube } else { FeedType::Rss },
        |parsed| infer_feed_type_unwrapped(&parsed),
    )
}

/// Returns `true` when `raw_url` (or relative path fallback) points directly to an audio file.
#[must_use]
pub fn is_direct_audio_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).map_or_else(
        || is_direct_audio_path(&fallback_clean_path(raw_url)),
        |u| is_direct_audio_url(&u),
    )
}

/// Returns `true` when `raw_url` (or relative path fallback) points directly to a video file.
#[must_use]
pub fn is_direct_video_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).map_or_else(
        || is_direct_video_path(&fallback_clean_path(raw_url)),
        |u| is_direct_video_url(&u),
    )
}

/// Infers the [`ContentType`] for a raw URL string, falling back to extension/path classification
/// for non-HTTP(S) schemes (such as `localpdf://` or relative media paths).
#[must_use]
pub fn infer_content_type_str(raw_url: &str) -> ContentType {
    parse_http_url(raw_url).map_or_else(
        || {
            let clean = fallback_clean_path(raw_url);
            if is_direct_pdf_path(&clean) {
                ContentType::Pdf
            } else if is_direct_epub_path(&clean) {
                ContentType::Epub
            } else if is_direct_audio_path(&clean) {
                ContentType::Audio
            } else if is_direct_video_path(&clean) {
                ContentType::Video
            } else {
                ContentType::Article
            }
        },
        |u| classify_url(&u),
    )
}

/// Returns `true` when `raw_url` is a feed/podcast subscription wrapper URL, a `YouTube` Atom
/// feed, an arXiv feed, a known feed/podcast host URL, or a direct RSS/Atom/podcast feed path.
#[must_use]
pub fn is_direct_feed_url(raw_url: &str) -> bool {
    let trimmed = raw_url.trim();
    if unwrap_feed_subscription_url(trimmed).is_some() {
        return true;
    }
    if let Some(parsed) = parse_http_url(trimmed) {
        return is_direct_http_feed_url(&parsed);
    }
    if !trimmed.contains("://")
        && !trimmed.starts_with('/')
        && !trimmed.chars().any(char::is_whitespace)
        && let Some(parsed) = parse_http_url(&format!("https://{trimmed}"))
        && is_feed_subscription_wrapper_url(&parsed)
    {
        return false;
    }
    let clean_path = fallback_clean_path(trimmed);
    is_direct_feed_path(&clean_path)
}

/// Returns `true` when `raw_url` is either a `YouTube` channel/playlist/feed input or a direct
/// feed URL.
#[must_use]
pub fn is_likely_feed_url(raw_url: &str) -> bool {
    let trimmed = raw_url.trim();
    is_youtube_channel_or_feed(trimmed) || is_direct_feed_url(trimmed)
}

/// Extracts a human-readable fallback title for a URL (`"YouTube Playlist"`, `"YouTube Channel"`,
/// stripped hostname, or `"Saved Link"`).
#[must_use]
pub fn extract_host_title(raw_url: &str) -> String {
    let trimmed = raw_url.trim();
    let unwrapped = unwrap_feed_subscription_url(trimmed);
    let effective = unwrapped.as_deref().unwrap_or(trimmed);
    if extract_youtube_playlist_id_lenient(effective).is_some() {
        return "YouTube Playlist".to_owned();
    }
    if is_youtube_channel_or_feed(effective) {
        return "YouTube Channel".to_owned();
    }
    crate::url_guard::extract_clean_domain_opt(effective)
        .unwrap_or_else(|| DEFAULT_SAVED_HOST.to_owned())
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_url_classification_and_pdf_resolution() {
        let arxiv = Url::parse("https://arxiv.org/abs/2301.07041v2").unwrap();
        assert_eq!(classify_url(&arxiv), ContentType::Paper);
        assert_eq!(
            resolve_pdf_url(&arxiv).unwrap().as_str(),
            "https://arxiv.org/pdf/2301.07041v2.pdf"
        );

        let pdf = Url::parse("https://example.com/papers/whitepaper.pdf").unwrap();
        assert_eq!(classify_url(&pdf), ContentType::Pdf);
        assert_eq!(resolve_pdf_url(&pdf).unwrap().as_str(), pdf.as_str());

        let yt = Url::parse("https://youtu.be/dQw4w9WgXcQ").unwrap();
        assert_eq!(classify_url(&yt), ContentType::Video);
        assert!(resolve_pdf_url(&yt).is_none());

        assert!(has_pdf_magic_header(b"%PDF-1.7", 0));
        assert!(is_valid_pdf_bytes(b"%PDF-1.7"));
        assert!(!is_valid_pdf_bytes(b"junk%PDF-1.7"));
        assert!(!has_pdf_magic_header(b"junk%PDF-1.7", 0));
        assert!(!has_pdf_magic_header(b"junk%PDF-1.7", 3));
        assert!(has_pdf_magic_header(b"junk%PDF-1.7", 4));
        assert_eq!(find_pdf_header_offset(b"junk%PDF-1.7", 4), Some(4));
        assert!(has_pdf_magic_header(b"junk%PDF-1.7", 16));

        assert!(is_likely_feed_url("https://rss.arxiv.org/rss/cs.AI"));
        assert!(is_likely_feed_url("https://export.arxiv.org/api/query?search_query=cat:cs.LG"));
        assert!(!is_likely_feed_url("https://arxiv.org/abs/2603.11842"));
        assert_eq!(
            extract_host_title(
                "https://www.youtube.com/feeds/videos.xml?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA"
            ),
            "YouTube Channel"
        );
        assert_eq!(
            extract_host_title("https://www.youtube.com/playlist?list=PL123456"),
            "YouTube Playlist"
        );
        assert_eq!(extract_host_title("https://youtu.be/feeds/videos.xml"), "youtu.be");
        assert_eq!(extract_host_title("not a url"), "Saved Link");

        let nocookie_str = "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ";
        let nocookie_url = Url::parse(nocookie_str).unwrap();
        assert!(crate::media_urls::is_youtube_url(&nocookie_url));
        assert_eq!(infer_feed_type(&nocookie_url), FeedType::Youtube);

        assert!(is_arxiv_url_str("https://arxiv.org/abs/2301.07041"));
        assert!(is_arxiv_paper_url_str("https://arxiv.org/abs/2301.07041"));
        assert!(!is_arxiv_paper_url_str("https://rss.arxiv.org/rss/cs.AI"));
        assert!(is_youtube_url_str(nocookie_str));
        assert!(is_youtube_feed_url_str(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"
        ));
        assert_eq!(infer_feed_type_str("https://rss.arxiv.org/rss/cs.AI"), FeedType::Arxiv);
        assert_eq!(infer_feed_type_str(nocookie_str), FeedType::Youtube);
        assert_eq!(infer_feed_type_str("@3Blue1Brown"), FeedType::Youtube);
        assert_eq!(infer_content_type_str("https://arxiv.org/abs/2301.07041"), ContentType::Paper);
        assert_eq!(infer_content_type_str("localpdf://doc.pdf"), ContentType::Pdf);
        assert_eq!(infer_content_type_str("localpdf://doc-1"), ContentType::Article);
        assert_eq!(infer_content_type_str("/episodes/ep1.mp3?token=1"), ContentType::Audio);
        assert_eq!(infer_content_type_str("/clips/demo.webm#t=10"), ContentType::Video);
        assert!(is_direct_audio_url_str("/episodes/ep1.mp3?token=1"));
        assert!(is_direct_video_url_str("https://cdn.example.com/clip.webm"));
    }

    #[test]
    fn test_podcast_and_subscription_feed_url_classification_and_negative_guards() {
        // Subscription wrapper URLs
        for (url, expected_type) in [
            (
                "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
                FeedType::Podcast,
            ),
            ("http://www.subscribeonandroid.com/example.com/show?format=rss", FeedType::Podcast),
            ("pcast://oxfordacademic.blubrry.net/feed/podcast/", FeedType::Podcast),
            ("itpc://example.com/show", FeedType::Podcast),
            ("podcast://example.com/show", FeedType::Podcast),
            ("podcasts://example.com/show", FeedType::Podcast),
            ("feed://blog.example.com/rss.xml", FeedType::Rss),
            ("feed:https://blog.example.com/atom.xml", FeedType::Rss),
            ("feed:http://blog.example.com/rss", FeedType::Rss),
            ("rss://blog.example.com/feed", FeedType::Rss),
            ("feed://oxfordacademic.blubrry.net/feed/podcast/", FeedType::Podcast),
        ] {
            assert!(is_direct_feed_url(url), "expected direct feed for {url}");
            assert!(is_likely_feed_url(url), "expected likely feed for {url}");
            assert_eq!(infer_feed_type_str(url), expected_type, "feed type mismatch for {url}");
        }

        // Podcast & RSS path patterns + known hosts
        for (url, expected_type) in [
            ("https://oxfordacademic.blubrry.net/feed/podcast", FeedType::Podcast),
            ("https://oxfordacademic.blubrry.net/feed/podcast/", FeedType::Podcast),
            ("https://example.com/feed/podcast/my-show/", FeedType::Podcast),
            ("https://example.com/feed/mp3", FeedType::Podcast),
            ("https://example.com/feed/atom/", FeedType::Rss),
            ("https://example.com/feed/rss", FeedType::Rss),
            ("https://example.com/podcast/rss", FeedType::Podcast),
            ("https://example.com/podcast/feed/", FeedType::Podcast),
            ("https://example.com/feeds/all", FeedType::Rss),
            ("https://blog.blogspot.com/feeds/posts/default", FeedType::Rss),
            ("https://example.com/?feed=rss2", FeedType::Rss),
            ("https://example.com/?feed=podcast", FeedType::Podcast),
            ("https://feeds.megaphone.fm/vergecast", FeedType::Podcast),
            ("https://feeds.simplecast.com/54nAGcIl", FeedType::Podcast),
            ("https://feeds.transistor.fm/my-show", FeedType::Podcast),
            ("https://feeds.buzzsprout.com/123456.rss", FeedType::Podcast),
            ("https://rss.buzzsprout.com/123456.rss", FeedType::Podcast),
            ("https://feeds.libsyn.com/123456/rss", FeedType::Podcast),
            ("https://feeds.acast.com/public/shows/my-show", FeedType::Podcast),
            ("https://feeds.captivate.fm/my-show/", FeedType::Podcast),
            ("https://feeds.npr.org/510289/podcast.xml", FeedType::Podcast),
            ("https://feeds.npr.org/1001/rss.xml", FeedType::Rss),
            ("https://feeds.feedburner.com/daringfireball/main", FeedType::Rss),
            ("https://rss.art19.com/the-daily", FeedType::Podcast),
            ("https://anchor.fm/s/123456/podcast/rss", FeedType::Podcast),
            ("https://omnycontent.com/d/playlist/abc/def/playlist.rss", FeedType::Podcast),
        ] {
            assert!(is_direct_feed_url(url), "expected direct feed for {url}");
            assert!(is_likely_feed_url(url), "expected likely feed for {url}");
            assert_eq!(infer_feed_type_str(url), expected_type, "feed type mismatch for {url}");
        }

        // Negative cases: ordinary web pages, media/asset files on feed hosts, FeedBurner/FeedProxy
        // tracking paths, bare wrapper/host roots, and spoofed paths
        for non_feed in [
            "https://subscribeonandroid.com/",
            "https://subscribeonandroid.com/about",
            "https://example.com/podcast/episode-1",
            "https://example.com/podcasts/best-shows",
            "https://example.com/rss-reader-guide",
            "https://example.com/feeds/",
            "https://example.com/feeds/about.html",
            "https://example.com/?feed=comments-rss2",
            "https://feeds.megaphone.fm/",
            "https://feeds.megaphone.fm/episode-1.mp3",
            "https://feeds.megaphone.fm/episode-1.opus",
            "https://feeds.megaphone.fm/clip.webm",
            "https://feeds.podtrac.com/abc/ep1.mp3",
            "https://feeds.libsyn.com/logo.png",
            "https://feeds.libsyn.com/cover.avif",
            "https://feeds.acast.com/about.html",
            "https://feeds.feedburner.com/",
            "https://feeds.feedburner.com/robots.txt",
            "https://feeds.feedburner.com/~ff/daringfireball?a=123",
            "https://feedproxy.google.com/~r/blog/~3/abc/post.html",
            "https://feedburner.google.com/fb/a/mailverify?uri=example",
            "https://example.com/feed/podcast/ep1.opus",
            "https://example.com/feeds/clip.webm",
            "https://example.com/feeds/notes.txt",
            "https://anchor.fm/my-show",
            "https://evil.example/arxiv.org/rss/cs.LG",
        ] {
            assert!(!is_direct_feed_url(non_feed), "unexpected direct feed for {non_feed}");
            assert!(!is_likely_feed_url(non_feed), "unexpected likely feed for {non_feed}");
            assert_eq!(infer_feed_type_str(non_feed), FeedType::Rss, "type for {non_feed}");
        }

        assert_eq!(
            extract_host_title(
                "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/"
            ),
            "oxfordacademic.blubrry.net"
        );
        assert_eq!(
            extract_host_title("pcast://oxfordacademic.blubrry.net/feed/podcast/"),
            "oxfordacademic.blubrry.net"
        );
    }

    #[test]
    fn test_blubrry_hosted_channels_and_google_podcasts_classification() {
        for (url, expected_type) in [
            (
                "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8",
                FeedType::Podcast,
            ),
            (
                "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8/?sa=X&ved=1",
                FeedType::Podcast,
            ),
            (
                "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
                FeedType::Podcast,
            ),
            (
                "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast",
                FeedType::Podcast,
            ),
            ("https://oxfordacademic.blubrry.net/feed/", FeedType::Rss),
            ("https://oxfordacademic.blubrry.net/feed/rss", FeedType::Rss),
            ("https://oxfordacademic.blubrry.net/feed/json", FeedType::Rss),
        ] {
            assert!(is_direct_feed_url(url), "expected direct feed for {url}");
            assert!(is_likely_feed_url(url), "expected likely feed for {url}");
            assert_eq!(infer_feed_type_str(url), expected_type, "feed type mismatch for {url}");
        }

        for non_feed in [
            "https://podcasts.google.com/",
            "https://podcasts.google.com/feed",
            "https://podcasts.google.com/feed/",
            "https://podcasts.google.com/feed/podcast",
            "https://podcasts.google.com/feed/!!!",
            "https://podcasts.google.com/feed/aGVsbG8=",
            "podcasts.google.com/feed/",
            "podcasts.google.com/feed/podcast",
            "subscribeonandroid.com/feed/podcast",
            "https://oxfordacademic.blubrry.net/",
            "https://oxfordacademic.blubrry.net/about-us/",
            "https://oxfordacademic.blubrry.net/subscribe-to-the-vsi-podcast/",
            "https://oxfordacademic.blubrry.net/wp-json/wp/v2/posts",
            "https://oxfordacademic.blubrry.net/feed/logo.png",
            "https://oxfordacademic.blubrry.net/feed/ep1.mp3",
            "https://oxfordacademic.blubrry.net/feed/comments/",
            "https://oxfordacademic.blubrry.net/feed/the-show/comments/",
            "https://oxfordacademic.blubrry.net/feed/a/b",
            "https://blubrry.net/feed/some-show/",
        ] {
            assert!(!is_direct_feed_url(non_feed), "unexpected direct feed for {non_feed}");
            assert!(!is_likely_feed_url(non_feed), "unexpected likely feed for {non_feed}");
            assert_eq!(infer_feed_type_str(non_feed), FeedType::Rss, "type for {non_feed}");
        }

        assert_eq!(
            extract_host_title(
                "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8"
            ),
            "oxfordacademic.blubrry.net"
        );
    }

    #[test]
    fn test_json_feed_url_classification_positive_and_negative_guards() {
        for (url, expected_type) in [
            ("https://example.com/feed.json", FeedType::Rss),
            ("https://example.com/blog/feed.json", FeedType::Rss),
            ("https://example.com/rss.json", FeedType::Rss),
            ("https://example.com/atom.json", FeedType::Rss),
            ("https://example.com/jsonfeed.json", FeedType::Rss),
            ("https://example.com/podcast.json", FeedType::Podcast),
            ("https://example.com/show/podcast.json", FeedType::Podcast),
            ("https://example.com/podcast/feed.json", FeedType::Podcast),
            ("https://example.com/podcasts/feed.json", FeedType::Podcast),
            ("https://example.com/feed/json", FeedType::Rss),
            ("https://example.com/feed/json/", FeedType::Rss),
            ("https://daringfireball.net/feeds/json", FeedType::Rss),
            ("https://example.com/feeds/index.json", FeedType::Rss),
            ("https://example.com/feeds/main.json", FeedType::Rss),
            ("https://example.com/feeds/blog/posts.json", FeedType::Rss),
            ("https://example.com/podcast/json", FeedType::Podcast),
            ("https://example.com/feed/podcast/show.json", FeedType::Podcast),
            ("https://feeds.megaphone.fm/feed.json", FeedType::Podcast),
            ("https://example.com/?feed=json", FeedType::Rss),
            ("feed://example.com/podcast.json", FeedType::Podcast),
        ] {
            assert!(is_direct_feed_url(url), "expected direct JSON feed for {url}");
            assert!(is_likely_feed_url(url), "expected likely JSON feed for {url}");
            assert_eq!(infer_feed_type_str(url), expected_type, "feed type mismatch for {url}");
        }

        for non_feed in [
            "https://docs.example.com/index.json",
            "https://site.example.com/search/index.json",
            "https://example.com/api.json",
            "https://example.com/package.json",
            "https://example.com/manifest.json",
            "https://example.com/asset-manifest.json",
            "https://example.com/data.json",
            "https://example.com/config.json",
            "https://example.com/search.json",
            "https://example.com/search-index.json",
            "https://example.com/oembed.json",
            "https://example.com/schema.json",
            "https://example.com/swagger.json",
            "https://example.com/openapi.json",
            "https://example.com/wp-json/wp/v2/posts",
            "https://example.com/wp-json/wp/v2/posts.json",
            "https://example.com/wp-json/feed.json",
            "https://example.com/wp-json/wp/v2/posts?feed=json",
            "https://example.com/api/v1/users.json",
            "https://example.com/api/v1/index.json",
            "https://example.com/api/feed.json",
            "https://example.com/api/posts?feed=jsonfeed",
            "https://example.com/feeds/config.json",
            "https://example.com/feeds/search.json",
            "https://example.com/feeds/api.json",
            "https://example.com/feeds/.json",
            "https://feeds.megaphone.fm/manifest.json",
            "https://feeds.megaphone.fm/api.json",
        ] {
            assert!(!is_direct_feed_url(non_feed), "unexpected JSON feed for {non_feed}");
            assert!(!is_likely_feed_url(non_feed), "unexpected likely JSON feed for {non_feed}");
            assert_eq!(infer_feed_type_str(non_feed), FeedType::Rss, "type for {non_feed}");
        }
    }

    #[test]
    fn test_epub_url_classification_and_resolution() {
        let epub_url = Url::parse("https://example.org/books/pride.epub").expect("valid url");
        assert_eq!(classify_url(&epub_url), ContentType::Epub);
        assert_eq!(resolve_epub_url(&epub_url).as_ref(), Some(&epub_url));
        assert_eq!(
            infer_content_type_str("https://example.org/books/PRIDE.EPUB?dl=1"),
            ContentType::Epub
        );
        assert_eq!(infer_content_type_str("local/book.epub"), ContentType::Epub);

        let html_url = Url::parse("https://example.org/books/pride.html").expect("valid url");
        assert_eq!(classify_url(&html_url), ContentType::Article);
        assert_eq!(resolve_epub_url(&html_url), None);
    }
}
