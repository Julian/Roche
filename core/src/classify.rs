use url::Url;

use crate::{
    domain::{ContentType, FeedType},
    media_urls::{
        arxiv_pdf_url, extract_youtube_playlist_id_lenient, extract_youtube_video_id,
        is_arxiv_host, is_direct_audio_path, is_direct_audio_url, is_direct_pdf_path,
        is_direct_pdf_url, is_direct_video_path, is_direct_video_url, is_youtube_any_host,
        is_youtube_channel_or_feed, is_youtube_feed_url,
    },
};

const FEED_PATH_SUFFIXES: [&str; 6] = [".xml", ".rss", ".atom", "/rss", "/feed", "/atom"];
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

#[must_use]
pub fn is_valid_pdf_bytes(bytes: &[u8]) -> bool {
    has_pdf_magic_header(bytes, 0)
}

/// Returns `true` when `bytes` contains the `%PDF-` magic header starting at offset `0..=max_leading_offset`.
#[must_use]
pub fn has_pdf_magic_header(bytes: &[u8], max_leading_offset: usize) -> bool {
    find_pdf_header_offset(bytes, max_leading_offset).is_some()
}

#[must_use]
pub(crate) fn infer_feed_type(url: &Url) -> FeedType {
    if is_arxiv_host(url.host_str()) {
        FeedType::Arxiv
    } else if is_youtube_any_host(url.host_str()) {
        FeedType::Youtube
    } else {
        FeedType::Rss
    }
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

/// Infers the [`FeedType`] for a raw URL or `YouTube` handle/channel input string.
#[must_use]
pub fn infer_feed_type_str(raw_url: &str) -> FeedType {
    parse_http_url(raw_url).map_or_else(
        || if is_youtube_channel_or_feed(raw_url) { FeedType::Youtube } else { FeedType::Rss },
        |parsed| infer_feed_type(&parsed),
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

/// Returns `true` when `raw_url` points directly to a `YouTube` Atom feed, an arXiv feed, or a
/// path ending in `.xml`, `.rss`, `.atom`, `/rss`, `/feed`, or `/atom`.
#[must_use]
pub fn is_direct_feed_url(raw_url: &str) -> bool {
    let trimmed = raw_url.trim();
    if let Some(parsed) = parse_http_url(trimmed) {
        let clean_path = parsed.path().trim_end_matches('/').to_ascii_lowercase();
        return is_youtube_feed_url(&parsed)
            || is_arxiv_feed_url(&parsed)
            || FEED_PATH_SUFFIXES.iter().any(|suffix| clean_path.ends_with(suffix));
    }
    let clean_path = fallback_clean_path(trimmed);
    FEED_PATH_SUFFIXES.iter().any(|suffix| clean_path.ends_with(suffix))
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
    if extract_youtube_playlist_id_lenient(trimmed).is_some() {
        return "YouTube Playlist".to_owned();
    }
    if is_youtube_channel_or_feed(trimmed) {
        return "YouTube Channel".to_owned();
    }
    crate::url_guard::extract_clean_domain_opt(trimmed)
        .unwrap_or_else(|| DEFAULT_SAVED_HOST.to_owned())
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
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
}
