mod arxiv;
mod date;
mod opml;
mod podcast;
mod podcast_filter;
mod rss;
mod xml_feed;
mod youtube;
mod youtube_browse;
mod youtube_html;

use anyhow::Result;
pub use arxiv::{ArxivFeed, ArxivPaper, ArxivParser};
pub use date::{parse_feed_date, parse_feed_date_iso};
pub use opml::{OpmlDocument, OpmlExportEntry, export_opml_xml};
pub use podcast::{
    PodcastChapter, PodcastEpisodeMeta, backfill_podcast_metadata_json,
    backfill_podcast_metadata_json_with_progress, extract_chapters_from_metadata_json_str,
    extract_podcast_metadata_from_value, merge_podcast_metadata_json,
    merge_podcast_metadata_json_str, normalize_podcast_chapters, parse_podcast_json_chapters,
    parse_podlove_timestamp_ms, sanitize_entry_metadata_podcast_fields,
    sanitize_entry_metadata_podcast_json_str, sanitize_mime_type,
};
pub use podcast_filter::{matches_podcast_episode_filter, parse_podcast_filter_terms};
pub use rss::{RssFeed, RssItem, RssParser};
use serde::{Deserialize, Deserializer, Serialize};
use url::Url;
pub use xml_feed::parse_duration_secs;
pub use youtube::{YouTubeFeed, YouTubeParser, YouTubeVideo};
pub use youtube_browse::{
    DEFAULT_YOUTUBE_CLIENT_VERSION, YouTubeBrowseItem, YouTubeBrowsePage,
    build_youtube_browse_continuation_url, build_youtube_browse_post_body,
    extract_innertube_api_key, extract_innertube_client_version, extract_yt_initial_data_json,
    is_valid_youtube_api_key, is_valid_youtube_client_version, is_valid_youtube_continuation_token,
    parse_clock_duration_secs, parse_relative_published_at, parse_relative_published_at_epoch_secs,
    parse_youtube_browse_continuation, parse_youtube_browse_continuation_at_epoch,
    parse_youtube_browse_continuation_with_options, parse_youtube_browse_html,
    parse_youtube_browse_html_at_epoch, parse_youtube_browse_html_with_options,
};
pub use youtube_html::{
    build_origin_fallback_feed_urls, clean_youtube_channel_title, decode_html_entities,
    extract_feed_candidates_from_html, extract_youtube_html_channel_avatar,
    extract_youtube_html_channel_id, extract_youtube_html_channel_title,
    extract_youtube_video_duration_secs, format_plain_description_to_html,
    parse_iso8601_duration_secs,
};

use crate::{
    domain::FeedType,
    identity::{canonicalize_sync_url, canonicalize_url_match_key},
    media_urls::{
        extract_youtube_channel_id, extract_youtube_playlist_id, is_arxiv_host, is_direct_pdf_url,
        is_valid_youtube_channel_id, is_valid_youtube_handle, is_youtube_feed_url, is_youtube_host,
        youtube_feed_url_for_channel_id, youtube_feed_url_for_playlist_id,
    },
    url_guard::parse_public_url,
};

pub(crate) const MAX_PARSED_FEED_ENTRIES: usize = 1_000;

/// Validated feed creation source: a full [`Url`], a 24-character `YouTube` channel ID (`UC...`),
/// or a bare `YouTube` `@handle` (e.g. `@3Blue1Brown`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(untagged)]
pub enum FeedSource {
    Url(Url),
    YouTubeChannelId(String),
    YouTubeHandle(String),
}

