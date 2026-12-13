use std::path::Path;

use anyhow::Result;
use url::Url;

use crate::url_guard::parse_public_url;

#[must_use]
pub fn is_arxiv_host(host: Option<&str>) -> bool {
    host.is_some_and(|raw| {
        let trimmed = raw.trim_end_matches('.');
        trimmed.eq_ignore_ascii_case("arxiv.org")
            || trimmed.eq_ignore_ascii_case("www.arxiv.org")
            || trimmed.eq_ignore_ascii_case("rss.arxiv.org")
            || trimmed.eq_ignore_ascii_case("export.arxiv.org")
    })
}

#[must_use]
pub fn is_valid_arxiv_id(candidate: &str) -> bool {
    !candidate.is_empty()
        && candidate.len() <= 64
        && !candidate.contains("..")
        && !candidate.starts_with('/')
        && !candidate.ends_with('/')
        && !candidate.starts_with('.')
        && !candidate.ends_with('.')
        && candidate.matches('/').count() <= 1
        && candidate
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-' | b'/'))
}

#[must_use]
pub fn extract_arxiv_id(url_or_id: &str) -> Option<String> {
    let trimmed = url_or_id.trim();
    let is_http = trimmed.get(..7).is_some_and(|p| p.eq_ignore_ascii_case("http://"))
        || trimmed.get(..8).is_some_and(|p| p.eq_ignore_ascii_case("https://"));
    if is_http {
        let parsed = Url::parse(trimmed).ok()?;
        if !is_arxiv_host(parsed.host_str()) {
            return None;
        }
        let path = parsed.path();
        if !path.starts_with("/abs/") && !path.starts_with("/pdf/") {
            return None;
        }
    }
    let stripped_oai = trimmed
        .strip_prefix("oai:arXiv.org:")
        .or_else(|| trimmed.strip_prefix("arXiv:"))
        .or_else(|| trimmed.strip_prefix("arxiv:"))
        .unwrap_or(trimmed);

    let id_part = stripped_oai
        .find("/abs/")
        .map(|idx| &stripped_oai[idx + "/abs/".len()..])
        .or_else(|| stripped_oai.find("/pdf/").map(|idx| &stripped_oai[idx + "/pdf/".len()..]))
        .unwrap_or(stripped_oai);

    let cleaned = id_part.split(&['?', '#'][..]).next().unwrap_or(id_part);
    let cleaned = if cleaned.len() > 4
        && cleaned.as_bytes()[cleaned.len() - 4..].eq_ignore_ascii_case(b".pdf")
    {
        &cleaned[..cleaned.len() - 4]
    } else {
        cleaned
    }
    .trim_matches('/');

    is_valid_arxiv_id(cleaned).then(|| cleaned.to_string())
}

/// Strips a trailing arXiv version suffix (`v1`, `v2`, ...) from an arXiv identifier
/// (for example `"2301.07041v2"` -> `"2301.07041"`, `"hep-th/9901001v1"` -> `"hep-th/9901001"`).
#[must_use]
pub fn strip_arxiv_version(arxiv_id: &str) -> &str {
    let trimmed = arxiv_id.trim();
    if let Some((base, suffix)) = trimmed.rsplit_once(['v', 'V'])
        && !base.is_empty()
        && !suffix.is_empty()
        && suffix.bytes().all(|b| b.is_ascii_digit())
    {
        return base;
    }
    trimmed
}

/// Canonicalizes an arXiv `/abs/` or `/pdf/` URL to HTTPS without a `vN` version suffix
/// (`https://arxiv.org/abs/<id>`) so Rust and Android generate identical deterministic item UUIDs.
#[must_use]
pub fn canonical_arxiv_abstract_url(raw_url: &Url) -> Option<Url> {
    if !matches!(raw_url.scheme(), "http" | "https") {
        return None;
    }
    let path = raw_url.path();
    if !is_arxiv_host(raw_url.host_str())
        || (!path.starts_with("/abs/") && !path.starts_with("/pdf/"))
    {
        return None;
    }
    let arxiv_id = extract_arxiv_id(raw_url.as_str())?;
    let versionless = strip_arxiv_version(&arxiv_id);
    if !is_valid_arxiv_id(versionless) {
        return None;
    }
    Url::parse(&format!("https://arxiv.org/abs/{versionless}")).ok()
}

