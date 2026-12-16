mod antennapod;
mod arxiv;
pub(crate) mod date;
mod favicon;
mod opml;
mod podcast;
mod podcast_filter;
mod rss;
mod xml_feed;
mod youtube;
mod youtube_browse;
pub mod youtube_html;

pub use antennapod::{
    ANTENNAPOD_SQLITE_MAGIC, AntennaPodImportReport, MAX_ANTENNAPOD_CHAPTERS,
    MAX_ANTENNAPOD_CHAPTERS_PER_ITEM, MAX_ANTENNAPOD_DB_BYTES, MAX_ANTENNAPOD_FEEDS,
    MAX_ANTENNAPOD_ITEMS, MAX_ANTENNAPOD_PROGRESS_UNPLAYED, MAX_ANTENNAPOD_QUEUE_ITEMS,
    MAX_ANTENNAPOD_WARNINGS, MappedAntennaPodEpisode, MappedAntennaPodEpisodeOutcome,
    MappedAntennaPodFeed, MappedAntennaPodFeedOutcome, RawAntennaPodEpisode, RawAntennaPodFeed,
    count_antennapod_queue_changes, map_antennapod_episode, map_antennapod_feed,
    merge_antennapod_feed_settings, merge_antennapod_queue_order, validate_antennapod_db_header,
};
use anyhow::Result;
pub use arxiv::{ArxivFeed, ArxivPaper, ArxivParser};
use chrono::{DateTime, Utc};
pub use date::parse_feed_date;
pub use favicon::{
    extract_html_favicon_urls, is_valid_favicon_response, pick_best_html_favicon_url,
};
pub use opml::{OpmlDocument, OpmlExportEntry, export_opml_xml};
pub use podcast::{
    PodcastChapter, PodcastEpisodeMeta, backfill_podcast_metadata_json,
    backfill_podcast_metadata_json_with_progress, extract_podcast_metadata_from_value,
    merge_podcast_metadata_json, merge_podcast_metadata_json_with_progress,
    normalize_podcast_chapters, parse_chapters_from_episode_notes, parse_podcast_json_chapters,
    parse_podlove_timestamp_ms, sanitize_entry_metadata_podcast_fields,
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
    parse_clock_duration_secs, parse_relative_published_at, parse_youtube_browse_continuation,
    parse_youtube_browse_continuation_with_options, parse_youtube_browse_html,
    parse_youtube_browse_html_with_options,
};
pub use youtube_html::{
    DiscoveredFeedMetadata, YouTubeWatchMetadata, build_origin_fallback_feed_urls,
    clean_youtube_channel_title, decode_html_entities, discover_feed_metadata,
    extract_feed_candidates_from_html, extract_youtube_html_channel_avatar,
    extract_youtube_html_channel_title, extract_youtube_video_duration_secs,
    format_plain_description_to_html, format_plain_text_description_html,
    parse_iso8601_duration_secs, parse_youtube_watch_metadata,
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

/// Normalized item returned by [`parse_feed_xml`] across RSS, Atom, RDF, Podcast, arXiv, and
/// `YouTube` Atom feeds.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedFeedItem {
    pub title: String,
    pub url: Option<Url>,
    pub guid: Option<String>,
    pub authors: Vec<String>,
    pub published_at: Option<DateTime<Utc>>,
    pub description: String,
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    pub audio_url: Option<Url>,
    pub video_url: Option<Url>,
    pub enclosure_mime_type: Option<String>,
    pub enclosure_file_size: Option<i64>,
    pub duration_secs: Option<i64>,
    pub chapters: Vec<PodcastChapter>,
    pub podcastindex_chapter_url: Option<String>,
    pub podcastindex_transcript_url: Option<String>,
    pub podcastindex_transcript_type: Option<String>,
    pub is_short: bool,
    pub is_youtube_plain_description: bool,
}