impl FeedSource {
    pub fn parse(raw: &str) -> Result<Self> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            anyhow::bail!("Feed URL cannot be empty");
        }
        if trimmed.starts_with('@') {
            if !is_valid_youtube_handle(trimmed) {
                anyhow::bail!("Invalid YouTube handle '{trimmed}'");
            }
            return Ok(Self::YouTubeHandle(trimmed.to_owned()));
        }
        if let Some(channel_id) = extract_youtube_channel_id(trimmed)
            && !trimmed.contains("://")
        {
            return Ok(Self::YouTubeChannelId(channel_id));
        }
        let normalized_url_str = if !trimmed.contains("://")
            && trimmed.contains('.')
            && !trimmed.chars().any(char::is_whitespace)
        {
            std::borrow::Cow::Owned(format!("https://{trimmed}"))
        } else {
            std::borrow::Cow::Borrowed(trimmed)
        };
        let url = parse_public_url(&normalized_url_str)?;
        Ok(Self::Url(url))
    }

    pub fn into_feed_url(self, requested_type: FeedType) -> Result<(FeedType, Url)> {
        match self {
            Self::YouTubeChannelId(channel_id) => match requested_type {
                FeedType::Youtube | FeedType::Rss => {
                    Ok((FeedType::Youtube, youtube_feed_url_for_channel_id(&channel_id)?))
                }
                FeedType::Arxiv | FeedType::Podcast => anyhow::bail!(
                    "Bare YouTube channel ID '{channel_id}' is only valid for youtube feeds"
                ),
            },
            Self::YouTubeHandle(handle) => match requested_type {
                FeedType::Youtube | FeedType::Rss => Ok((
                    FeedType::Youtube,
                    parse_public_url(&format!("https://www.youtube.com/{handle}"))?,
                )),
                FeedType::Arxiv | FeedType::Podcast => {
                    anyhow::bail!("Bare YouTube handle '{handle}' is only valid for youtube feeds")
                }
            },
            Self::Url(url) => {
                let is_yt_feed = is_youtube_feed_url(&url);
                match requested_type {
                    FeedType::Youtube => {
                        if !is_yt_feed
                            && let Some(channel_id) = extract_youtube_channel_id(url.as_str())
                        {
                            return Ok((
                                FeedType::Youtube,
                                youtube_feed_url_for_channel_id(&channel_id)?,
                            ));
                        }
                        if !is_yt_feed
                            && let Some(playlist_id) = extract_youtube_playlist_id(url.as_str())
                        {
                            return Ok((
                                FeedType::Youtube,
                                youtube_feed_url_for_playlist_id(&playlist_id)?,
                            ));
                        }
                        if !is_youtube_host(url.host_str()) {
                            anyhow::bail!("YouTube feed URL must point to youtube.com or youtu.be");
                        }
                        Ok((FeedType::Youtube, url))
                    }
                    FeedType::Arxiv => {
                        if !is_arxiv_host(url.host_str()) {
                            anyhow::bail!("arXiv feed URL must point to arxiv.org");
                        }
                        Self::validate_arxiv_feed_url(&url)?;
                        Ok((FeedType::Arxiv, url))
                    }
                    FeedType::Rss | FeedType::Podcast => {
                        if !is_yt_feed
                            && let Some(channel_id) = extract_youtube_channel_id(url.as_str())
                        {
                            return Ok((
                                FeedType::Youtube,
                                youtube_feed_url_for_channel_id(&channel_id)?,
                            ));
                        }
                        if !is_yt_feed
                            && let Some(playlist_id) = extract_youtube_playlist_id(url.as_str())
                        {
                            return Ok((
                                FeedType::Youtube,
                                youtube_feed_url_for_playlist_id(&playlist_id)?,
                            ));
                        }
                        if is_yt_feed {
                            return Ok((FeedType::Youtube, url));
                        }
                        if requested_type == FeedType::Rss && is_youtube_host(url.host_str()) {
                            return Ok((FeedType::Youtube, url));
                        }
                        if is_arxiv_host(url.host_str()) {
                            Self::validate_arxiv_feed_url(&url)?;
                            return Ok((FeedType::Arxiv, url));
                        }
                        Ok((requested_type, url))
                    }
                }
            }
        }
    }

    fn validate_arxiv_feed_url(url: &Url) -> Result<()> {
        let path = url.path();
        if path.starts_with("/abs/") || path.starts_with("/pdf/") || is_direct_pdf_url(url) {
            anyhow::bail!("URL points to a single arXiv paper, not an arXiv feed");
        }
        Ok(())
    }
}

