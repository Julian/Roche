use url::Url;

use crate::{
    domain::{ContentType, FeedType},
    media_urls::{
        arxiv_pdf_url, extract_youtube_playlist_id_lenient, extract_youtube_video_id,
        is_arxiv_host, is_direct_audio_url, is_direct_pdf_url, is_direct_video_url,
        is_youtube_any_host, is_youtube_channel_or_feed, is_youtube_feed_url,
    },
};

const FEED_PATH_SUFFIXES: [&str; 6] = [".xml", ".rss", ".atom", "/rss", "/feed", "/atom"];
const AUDIO_EXTENSIONS: [&str; 8] =
    [".mp3", ".m4a", ".aac", ".ogg", ".oga", ".opus", ".wav", ".flac"];
const VIDEO_EXTENSIONS: [&str; 4] = [".mp4", ".m4v", ".webm", ".mov"];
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

#[must_use]
pub fn is_valid_pdf_bytes(bytes: &[u8]) -> bool {
    bytes.starts_with(b"%PDF-")
}

/// Returns `true` when `bytes` contains the `%PDF-` magic header starting at offset `0..=max_leading_offset`.
#[must_use]
pub fn has_pdf_magic_header(bytes: &[u8], max_leading_offset: usize) -> bool {
    let magic = b"%PDF-";
    if bytes.len() < magic.len() {
        return false;
    }
    let max_start = (bytes.len() - magic.len()).min(max_leading_offset);
    (0..=max_start).any(|offset| bytes[offset..].starts_with(magic))
}

#[cfg(test)]
#[must_use]
pub(crate) fn infer_feed_type(url: &Url) -> FeedType {
    if is_arxiv_host(url.host_str()) {
        FeedType::Arxiv
    } else if crate::media_urls::is_youtube_url(url) {
        FeedType::Youtube
    } else {
        FeedType::Rss
    }
}

/// Returns `true` when `raw_url` is an HTTP(S) URL hosted on an arXiv domain.
#[must_use]
pub fn is_arxiv_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).is_some_and(|u| is_arxiv_host(u.host_str()))
}

/// Returns `true` when `raw_url` is an HTTP(S) arXiv `/abs/` or `/pdf/` paper URL with a valid ID.
#[must_use]
pub fn is_arxiv_paper_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).is_some_and(|u| arxiv_pdf_url(&u).is_some())
}

/// Returns `true` when `raw_url` is an HTTP(S) URL on any `YouTube` host (including `youtu.be`
/// and `youtube-nocookie.com`).
#[must_use]
pub fn is_youtube_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).is_some_and(|u| is_youtube_any_host(u.host_str()))
}

/// Returns `true` when `raw_url` is an HTTP(S) `YouTube` `/feeds/videos.xml` Atom feed URL.
#[must_use]
pub fn is_youtube_feed_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).is_some_and(|u| is_youtube_feed_url(&u))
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

/// Infers the [`FeedType`] from a raw feed URL, `YouTube` handle, or channel ID string.
#[must_use]
pub fn infer_feed_type_str(raw_url: &str) -> FeedType {
    parse_http_url(raw_url).map_or_else(
        || if is_youtube_channel_or_feed(raw_url) { FeedType::Youtube } else { FeedType::Rss },
        |parsed| {
            if is_arxiv_host(parsed.host_str()) {
                FeedType::Arxiv
            } else if is_youtube_channel_or_feed(raw_url) || is_youtube_any_host(parsed.host_str())
            {
                FeedType::Youtube
            } else {
                FeedType::Rss
            }
        },
    )
}

/// Returns `true` when `raw_url` points to a direct audio file extension.
#[must_use]
pub fn is_direct_audio_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).map_or_else(
        || {
            let clean = fallback_clean_path(raw_url);
            AUDIO_EXTENSIONS.iter().any(|ext| clean.ends_with(ext))
        },
        |u| is_direct_audio_url(&u),
    )
}

/// Returns `true` when `raw_url` points to a direct video file extension.
#[must_use]
pub fn is_direct_video_url_str(raw_url: &str) -> bool {
    parse_http_url(raw_url).map_or_else(
        || {
            let clean = fallback_clean_path(raw_url);
            VIDEO_EXTENSIONS.iter().any(|ext| clean.ends_with(ext))
        },
        |u| is_direct_video_url(&u),
    )
}

/// Classifies a raw URL string into a [`ContentType`], falling back to path-extension detection
/// when `raw_url` is not a full HTTP(S) URL.
#[must_use]
pub fn infer_content_type_str(raw_url: &str) -> ContentType {
    parse_http_url(raw_url).map_or_else(
        || {
            let clean = fallback_clean_path(raw_url);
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
    )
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
    let parsed_host = Url::parse(trimmed)
        .ok()
        .and_then(|u| u.host_str().map(str::to_owned))
        .map(|h| {
            let norm = h.trim_end_matches('.').to_ascii_lowercase();
            norm.strip_prefix("www.")
                .filter(|rest| rest.contains('.'))
                .unwrap_or(norm.as_str())
                .to_owned()
        })
        .filter(|h| !h.is_empty());
    parsed_host.unwrap_or_else(|| DEFAULT_SAVED_HOST.to_owned())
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
        assert!(!has_pdf_magic_header(b"junk%PDF-1.7", 0));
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
        assert_eq!(infer_feed_type(&nocookie_url), FeedType::Youtube);
        assert_eq!(infer_feed_type_str(nocookie_str), FeedType::Youtube);
    }
}