/// Normalized feed batch returned by [`parse_feed_xml`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedFeedBatch {
    pub title: Option<String>,
    pub description: Option<String>,
    pub language: Option<String>,
    pub site_url: Option<Url>,
    pub feed_thumbnail_url: Option<String>,
    pub items: Vec<ParsedFeedItem>,
}

fn non_empty_opt(s: String) -> Option<String> {
    (!s.trim().is_empty()).then_some(s)
}

fn parse_youtube_feed_batch(xml: &str) -> Result<ParsedFeedBatch> {
    let yt = YouTubeParser::parse(xml)?;
    let items = yt
        .items
        .into_iter()
        .map(|video| {
            let is_youtube_plain_description =
                video.raw_content.is_none() && !video.description.is_empty();
            ParsedFeedItem {
                title: video.title,
                url: Some(video.watch_url),
                guid: video.guid,
                authors: video.explicit_author.into_iter().collect(),
                published_at: video.published_at,
                description: video.description,
                content_html: video.raw_content,
                thumbnail_url: video.thumbnail_url,
                audio_url: None,
                video_url: None,
                enclosure_mime_type: None,
                enclosure_file_size: None,
                duration_secs: None,
                chapters: Vec::new(),
                podcastindex_chapter_url: None,
                podcastindex_transcript_url: None,
                podcastindex_transcript_type: None,
                is_short: video.is_short,
                is_youtube_plain_description,
            }
        })
        .collect();
    Ok(ParsedFeedBatch {
        title: non_empty_opt(yt.channel_title),
        description: None,
        language: None,
        site_url: yt.site_url,
        feed_thumbnail_url: None,
        items,
    })
}

fn parse_arxiv_feed_batch(xml: &str, feed_url: Option<&Url>) -> Result<ParsedFeedBatch> {
    let arxiv = ArxivParser::parse_with_base(xml, feed_url)?;
    let items = arxiv
        .items
        .into_iter()
        .map(|paper| {
            let content_html =
                crate::html::HtmlSanitizer::format_plain_text_paragraphs_html(&paper.summary);
            ParsedFeedItem {
                title: paper.title,
                url: paper.abstract_url,
                guid: paper.guid,
                authors: paper.authors,
                published_at: paper.published_at,
                description: paper.summary,
                content_html,
                thumbnail_url: None,
                audio_url: None,
                video_url: None,
                enclosure_mime_type: None,
                enclosure_file_size: None,
                duration_secs: None,
                chapters: Vec::new(),
                podcastindex_chapter_url: None,
                podcastindex_transcript_url: None,
                podcastindex_transcript_type: None,
                is_short: false,
                is_youtube_plain_description: false,
            }
        })
        .collect();
    Ok(ParsedFeedBatch {
        title: non_empty_opt(arxiv.title),
        description: None,
        language: None,
        site_url: arxiv.site_url,
        feed_thumbnail_url: None,
        items,
    })
}

fn parse_rss_feed_batch(
    xml: &str,
    feed_url: Option<&Url>,
    is_podcast: bool,
) -> Result<ParsedFeedBatch> {
    let (feed, raw_items) = RssParser::parse_with_options(xml, feed_url, is_podcast)?;
    let items = raw_items
        .into_iter()
        .map(|item| {
            let is_short = item.link.as_ref().is_some_and(|u| {
                is_youtube_host(u.host_str())
                    && u.as_str().to_ascii_lowercase().contains("/shorts/")
            });
            ParsedFeedItem {
                title: item.title,
                url: item.link,
                guid: item.guid,
                authors: item.authors,
                published_at: item.pub_date,
                description: item.description,
                content_html: item.content_html,
                thumbnail_url: item.item_thumbnail_url,
                audio_url: item.audio_url,
                video_url: item.video_url,
                enclosure_mime_type: item.enclosure_mime_type,
                enclosure_file_size: item.enclosure_file_size,
                duration_secs: item.duration,
                chapters: item.chapters,
                podcastindex_chapter_url: item.podcastindex_chapter_url,
                podcastindex_transcript_url: item.podcastindex_transcript_url,
                podcastindex_transcript_type: item.podcastindex_transcript_type,
                is_short,
                is_youtube_plain_description: false,
            }
        })
        .collect();
    Ok(ParsedFeedBatch {
        title: non_empty_opt(feed.title),
        description: non_empty_opt(feed.description),
        language: non_empty_opt(feed.language),
        site_url: feed.site_url,
        feed_thumbnail_url: feed.feed_thumbnail_url,
        items,
    })
}