impl<'de> Deserialize<'de> for FeedSource {
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where
        D: Deserializer<'de>,
    {
        let raw = String::deserialize(deserializer)?;
        Self::parse(&raw).map_err(serde::de::Error::custom)
    }
}

fn parse_non_negative_digits(s: &str) -> Option<i64> {
    let trimmed = s.trim();
    if trimmed.is_empty() || !trimmed.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    trimmed.parse::<i64>().ok().filter(|&v| v >= 0)
}

fn parse_seconds_field(raw: &str, allow_fractional: bool) -> Option<(i64, i64)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    match trimmed.split_once('.') {
        None => Some((parse_non_negative_digits(trimmed)?, 0)),
        Some((sec_part, frac_part)) if allow_fractional => {
            if frac_part.is_empty() || !frac_part.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            let secs = parse_non_negative_digits(sec_part)?;
            let mut ms: i64 = 0;
            for (idx, b) in frac_part.bytes().take(3).enumerate() {
                let digit = i64::from(b - b'0');
                let scale = match idx {
                    0 => 100,
                    1 => 10,
                    _ => 1,
                };
                ms += digit * scale;
            }
            Some((secs, ms))
        }
        Some(_) => None,
    }
}

/// Parses a non-negative clock / Normal Play Time (NPT) duration (`SS`, `MM:SS`, or `HH:MM:SS`,
/// optionally with `.mmm` fractional seconds when `allow_fractional` is `true`) into
/// `(total_whole_seconds, millis)`.
///
/// Validates `secs < 60` for `MM:SS` and `mins < 60 && secs < 60` for `HH:MM:SS`.
#[must_use]
pub(super) fn parse_clock_duration_parts(raw: &str, allow_fractional: bool) -> Option<(i64, i64)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let parts: Vec<&str> = trimmed.split(':').collect();
    match parts.as_slice() {
        [sec_str] => parse_seconds_field(sec_str, allow_fractional),
        [min_str, sec_str] => {
            let mins = parse_non_negative_digits(min_str)?;
            let (secs, ms) = parse_seconds_field(sec_str, allow_fractional)?;
            if secs >= 60 {
                return None;
            }
            Some((mins.checked_mul(60)?.checked_add(secs)?, ms))
        }
        [hour_str, min_str, sec_str] => {
            let hours = parse_non_negative_digits(hour_str)?;
            let mins = parse_non_negative_digits(min_str)?;
            let (secs, ms) = parse_seconds_field(sec_str, allow_fractional)?;
            if mins >= 60 || secs >= 60 {
                return None;
            }
            let h_secs = hours.checked_mul(3_600)?;
            let m_secs = mins.checked_mul(60)?;
            Some((h_secs.checked_add(m_secs)?.checked_add(secs)?, ms))
        }
        _ => None,
    }
}