#[must_use]
pub(crate) fn arxiv_pdf_url(paper_url: &Url) -> Option<Url> {
    if !is_arxiv_host(paper_url.host_str()) {
        return None;
    }
    let path = paper_url.path();
    if !path.starts_with("/abs/") && !path.starts_with("/pdf/") {
        return None;
    }
    let arxiv_id = extract_arxiv_id(paper_url.as_str())?;
    if !is_valid_arxiv_id(&arxiv_id) {
        return None;
    }
    Url::parse(&format!("https://arxiv.org/pdf/{arxiv_id}.pdf")).ok()
}

fn is_youtube_web_host(host: Option<&str>) -> bool {
    host.is_some_and(|raw| {
        let trimmed = raw.trim_end_matches('.');
        trimmed.eq_ignore_ascii_case("youtube.com")
            || trimmed.eq_ignore_ascii_case("www.youtube.com")
            || trimmed.eq_ignore_ascii_case("m.youtube.com")
            || trimmed.eq_ignore_ascii_case("music.youtube.com")
    })
}

#[must_use]
fn is_youtu_be_host(host: Option<&str>) -> bool {
    host.is_some_and(|raw| {
        let trimmed = raw.trim_end_matches('.');
        trimmed.eq_ignore_ascii_case("youtu.be") || trimmed.eq_ignore_ascii_case("www.youtu.be")
    })
}

/// Returns `true` for canonical `YouTube` hosts (`youtube.com`, `www.youtube.com`,
/// `m.youtube.com`, `music.youtube.com`) as well as `youtu.be` / `www.youtu.be` short links.
#[must_use]
pub fn is_youtube_host(host: Option<&str>) -> bool {
    is_youtube_web_host(host) || is_youtu_be_host(host)
}

#[cfg(test)]
#[must_use]
pub(crate) fn is_youtube_url(url: &Url) -> bool {
    is_youtube_host(url.host_str())
}

#[must_use]
pub fn is_youtube_feed_url(url: &Url) -> bool {
    is_youtube_web_host(url.host_str()) && url.path() == "/feeds/videos.xml"
}