/// Dispatches XML feed parsing across `YouTube` Atom, arXiv, and RSS/Atom/RDF/Podcast feeds based
/// on the requested [`FeedType`] and optional HTTP(S) `feed_url`.
pub fn parse_feed_xml(
    xml: &str,
    feed_url: Option<&Url>,
    feed_type: FeedType,
) -> Result<ParsedFeedBatch> {
    let http_feed_url = feed_url.filter(|u| {
        matches!(u.scheme(), "http" | "https") && u.host_str().is_some_and(|h| !h.is_empty())
    });
    if feed_type == FeedType::Youtube || http_feed_url.is_some_and(is_youtube_feed_url) {
        return parse_youtube_feed_batch(xml);
    }
    if feed_type == FeedType::Arxiv || http_feed_url.is_some_and(|u| is_arxiv_host(u.host_str())) {
        return parse_arxiv_feed_batch(xml, feed_url);
    }
    parse_rss_feed_batch(xml, feed_url, feed_type == FeedType::Podcast)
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

    #[test]
    fn test_parse_feed_xml_dispatches_youtube_and_arxiv() {
        let yt_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015"
              xmlns:media="http://search.yahoo.com/mrss/"
              xmlns="http://www.w3.org/2005/Atom">
          <title>Channel One</title>
          <entry>
            <yt:videoId>dQw4w9WgXcQ</yt:videoId>
            <title>Short Clip</title>
            <link rel="alternate" href="https://www.youtube.com/shorts/dQw4w9WgXcQ"/>
            <author><name>Channel One</name></author>
            <media:group>
              <media:description>See https://example.com/info</media:description>
            </media:group>
          </entry>
        </feed>"#;
        let yt_url = Url::parse(
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCuAXFkgsw1L7xaCfnd5JJOw",
        )
        .unwrap();
        let yt_batch = parse_feed_xml(yt_xml, Some(&yt_url), FeedType::Rss).unwrap();
        assert_eq!(yt_batch.title.as_deref(), Some("Channel One"));
        assert_eq!(yt_batch.items.len(), 1);
        assert!(yt_batch.items[0].is_short);
        assert!(yt_batch.items[0].is_youtube_plain_description);
        assert_eq!(yt_batch.items[0].content_html, None);
        assert!(yt_batch.items[0].description.contains("https://example.com/info"));

        let arxiv_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:dc="http://purl.org/dc/elements/1.1/">
          <channel>
            <title>cs.AI updates on arXiv.org</title>
            <item>
              <title>Fast Attention</title>
              <link>https://arxiv.org/abs/2501.00001</link>
              <dc:creator>Ada Lovelace</dc:creator>
              <description>arXiv:2501.00001v1 Announce Type: new
Abstract: We study attention.</description>
            </item>
          </channel>
        </rss>"#;
        let arxiv_url = Url::parse("https://rss.arxiv.org/rss/cs.AI").unwrap();
        let arxiv_batch = parse_feed_xml(arxiv_xml, Some(&arxiv_url), FeedType::Rss).unwrap();
        assert_eq!(arxiv_batch.items.len(), 1);
        assert_eq!(arxiv_batch.items[0].title, "Fast Attention");
        assert!(arxiv_batch.items[0].content_html.is_some());
    }
}