/// Returns `true` when `title` is a URL, channel ID, or generic fallback label for `feed_url`.
///
/// Matches the raw feed URL, a matching `YouTube` channel/playlist URL or `UC...` channel ID,
/// and `"YouTube Channel"` / `"YouTube Playlist"`. Unlike [`is_placeholder_feed_title`], this
/// does **not** treat bare domain hostnames such as `lobste.rs` as invalid titles so real
/// publications named after their domain are preserved across sync and OPML round-trips.
#[must_use]
pub fn is_url_placeholder_feed_title(title: &str, feed_url: &str) -> bool {
    let trimmed = title.trim();
    if trimmed.is_empty() {
        return true;
    }
    if trimmed.eq_ignore_ascii_case("YouTube Channel")
        || trimmed.eq_ignore_ascii_case("YouTube Playlist")
    {
        return true;
    }
    let clean_feed_url = feed_url.trim();
    if !clean_feed_url.is_empty() && trimmed.eq_ignore_ascii_case(clean_feed_url) {
        return true;
    }
    let feed_yt_channel = extract_youtube_channel_id(clean_feed_url);
    if is_valid_youtube_channel_id(trimmed) && feed_yt_channel.as_deref() == Some(trimmed) {
        return true;
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower.starts_with("http://") || lower.starts_with("https://") {
        let canon_title = canonicalize_sync_url(trimmed);
        let canon_feed = canonicalize_sync_url(clean_feed_url);
        if !canon_title.is_empty()
            && canon_title.trim_end_matches('/') == canon_feed.trim_end_matches('/')
        {
            return true;
        }
        if let (Some(title_key), Some(feed_key)) =
            (canonicalize_url_match_key(trimmed), canonicalize_url_match_key(clean_feed_url))
            && title_key == feed_key
        {
            return true;
        }
        if feed_yt_channel.is_some() && extract_youtube_channel_id(trimmed) == feed_yt_channel {
            return true;
        }
        let feed_yt_playlist = extract_youtube_playlist_id(clean_feed_url);
        if feed_yt_playlist.is_some() && extract_youtube_playlist_id(trimmed) == feed_yt_playlist {
            return true;
        }
    }
    false
}

/// Returns `true` when `title` is missing or a sync-overridable placeholder for `feed_url`.
///
/// Includes [`is_url_placeholder_feed_title`] matches as well as bare `YouTube` hostnames
/// (`youtube.com`, `www.youtube.com`, `m.youtube.com`, `music.youtube.com`) on `YouTube` feeds,
/// while preserving non-`YouTube` domain names (such as `lobste.rs`) so explicit LWW renames
/// converge cleanly across peers.
#[must_use]
pub fn is_sync_placeholder_feed_title(title: Option<&str>, feed_url: &str) -> bool {
    let Some(raw) = title else {
        return true;
    };
    let trimmed = raw.trim();
    if is_url_placeholder_feed_title(trimmed, feed_url) {
        return true;
    }
    if let Ok(parsed) = Url::parse(feed_url.trim())
        && matches!(parsed.scheme(), "http" | "https")
        && is_youtube_host(parsed.host_str())
    {
        let normalized = trimmed.trim_end_matches('.');
        if is_youtube_host(Some(normalized)) {
            return true;
        }
    }
    false
}

/// Returns `true` when `title` is missing or a replaceable placeholder for `feed_url`.
///
/// Includes [`is_sync_placeholder_feed_title`] matches as well as bare hostname fallbacks such as
/// `youtube.com` or `example.com`, allowing automatic feed polling, backfill, and discovery to
/// upgrade it to the real feed title.
#[must_use]
pub fn is_placeholder_feed_title(title: Option<&str>, feed_url: &str) -> bool {
    if is_sync_placeholder_feed_title(title, feed_url) {
        return true;
    }
    let Some(raw) = title else {
        return true;
    };
    let trimmed = raw.trim();
    if let Ok(parsed) = Url::parse(feed_url.trim())
        && matches!(parsed.scheme(), "http" | "https")
        && let Some(host) = parsed.host_str()
    {
        let normalized_host = host.trim_end_matches('.');
        let stripped_host = normalized_host
            .strip_prefix("www.")
            .or_else(|| normalized_host.strip_prefix("WWW."))
            .unwrap_or(normalized_host);
        if trimmed.eq_ignore_ascii_case(normalized_host)
            || trimmed.eq_ignore_ascii_case(stripped_host)
        {
            return true;
        }
    }
    false
}

/// Trims `raw_title` and returns `Some` only when it is non-empty and not a URL/ID placeholder for
/// either `primary_url` or `secondary_url`.
#[must_use]
pub fn clean_non_placeholder_title(
    raw_title: Option<&str>,
    primary_url: &str,
    secondary_url: &str,
) -> Option<String> {
    let trimmed = raw_title?.trim();
    if trimmed.is_empty()
        || is_url_placeholder_feed_title(trimmed, primary_url)
        || is_url_placeholder_feed_title(trimmed, secondary_url)
    {
        return None;
    }
    Some(trimmed.to_owned())
}

/// Picks the best feed title for a subscription.
///
/// Prefers `clean_title_override`, upgrades a placeholder `existing_title` with a non-placeholder
/// `fallback_title`, and otherwise preserves `existing_title`.
#[must_use]
pub fn resolve_subscribed_feed_title(
    existing_title: &str,
    existing_url: &str,
    clean_title_override: Option<&str>,
    fallback_title: &str,
) -> String {
    clean_title_override.map_or_else(
        || {
            if is_placeholder_feed_title(Some(existing_title), existing_url)
                && !is_placeholder_feed_title(Some(fallback_title), existing_url)
            {
                fallback_title.to_owned()
            } else {
                existing_title.to_owned()
            }
        },
        str::to_owned,
    )
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_feed_source_does_not_misclassify_substring_youtube_urls() {
        let spoofed =
            FeedSource::parse("https://example.com/rss?q=youtube.com/feeds/videos.xml").unwrap();
        let (feed_type, url) = spoofed.into_feed_url(FeedType::Rss).unwrap();
        assert_eq!(feed_type, FeedType::Rss);
        assert_eq!(url.as_str(), "https://example.com/rss?q=youtube.com/feeds/videos.xml");

        let real_yt = FeedSource::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCX6OQ3DkcsbYNE6H8uQQuVA",
        )
        .unwrap();
        let (yt_type, _) = real_yt.into_feed_url(FeedType::Rss).unwrap();
        assert_eq!(yt_type, FeedType::Youtube);
    }

    #[test]
    fn test_feed_source_supports_youtube_handles_channel_ids_and_youtu_be() {
        let handle = FeedSource::parse("@3Blue1Brown").unwrap();
        let (htype, hurl) = handle.clone().into_feed_url(FeedType::Rss).unwrap();
        assert_eq!(htype, FeedType::Youtube);
        assert_eq!(hurl.as_str(), "https://www.youtube.com/@3Blue1Brown");
        let (htype2, hurl2) = handle.clone().into_feed_url(FeedType::Youtube).unwrap();
        assert_eq!(htype2, FeedType::Youtube);
        assert_eq!(hurl2.as_str(), "https://www.youtube.com/@3Blue1Brown");
        assert!(handle.into_feed_url(FeedType::Arxiv).is_err());

        // Dotted handle must NOT be treated as https://@foo.bar
        let dotted_handle = FeedSource::parse("@foo.bar").unwrap();
        let (_, dotted_url) = dotted_handle.into_feed_url(FeedType::Youtube).unwrap();
        assert_eq!(dotted_url.as_str(), "https://www.youtube.com/@foo.bar");

        // Invalid handles rejected
        for bad in ["@", "@has space", "@bad/path", "@bad?query=1"] {
            assert!(FeedSource::parse(bad).is_err(), "expected error for {bad}");
        }

        // Bare UC... channel ID -> canonical videos.xml
        let cid = FeedSource::parse("UCYO_jab_esuFRV4b17AJtAw").unwrap();
        let (ctype, curl) = cid.into_feed_url(FeedType::Rss).unwrap();
        assert_eq!(ctype, FeedType::Youtube);
        assert_eq!(
            curl.as_str(),
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"
        );

        // youtu.be video link allowed for YouTube channel discovery
        let short_link = FeedSource::parse("https://youtu.be/dQw4w9WgXcQ").unwrap();
        let (stype, surl) = short_link.clone().into_feed_url(FeedType::Youtube).unwrap();
        assert_eq!(stype, FeedType::Youtube);
        assert_eq!(surl.as_str(), "https://youtu.be/dQw4w9WgXcQ");

        // YouTube /playlist?list=... converts directly to playlist_id Atom feed
        let playlist = FeedSource::parse(
            "https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab",
        )
        .unwrap();
        let (ptype, purl) = playlist.into_feed_url(FeedType::Rss).unwrap();
        assert_eq!(ptype, FeedType::Youtube);
        assert_eq!(
            purl.as_str(),
            "https://www.youtube.com/feeds/videos.xml?playlist_id=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab"
        );

        // /watch?v=...&list=... must stay a watch URL (for channel discovery), NOT a playlist feed
        let watch_in_list = FeedSource::parse(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab",
        )
        .unwrap();
        let (_, wurl) = watch_in_list.into_feed_url(FeedType::Youtube).unwrap();
        assert_eq!(
            wurl.as_str(),
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab"
        );
        let (stype_rss, _) = short_link.into_feed_url(FeedType::Rss).unwrap();
        assert_eq!(stype_rss, FeedType::Youtube);
    }

    #[test]
    fn test_placeholder_feed_title_detection() {
        let yt_feed =
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw";
        let pl_feed = "https://www.youtube.com/feeds/videos.xml?playlist_id=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab";
        let rss_feed = "https://blog.example.com/rss.xml";

        // URL / ID / generic placeholders
        assert!(is_url_placeholder_feed_title("", yt_feed));
        assert!(is_url_placeholder_feed_title("   ", yt_feed));
        assert!(is_url_placeholder_feed_title(yt_feed, yt_feed));
        assert!(is_url_placeholder_feed_title(
            "HTTPS://WWW.YOUTUBE.COM/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
            yt_feed
        ));
        assert!(is_url_placeholder_feed_title(
            "https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw",
            yt_feed
        ));
        assert!(is_url_placeholder_feed_title("UCYO_jab_esuFRV4b17AJtAw", yt_feed));
        assert!(is_url_placeholder_feed_title("YouTube Channel", yt_feed));
        assert!(is_url_placeholder_feed_title("YouTube Playlist", pl_feed));
        assert!(is_url_placeholder_feed_title(
            "https://www.youtube.com/playlist?list=PLZHQObOWTQDPD3MizzM2xVFitgF8hE_ab",
            pl_feed
        ));
        assert!(is_url_placeholder_feed_title("https://blog.example.com/rss.xml/", rss_feed));
        assert!(is_url_placeholder_feed_title("http://blog.example.com/rss.xml", rss_feed));
        assert!(is_url_placeholder_feed_title("https://www.blog.example.com/rss.xml", rss_feed));

        // Bare hostnames: YouTube hostnames are sync placeholders; non-YouTube hostnames are
        // polling placeholders only so LWW renames like "lobste.rs" converge cleanly.
        assert!(!is_url_placeholder_feed_title("youtube.com", yt_feed));
        assert!(!is_url_placeholder_feed_title("blog.example.com", rss_feed));
        assert!(is_sync_placeholder_feed_title(Some("youtube.com"), yt_feed));
        assert!(is_sync_placeholder_feed_title(Some("www.youtube.com"), yt_feed));
        assert!(!is_sync_placeholder_feed_title(Some("blog.example.com"), rss_feed));
        assert!(is_placeholder_feed_title(None, yt_feed));
        assert!(is_placeholder_feed_title(Some("youtube.com"), yt_feed));
        assert!(is_placeholder_feed_title(Some("www.youtube.com"), yt_feed));
        assert!(is_placeholder_feed_title(Some("blog.example.com"), rss_feed));
        assert!(is_placeholder_feed_title(Some(yt_feed), yt_feed));

        // Real titles and unrelated URLs are NOT placeholders
        assert!(!is_placeholder_feed_title(Some("3Blue1Brown"), yt_feed));
        assert!(!is_placeholder_feed_title(Some("Essence of Linear Algebra"), pl_feed));
        assert!(!is_url_placeholder_feed_title("3Blue1Brown", yt_feed));
        assert!(!is_url_placeholder_feed_title(
            "https://www.youtube.com/channel/UCuAXFkgsw1L7xaCfnd5JJOw",
            yt_feed
        ));
    }
}