#[must_use]
pub fn is_valid_youtube_channel_id(candidate: &str) -> bool {
    candidate.len() == 24
        && candidate.starts_with("UC")
        && candidate.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// Validates a bare `YouTube` `@handle` (e.g. `"@3Blue1Brown"`), rejecting empty handles,
/// whitespace, and path/query/delimiter characters.
#[must_use]
pub(crate) fn is_valid_youtube_handle(candidate: &str) -> bool {
    let Some(name) = candidate.strip_prefix('@') else {
        return false;
    };
    let char_count = name.chars().count();
    (1..=64).contains(&char_count)
        && name.chars().all(|c| c.is_alphanumeric() || matches!(c, '_' | '-' | '.'))
}

#[must_use]
pub fn is_valid_youtube_video_id(candidate: &str) -> bool {
    !candidate.is_empty()
        && candidate.len() <= 64
        && candidate.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

#[must_use]
pub fn extract_youtube_channel_id(input: &str) -> Option<String> {
    let trimmed = input.trim();

    if is_valid_youtube_channel_id(trimmed) {
        return Some(trimmed.to_string());
    }

    let parsed = Url::parse(trimmed).ok()?;
    if !is_youtube_web_host(parsed.host_str()) {
        return None;
    }

    for (key, value) in parsed.query_pairs() {
        if key == "channel_id" && is_valid_youtube_channel_id(&value) {
            return Some(value.into_owned());
        }
    }

    let mut segments = parsed.path_segments()?;
    while let Some(seg) = segments.next() {
        if seg.eq_ignore_ascii_case("channel")
            && let Some(candidate) = segments.next()
            && is_valid_youtube_channel_id(candidate)
        {
            return Some(candidate.to_string());
        }
    }

    None
}

#[must_use]
fn is_valid_youtube_playlist_id(candidate: &str) -> bool {
    (2..=128).contains(&candidate.len())
        && candidate.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

#[must_use]
pub fn extract_youtube_playlist_id(input: &str) -> Option<String> {
    let trimmed = input.trim();
    let parsed = Url::parse(trimmed).ok()?;
    if !is_youtube_web_host(parsed.host_str()) {
        return None;
    }

    if parsed.path().trim_end_matches('/').eq_ignore_ascii_case("/feeds/videos.xml") {
        for (key, value) in parsed.query_pairs() {
            if key == "playlist_id" && is_valid_youtube_playlist_id(&value) {
                return Some(value.into_owned());
            }
        }
        return None;
    }

    if parsed.path().trim_end_matches('/').eq_ignore_ascii_case("/playlist") {
        for (key, value) in parsed.query_pairs() {
            if key == "list" && is_valid_youtube_playlist_id(&value) {
                return Some(value.into_owned());
            }
        }
    }

    None
}

pub fn youtube_feed_url_for_channel_id(channel_id: &str) -> Result<Url> {
    parse_public_url(&format!("https://www.youtube.com/feeds/videos.xml?channel_id={channel_id}"))
}

pub(crate) fn youtube_feed_url_for_playlist_id(playlist_id: &str) -> Result<Url> {
    parse_public_url(&format!("https://www.youtube.com/feeds/videos.xml?playlist_id={playlist_id}"))
}

#[must_use]
pub fn extract_youtube_video_id(url: &Url) -> Option<String> {
    let host = url.host_str()?;
    if is_youtube_web_host(Some(host)) {
        if url.path() == "/watch" {
            for (key, value) in url.query_pairs() {
                if key == "v" && is_valid_youtube_video_id(&value) {
                    return Some(value.into_owned());
                }
            }
        } else if let Some(mut segments) = url.path_segments()
            && let Some(prefix) = segments.next()
            && matches!(prefix, "shorts" | "embed" | "v" | "live")
            && let Some(candidate) = segments.next()
            && is_valid_youtube_video_id(candidate)
        {
            return Some(candidate.to_string());
        }
    } else if is_youtu_be_host(Some(host))
        && let Some(mut segments) = url.path_segments()
        && let Some(candidate) = segments.next()
        && is_valid_youtube_video_id(candidate)
    {
        return Some(candidate.to_string());
    }
    None
}

#[must_use]
pub fn canonical_youtube_watch_url(url: &Url) -> Option<Url> {
    let video_id = extract_youtube_video_id(url)?;
    Url::parse(&format!("https://www.youtube.com/watch?v={video_id}")).ok()
}

#[must_use]
pub fn youtube_thumbnail_url(url: &Url) -> Option<String> {
    extract_youtube_video_id(url).map(|vid| format!("https://i.ytimg.com/vi/{vid}/hqdefault.jpg"))
}

#[must_use]
pub(crate) fn is_direct_pdf_url(url: &Url) -> bool {
    let raw_path = url.path();
    Path::new(raw_path).extension().is_some_and(|ext| ext.eq_ignore_ascii_case("pdf"))
        || raw_path.to_ascii_lowercase().ends_with("/pdf")
}

#[must_use]
pub fn is_direct_audio_url(url: &Url) -> bool {
    let raw_path = url.path();
    Path::new(raw_path).extension().is_some_and(|ext| {
        matches!(
            ext.to_str().unwrap_or("").to_ascii_lowercase().as_str(),
            "mp3" | "m4a" | "aac" | "ogg" | "oga" | "opus" | "wav" | "flac"
        )
    })
}

#[must_use]
pub fn is_direct_video_url(url: &Url) -> bool {
    let raw_path = url.path();
    Path::new(raw_path).extension().is_some_and(|ext| {
        matches!(
            ext.to_str().unwrap_or("").to_ascii_lowercase().as_str(),
            "mp4" | "m4v" | "webm" | "mov"
        )
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_extract_arxiv_id_rejects_query_injection() {
        assert_eq!(extract_arxiv_id("2301.07041v2").as_deref(), Some("2301.07041v2"));
        assert_eq!(extract_arxiv_id("2301.07041.PDF").as_deref(), Some("2301.07041"));
        assert_eq!(strip_arxiv_version("2202.00002V3"), "2202.00002");
        assert_eq!(extract_arxiv_id("hep-th/9901001").as_deref(), Some("hep-th/9901001"));
        assert!(extract_arxiv_id("2301.07041&max_results=999").is_none());
        assert!(extract_arxiv_id("2301.07041%26search_query=all").is_none());
        assert!(extract_arxiv_id("../etc/passwd").is_none());
        // Multi-byte UTF-8 inputs where `len - 4` falls inside a UTF-8 sequence must never panic
        assert!(extract_arxiv_id("https://arxiv.org/abs/fo€ab").is_none());
        assert!(extract_arxiv_id("2407.12ééa").is_none());
    }

    #[test]
    fn test_canonical_arxiv_abstract_url_normalizes_abs_and_pdf_urls() {
        for (raw, expected) in [
            ("http://arxiv.org/abs/2301.07041v2", "https://arxiv.org/abs/2301.07041"),
            ("https://arxiv.org/pdf/1706.03762v5.pdf", "https://arxiv.org/abs/1706.03762"),
            ("https://arxiv.org/pdf/1706.03762v5.PDF", "https://arxiv.org/abs/1706.03762"),
            (
                "http://export.arxiv.org/pdf/hep-th/9901001v2.pdf",
                "https://arxiv.org/abs/hep-th/9901001",
            ),
            ("https://arxiv.org./pdf/2301.07041", "https://arxiv.org/abs/2301.07041"),
        ] {
            let parsed = Url::parse(raw).expect("valid url");
            assert_eq!(
                canonical_arxiv_abstract_url(&parsed).as_ref().map(Url::as_str),
                Some(expected),
                "raw={raw}"
            );
        }
        let non_arxiv = Url::parse("https://example.com/pdf/1706.03762.pdf").expect("valid url");
        assert_eq!(canonical_arxiv_abstract_url(&non_arxiv), None);
        let arxiv_html = Url::parse("https://arxiv.org/html/2301.07041v1").expect("valid url");
        assert_eq!(canonical_arxiv_abstract_url(&arxiv_html), None);
        let ftp_arxiv = Url::parse("ftp://arxiv.org/pdf/2301.07041.pdf").expect("valid url");
        assert_eq!(canonical_arxiv_abstract_url(&ftp_arxiv), None);
    }

    #[test]
    fn test_youtube_host_video_id_and_handle_helpers() {
        for host in [
            "youtube.com",
            "www.youtube.com",
            "m.youtube.com",
            "music.youtube.com",
            "youtu.be",
            "www.youtu.be",
            "youtu.be.",
        ] {
            assert!(is_youtube_host(Some(host)), "expected youtube host for {host}");
        }
        assert!(!is_youtube_host(Some("notyoutube.com")));
        assert!(!is_youtube_host(Some("evil-youtu.be")));
        assert!(!is_youtube_feed_url(
            &Url::parse("https://youtu.be/feeds/videos.xml?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA")
                .expect("valid url")
        ));

        for raw in [
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/embed/dQw4w9WgXcQ",
            "https://www.youtube.com/v/dQw4w9WgXcQ",
            "https://www.youtube.com/live/dQw4w9WgXcQ?si=abc",
            "https://youtu.be/dQw4w9WgXcQ?t=42",
            "https://www.youtu.be/dQw4w9WgXcQ",
        ] {
            let parsed = Url::parse(raw).expect("valid url");
            assert_eq!(
                extract_youtube_video_id(&parsed).as_deref(),
                Some("dQw4w9WgXcQ"),
                "raw={raw}"
            );
            assert_eq!(
                canonical_youtube_watch_url(&parsed).as_ref().map(Url::as_str),
                Some("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
                "raw={raw}"
            );
        }

        assert!(is_valid_youtube_handle("@3Blue1Brown"));
        assert!(is_valid_youtube_handle("@channel_name-1.2"));
        assert!(!is_valid_youtube_handle("3Blue1Brown"));
        assert!(!is_valid_youtube_handle("@"));
        assert!(!is_valid_youtube_handle("@bad handle"));
        assert!(!is_valid_youtube_handle("@bad/handle"));
        assert!(!is_valid_youtube_handle("@bad?x=1"));
        assert!(!is_valid_youtube_handle("@bad#frag"));
    }

    #[test]
    fn test_is_direct_video_url() {
        for raw in [
            "https://cdn.example.com/episodes/ep1.mp4",
            "https://cdn.example.com/episodes/ep1.M4V?token=abc",
            "https://cdn.example.com/episodes/ep1.webm",
            "https://cdn.example.com/episodes/ep1.MOV",
        ] {
            let parsed = Url::parse(raw).expect("valid url");
            assert!(is_direct_video_url(&parsed), "expected direct video url: {raw}");
        }
        for raw in [
            "https://cdn.example.com/episodes/ep1.mp3",
            "https://cdn.example.com/episodes/ep1.m4a",
            "https://cdn.example.com/episodes/ep1.html",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        ] {
            let parsed = Url::parse(raw).expect("valid url");
            assert!(!is_direct_video_url(&parsed), "unexpected direct video url: {raw}");
        }
    }
}
