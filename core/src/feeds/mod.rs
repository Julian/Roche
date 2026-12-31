mod antennapod;
mod arxiv;
pub(crate) mod date;
mod document_target;
mod favicon;
mod html_discovery;
mod json_feed;
mod opml;
mod podcast;
mod podcast_filter;
mod rss;
pub(crate) mod subscription_url;
mod xml_feed;
mod youtube;
mod youtube_browse;
pub(crate) mod youtube_html;

pub use antennapod::{
    ANTENNAPOD_SQLITE_MAGIC, AntennaPodImportReport, MAX_ANTENNAPOD_CHAPTERS,
    MAX_ANTENNAPOD_CHAPTERS_PER_ITEM, MAX_ANTENNAPOD_DB_BYTES, MAX_ANTENNAPOD_FEED_DESC_CHARS,
    MAX_ANTENNAPOD_FEEDS, MAX_ANTENNAPOD_ITEM_DESC_CHARS, MAX_ANTENNAPOD_ITEMS,
    MAX_ANTENNAPOD_QUEUE_ITEMS, MAX_ANTENNAPOD_SCHEMA_SQL_CHARS, MAX_ANTENNAPOD_SHORT_TEXT_CHARS,
    MAX_ANTENNAPOD_TINY_TEXT_CHARS, MAX_ANTENNAPOD_TOTAL_TEXT_BYTES, MAX_ANTENNAPOD_URL_CHARS,
    MIN_ANTENNAPOD_DB_BYTES, MappedAntennaPodEpisode, MappedAntennaPodEpisodeOutcome,
    MappedAntennaPodFeed, MappedAntennaPodFeedOutcome, RawAntennaPodEpisode, RawAntennaPodFeed,
    count_antennapod_queue_changes, is_plain_sqlite_table_ddl, map_antennapod_episode,
    map_antennapod_feed, merge_antennapod_feed_settings, merge_antennapod_queue_order,
    validate_antennapod_db_header,
};
use anyhow::Result;
pub use document_target::{
    FeedDocumentSubscriptionTarget, MAX_FEED_DOCUMENT_TARGET_BYTES,
    extract_feed_document_subscription_target,
};
pub use favicon::{
    build_favicon_probe_candidates, extract_html_favicon_urls, is_feed_proxy_host,
    is_svg_favicon_url, is_valid_favicon_response, resolve_and_validate_favicon_url,
    resolve_favicon_candidates, resolve_favicon_homepage_url, upgrade_http_default_port_to_https,
};
pub use html_discovery::{
    DiscoveredFeedMetadata, discover_feed_metadata, extract_overcast_itunes_id_from_html,
    format_plain_text_description_html, format_strict_plain_text_description_html,
};
pub use opml::{OpmlDocument, OpmlExportEntry, export_opml_xml};
pub use podcast::{
    PodcastChapter, PodcastEpisodeMeta, backfill_podcast_metadata_json,
    backfill_podcast_metadata_json_with_progress, extract_podcast_metadata_from_json_str,
    extract_podcast_metadata_from_value, merge_podcast_metadata_json,
    parse_chapters_from_episode_notes, parse_podcast_json_chapters,
    sanitize_entry_metadata_podcast_fields, sanitize_entry_metadata_podcast_json_str,
};
pub use podcast_filter::matches_podcast_episode_filter;
pub use subscription_url::{
    is_feed_subscription_wrapper_url, is_google_podcasts_feed_wrapper_url,
    is_subscribe_on_android_host, unwrap_feed_subscription_url,
};
use url::Url;
pub use xml_feed::parse_duration_secs;
pub use youtube_browse::{
    DEFAULT_YOUTUBE_CLIENT_VERSION, MAX_YOUTUBE_CONTINUATION_LEN, YouTubeBrowseItem,
    YouTubeBrowsePage, build_youtube_browse_continuation_url, build_youtube_browse_post_body,
    clamp_channel_backfill_timestamp, is_valid_youtube_api_key, is_valid_youtube_client_version,
    is_valid_youtube_continuation_token, parse_youtube_browse_continuation_with_options,
    parse_youtube_browse_html_with_options,
};
pub use youtube_html::{
    YouTubeWatchMetadata, extract_youtube_html_channel_avatar, extract_youtube_video_duration_secs,
    parse_youtube_watch_metadata,
};

use crate::{
    classify::infer_feed_type,
    domain::FeedType,
    identity::{canonicalize_sync_url, canonicalize_url_match_key},
    media_urls::{
        extract_youtube_channel_id, extract_youtube_playlist_id, is_arxiv_host, is_direct_pdf_url,
        is_valid_youtube_channel_id, is_valid_youtube_handle, is_youtube_feed_url, is_youtube_host,
        youtube_feed_url_for_channel_id, youtube_feed_url_for_playlist_id,
    },
    url_guard::{parse_public_url, starts_with_http_scheme_ci},
};
use subscription_url::{
    FeedSubscriptionSchemeKind, is_google_podcasts_host, unwrap_feed_subscription_url_with_kind,
};

pub(crate) const MAX_PARSED_FEED_ENTRIES: usize = 1_000;

/// Validated feed creation source: a full [`Url`], a podcast-specific subscription wrapper [`Url`],
/// a 24-character `YouTube` channel ID (`UC...`), or a bare `YouTube` `@handle` (e.g.
/// `@3Blue1Brown`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FeedSource {
    Url(Url),
    PodcastUrl(Url),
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
        if let Some((unwrapped, kind)) = unwrap_feed_subscription_url_with_kind(trimmed) {
            let url = parse_public_url(&unwrapped)?;
            return Ok(match kind {
                FeedSubscriptionSchemeKind::Podcast => Self::PodcastUrl(url),
                FeedSubscriptionSchemeKind::GenericFeed => Self::Url(url),
            });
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
        if is_subscribe_on_android_host(url.host_str()) {
            anyhow::bail!("Invalid Subscribe on Android feed URL");
        }
        if is_google_podcasts_feed_wrapper_url(&url) {
            anyhow::bail!("Invalid Google Podcasts feed URL");
        }
        if is_feed_subscription_wrapper_url(&url) {
            anyhow::bail!("Invalid feed subscription wrapper URL");
        }
        Ok(Self::Url(url))
    }

    /// Resolves this source into `(FeedType, Url)` honoring an optional explicit `FeedType`
    /// override. When `explicit_type` is `None`, auto-detects `YouTube`, arXiv, and podcast
    /// sources (including unwrapped podcast subscription URLs and podcast feed URL patterns).
    pub fn resolve_feed_url(self, explicit_type: Option<FeedType>) -> Result<(FeedType, Url)> {
        if let Some(requested_type) = explicit_type {
            return self.into_feed_url(requested_type);
        }
        let auto_type = match &self {
            Self::PodcastUrl(_) => FeedType::Podcast,
            Self::Url(url) if infer_feed_type(url) == FeedType::Podcast => FeedType::Podcast,
            Self::YouTubeChannelId(_) | Self::YouTubeHandle(_) | Self::Url(_) => FeedType::Rss,
        };
        self.into_feed_url(auto_type)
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
            Self::Url(url) | Self::PodcastUrl(url) => {
                let is_yt_feed = is_youtube_feed_url(&url);
                if matches!(requested_type, FeedType::Youtube | FeedType::Rss | FeedType::Podcast)
                    && !is_yt_feed
                    && let Some(resolved) = Self::resolve_youtube_collection_feed_url(&url)?
                {
                    return Ok(resolved);
                }
                match requested_type {
                    FeedType::Youtube => {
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
                        if is_yt_feed || is_youtube_host(url.host_str()) {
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

    fn resolve_youtube_collection_feed_url(url: &Url) -> Result<Option<(FeedType, Url)>> {
        if let Some(channel_id) = extract_youtube_channel_id(url.as_str()) {
            return Ok(Some((FeedType::Youtube, youtube_feed_url_for_channel_id(&channel_id)?)));
        }
        if let Some(playlist_id) = extract_youtube_playlist_id(url.as_str()) {
            return Ok(Some((FeedType::Youtube, youtube_feed_url_for_playlist_id(&playlist_id)?)));
        }
        Ok(None)
    }

    fn validate_arxiv_feed_url(url: &Url) -> Result<()> {
        let path = url.path();
        if path.starts_with("/abs/") || path.starts_with("/pdf/") || is_direct_pdf_url(url) {
            anyhow::bail!("URL points to a single arXiv paper, not an arXiv feed");
        }
        Ok(())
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

/// Returns `true` when `trimmed` is a generic OS/browser share-sheet subject or untitled
/// fallback label that never represents a genuine publication title.
fn is_generic_placeholder_label(trimmed: &str) -> bool {
    // Reject obvious long titles quickly without allocating.
    if trimmed.len() > 32 {
        return false;
    }
    let normalized = trimmed.split_whitespace().collect::<Vec<_>>().join(" ").to_ascii_lowercase();
    matches!(
        normalized.as_str(),
        "youtube channel"
            | "youtube playlist"
            | "subscribe on android"
            | "google podcasts"
            | "share"
            | "share link"
            | "shared link"
            | "share url"
            | "shared url"
            | "share page"
            | "copy link"
            | "copied link"
            | "untitled"
            | "untitled feed"
    )
}

/// Returns `true` when `title` is a URL, channel ID, or generic fallback/share label for
/// `feed_url`.
///
/// Matches the raw or unwrapped feed URL, a matching `YouTube` channel/playlist URL or `UC...`
/// channel ID, `"YouTube Channel"` / `"YouTube Playlist"`, and generic browser/OS share-sheet or
/// untitled labels (`"Share link"`, `"Share"`, `"Copy link"`, `"Untitled"`, etc.). Unlike
/// [`is_placeholder_feed_title`], this does **not** treat bare domain hostnames such as
/// `lobste.rs` as invalid titles so real publications named after their domain are preserved
/// across sync and OPML round-trips.
#[must_use]
pub fn is_url_placeholder_feed_title(title: &str, feed_url: &str) -> bool {
    let trimmed = title.trim();
    if trimmed.is_empty()
        || is_generic_placeholder_label(trimmed)
        || is_subscribe_on_android_host(Some(trimmed))
        || is_google_podcasts_host(Some(trimmed))
    {
        return true;
    }
    let clean_feed_url = feed_url.trim();
    if !clean_feed_url.is_empty() && trimmed.eq_ignore_ascii_case(clean_feed_url) {
        return true;
    }
    let unwrapped_feed_url = unwrap_feed_subscription_url(clean_feed_url);
    let effective_feed_url = unwrapped_feed_url.as_deref().unwrap_or(clean_feed_url);
    let feed_yt_channel = extract_youtube_channel_id(effective_feed_url);
    if is_valid_youtube_channel_id(trimmed) && feed_yt_channel.as_deref() == Some(trimmed) {
        return true;
    }
    let unwrapped_title_url = unwrap_feed_subscription_url(trimmed);
    let effective_title_url = unwrapped_title_url
        .as_deref()
        .or_else(|| starts_with_http_scheme_ci(trimmed).then_some(trimmed));
    if let Some(title_url) = effective_title_url {
        let canon_title = canonicalize_sync_url(title_url);
        let canon_feed = canonicalize_sync_url(effective_feed_url);
        if !canon_title.is_empty()
            && canon_title.trim_end_matches('/') == canon_feed.trim_end_matches('/')
        {
            return true;
        }
        if let (Some(title_key), Some(feed_key)) =
            (canonicalize_url_match_key(title_url), canonicalize_url_match_key(effective_feed_url))
            && title_key == feed_key
        {
            return true;
        }
        if feed_yt_channel.is_some() && extract_youtube_channel_id(title_url) == feed_yt_channel {
            return true;
        }
        let feed_yt_playlist = extract_youtube_playlist_id(effective_feed_url);
        if feed_yt_playlist.is_some() && extract_youtube_playlist_id(title_url) == feed_yt_playlist
        {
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
pub(crate) fn is_sync_placeholder_feed_title(title: Option<&str>, feed_url: &str) -> bool {
    let Some(raw) = title else {
        return true;
    };
    let trimmed = raw.trim();
    if is_url_placeholder_feed_title(trimmed, feed_url) {
        return true;
    }
    let unwrapped_feed = unwrap_feed_subscription_url(feed_url);
    let effective_feed_url = unwrapped_feed.as_deref().unwrap_or(feed_url).trim();
    if let Ok(parsed) = Url::parse(effective_feed_url)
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
    let unwrapped_feed = unwrap_feed_subscription_url(feed_url);
    let effective_feed_url = unwrapped_feed.as_deref().unwrap_or(feed_url).trim();
    if let Ok(parsed) = Url::parse(effective_feed_url)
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
/// Prefers a non-placeholder `clean_title_override`, upgrades a placeholder `existing_title` with a
/// stronger `fallback_title` (never letting generic share/URL/hostname overrides clobber real
/// titles), and otherwise preserves `existing_title`.
#[must_use]
pub fn resolve_subscribed_feed_title(
    existing_title: &str,
    existing_url: &str,
    clean_title_override: Option<&str>,
    fallback_title: &str,
) -> String {
    let valid_override = clean_title_override
        .map(str::trim)
        .filter(|t| !t.is_empty() && !is_placeholder_feed_title(Some(t), existing_url));
    if let Some(override_title) = valid_override {
        return override_title.to_owned();
    }
    let clean_fallback = fallback_title.trim();
    let should_upgrade = (is_placeholder_feed_title(Some(existing_title), existing_url)
        && !is_placeholder_feed_title(Some(clean_fallback), existing_url))
        || (is_url_placeholder_feed_title(existing_title, existing_url)
            && !clean_fallback.is_empty()
            && !is_url_placeholder_feed_title(clean_fallback, existing_url));
    if should_upgrade { clean_fallback.to_owned() } else { existing_title.to_owned() }
}

/// Normalized item returned by [`parse_feed_document`] / [`parse_feed_xml`] across RSS, Atom,
/// RDF, Podcast, JSON Feed, arXiv, and `YouTube` Atom feeds.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedFeedItem {
    pub title: String,
    pub url: Option<Url>,
    pub guid: Option<String>,
    pub authors: Vec<String>,
    pub published_at: Option<crate::UtcDateTime>,
    pub description: String,
    pub content_html: Option<String>,
    /// Item-specific thumbnail URL (without feed/show fallback artwork).
    ///
    /// Use [`Self::effective_thumbnail_url`] when falling back to channel artwork for media
    /// enclosures.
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
    pub doi: Option<String>,
    pub is_short: bool,
    pub is_youtube_plain_description: bool,
    pub has_shared_url: bool,
}

impl ParsedFeedItem {
    #[must_use]
    pub fn podcast_episode_meta(&self) -> PodcastEpisodeMeta {
        PodcastEpisodeMeta {
            chapters: self.chapters.clone(),
            podcastindex_chapter_url: self.podcastindex_chapter_url.clone(),
            podcastindex_transcript_url: self.podcastindex_transcript_url.clone(),
            podcastindex_transcript_type: self.podcastindex_transcript_type.clone(),
            enclosure_mime_type: self.enclosure_mime_type.clone(),
            enclosure_file_size: self.enclosure_file_size,
            video_url: self.video_url.as_ref().map(|u| u.as_str().to_owned()),
        }
    }

    /// Returns this item's own thumbnail URL, falling back to `episode_fallback_thumbnail_url`
    /// when the item carries an audio or video enclosure.
    #[must_use]
    pub fn effective_thumbnail_url(
        &self,
        episode_fallback_thumbnail_url: Option<&str>,
    ) -> Option<String> {
        self.thumbnail_url.clone().or_else(|| {
            (self.audio_url.is_some() || self.video_url.is_some())
                .then(|| episode_fallback_thumbnail_url.map(str::to_owned))
                .flatten()
        })
    }
}

/// Normalized feed batch returned by [`parse_feed_document`] / [`parse_feed_xml`].
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedFeedBatch {
    pub resolved_feed_type: FeedType,
    pub title: Option<String>,
    pub description: Option<String>,
    pub language: Option<String>,
    pub site_url: Option<Url>,
    pub feed_thumbnail_url: Option<String>,
    pub episode_fallback_thumbnail_url: Option<String>,
    /// Validated public URL advertised by a channel-level `<itunes:new-feed-url>` redirect tag.
    pub new_feed_url: Option<String>,
    pub items: Vec<ParsedFeedItem>,
}

pub(super) fn non_empty_opt(s: String) -> Option<String> {
    (!s.trim().is_empty()).then_some(s)
}

/// Dispatches feed parsing across `YouTube` Atom, arXiv, JSON Feed 1.0/1.1, and
/// RSS/Atom/RDF/Podcast feeds based on the requested [`FeedType`] and optional HTTP(S) `feed_url`.
pub fn parse_feed_document(
    content: &str,
    feed_url: Option<&Url>,
    feed_type: FeedType,
) -> Result<ParsedFeedBatch> {
    let http_feed_url = feed_url.filter(|u| {
        matches!(u.scheme(), "http" | "https") && u.host_str().is_some_and(|h| !h.is_empty())
    });
    if feed_type == FeedType::Youtube || http_feed_url.is_some_and(is_youtube_feed_url) {
        return youtube::parse_youtube_feed_batch(content);
    }
    if feed_type == FeedType::Arxiv || http_feed_url.is_some_and(|u| is_arxiv_host(u.host_str())) {
        return arxiv::parse_arxiv_feed_batch(content, feed_url);
    }
    let trimmed = content.strip_prefix('\u{FEFF}').unwrap_or(content).trim_start();
    if trimmed.starts_with('{') {
        return json_feed::parse_json_feed_batch(trimmed, feed_url, feed_type == FeedType::Podcast);
    }
    rss::parse_rss_feed_batch(content, feed_url, feed_type == FeedType::Podcast)
}

/// Dispatches feed parsing across `YouTube` Atom, arXiv, JSON Feed 1.0/1.1, and
/// RSS/Atom/RDF/Podcast feeds based on the requested [`FeedType`] and optional HTTP(S) `feed_url`.
///
/// Delegates to [`parse_feed_document`].
pub fn parse_feed_xml(
    xml: &str,
    feed_url: Option<&Url>,
    feed_type: FeedType,
) -> Result<ParsedFeedBatch> {
    parse_feed_document(xml, feed_url, feed_type)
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
        assert!(arxiv_batch.items[0].content_html.is_none());
        assert!(arxiv_batch.items[0].description.contains("We study attention."));
    }

    #[test]
    fn test_feed_source_unwraps_subscription_wrappers_and_enforces_ssrf() {
        let soa = FeedSource::parse(
            "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
        )
        .unwrap();
        let (soa_type, soa_url) = soa.clone().resolve_feed_url(None).unwrap();
        assert_eq!(soa_type, FeedType::Podcast);
        assert_eq!(soa_url.as_str(), "https://oxfordacademic.blubrry.net/feed/podcast/");
        // Explicit override respected
        let (explicit_rss, _) = soa.resolve_feed_url(Some(FeedType::Rss)).unwrap();
        assert_eq!(explicit_rss, FeedType::Rss);

        let pcast = FeedSource::parse("pcast://pod.example.com/custom").unwrap();
        let (pcast_type, pcast_url) = pcast.resolve_feed_url(None).unwrap();
        assert_eq!(pcast_type, FeedType::Podcast);
        assert_eq!(pcast_url.as_str(), "https://pod.example.com/custom");

        let feed_scheme = FeedSource::parse("feed:http://blog.example.com/rss.xml").unwrap();
        let (feed_type, feed_url) = feed_scheme.resolve_feed_url(None).unwrap();
        assert_eq!(feed_type, FeedType::Rss);
        assert_eq!(feed_url.as_str(), "http://blog.example.com/rss.xml");

        // Podcast wrapper around a YouTube channel URL still resolves to FeedType::Youtube
        let yt_wrapped = FeedSource::parse("pcast://www.youtube.com/@3Blue1Brown").unwrap();
        let (yt_type, yt_url) = yt_wrapped.resolve_feed_url(None).unwrap();
        assert_eq!(yt_type, FeedType::Youtube);
        assert_eq!(yt_url.as_str(), "https://www.youtube.com/@3Blue1Brown");

        let gpod = FeedSource::parse(
            "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3RoZS12ZXJ5LXNob3J0LWludHJvZHVjdGlvbnMtcG9kY2FzdC8",
        )
        .unwrap();
        let (gpod_type, gpod_url) = gpod.resolve_feed_url(None).unwrap();
        assert_eq!(gpod_type, FeedType::Podcast);
        assert_eq!(
            gpod_url.as_str(),
            "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
        );

        let blubrry_direct = FeedSource::parse(
            "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/",
        )
        .unwrap();
        let (blubrry_type, _) = blubrry_direct.resolve_feed_url(None).unwrap();
        assert_eq!(blubrry_type, FeedType::Podcast);

        // Bare/malformed wrappers and SSRF / credentialed targets MUST be rejected
        for rejected in [
            "https://subscribeonandroid.com/",
            "https://subscribeonandroid.com/about",
            "https://subscribeonandroid.com/127.0.0.1/feed.xml",
            "https://subscribeonandroid.com/localhost/feed.xml",
            "https://subscribeonandroid.com/user:pass@example.com/feed.xml",
            "https://podcasts.google.com/feed",
            "https://podcasts.google.com/feed/",
            "https://podcasts.google.com/feed/!!!",
            "https://podcasts.google.com/feed/aGVsbG8=",
            "https://podcasts.google.com/feed/aHR0cDovLzEyNy4wLjAuMS9mZWVkLnhtbA",
            "https://podcasts.google.com/feed/aHR0cHM6Ly91c2VyOnBhc3NAZXhhbXBsZS5jb20vZmVlZC54bWw=",
            "pcast://127.0.0.1/feed.xml",
            "pcast://nas.tail123.ts.net/feed.xml",
            "pcast://user:pass@example.com/feed.xml",
            "feed:javascript:alert(1)",
        ] {
            assert!(FeedSource::parse(rejected).is_err(), "expected error for {rejected}");
        }
    }

    #[test]
    fn test_generic_share_placeholder_titles_and_resolve_subscribed_feed_title() {
        let pod_url = "https://oxfordacademic.blubrry.net/feed/podcast/";
        for generic in [
            "Share",
            "Share link",
            "SHARE LINK",
            "  Share   Link  ",
            "Shared link",
            "Share URL",
            "Shared URL",
            "Share page",
            "Copy link",
            "Copied link",
            "Untitled",
            "Untitled feed",
            "Subscribe on Android",
            "Google Podcasts",
            "subscribeonandroid.com",
            "www.subscribeonandroid.com",
            "podcasts.google.com",
            "https://subscribeonandroid.com/oxfordacademic.blubrry.net/feed/podcast/",
            "https://podcasts.google.com/feed/aHR0cHM6Ly9veGZvcmRhY2FkZW1pYy5ibHVicnJ5Lm5ldC9mZWVkL3BvZGNhc3Qv",
            "pcast://oxfordacademic.blubrry.net/feed/podcast/",
        ] {
            assert!(
                is_url_placeholder_feed_title(generic, pod_url),
                "expected URL/generic placeholder for {generic:?}"
            );
            assert!(
                is_sync_placeholder_feed_title(Some(generic), pod_url),
                "expected sync placeholder for {generic:?}"
            );
            assert!(
                is_placeholder_feed_title(Some(generic), pod_url),
                "expected placeholder for {generic:?}"
            );
            assert_eq!(clean_non_placeholder_title(Some(generic), pod_url, pod_url), None);
        }
        assert!(is_placeholder_feed_title(
            Some("oxfordacademic.blubrry.net"),
            "pcast://oxfordacademic.blubrry.net/feed/podcast/",
        ));
        assert!(is_sync_placeholder_feed_title(
            Some("youtube.com"),
            "feed://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw",
        ));

        // Real titles containing words like "Share" or "Untitled", plus domain-named feeds and
        // non-URL "Saved Link", remain intact.
        for real in
            ["Very Short Introductions Podcast", "Share Your Story", "Untitled Goose Podcast"]
        {
            assert!(!is_url_placeholder_feed_title(real, pod_url));
            assert!(!is_placeholder_feed_title(Some(real), pod_url));
            assert_eq!(
                clean_non_placeholder_title(Some(real), pod_url, pod_url).as_deref(),
                Some(real)
            );
        }
        assert!(!is_placeholder_feed_title(Some("Saved Link"), "not-a-valid-url"));
        assert!(!is_url_placeholder_feed_title("lobste.rs", "https://lobste.rs/rss"));
        assert!(!is_sync_placeholder_feed_title(Some("lobste.rs"), "https://lobste.rs/rss"));
    }

    #[test]
    fn test_resolve_subscribed_feed_title_never_clobbers_with_placeholders() {
        let pod_url = "https://oxfordacademic.blubrry.net/feed/podcast/";
        // Placeholder overrides never clobber real or discovered titles
        assert_eq!(
            resolve_subscribed_feed_title(
                "Very Short Introductions Podcast",
                pod_url,
                Some("Share link"),
                "oxfordacademic.blubrry.net",
            ),
            "Very Short Introductions Podcast"
        );
        assert_eq!(
            resolve_subscribed_feed_title(
                "oxfordacademic.blubrry.net",
                pod_url,
                Some("Share link"),
                "Very Short Introductions Podcast",
            ),
            "Very Short Introductions Podcast"
        );
        assert_eq!(
            resolve_subscribed_feed_title(
                "oxfordacademic.blubrry.net",
                pod_url,
                Some(pod_url),
                "Very Short Introductions Podcast",
            ),
            "Very Short Introductions Podcast"
        );
        assert_eq!(
            resolve_subscribed_feed_title(
                "oxfordacademic.blubrry.net",
                pod_url,
                Some("oxfordacademic.blubrry.net"),
                "Very Short Introductions Podcast",
            ),
            "Very Short Introductions Podcast"
        );
        assert_eq!(
            resolve_subscribed_feed_title(
                "Share link",
                pod_url,
                None,
                "oxfordacademic.blubrry.net",
            ),
            "oxfordacademic.blubrry.net"
        );
        // Explicit real user rename still overrides existing title
        assert_eq!(
            resolve_subscribed_feed_title(
                "Very Short Introductions Podcast",
                pod_url,
                Some("Oxford VSI"),
                "Very Short Introductions Podcast",
            ),
            "Oxford VSI"
        );
    }

    #[test]
    fn test_parse_feed_xml_dispatches_json_feed_and_rejects_generic_json() {
        let json_feed = "\u{FEFF}{\"version\":\"https://jsonfeed.org/version/1.1\",\"title\":\"JSON Blog\",\"home_page_url\":\"https://jsonblog.example.org/\",\"items\":[{\"id\":\"1\",\"url\":\"https://jsonblog.example.org/p1\",\"title\":\"Hello JSON\",\"content_text\":\"Body text\"}]}";
        let feed_url = Url::parse("https://jsonblog.example.org/feed.json").unwrap();
        let batch = parse_feed_xml(json_feed, Some(&feed_url), FeedType::Rss).unwrap();
        assert_eq!(batch.resolved_feed_type, FeedType::Rss);
        assert_eq!(batch.title.as_deref(), Some("JSON Blog"));
        assert_eq!(batch.items.len(), 1);
        assert_eq!(batch.items[0].title, "Hello JSON");

        // Non-feed payloads (arbitrary JSON, JSON array, missing version, HTML 404) fail cleanly
        for bad in [
            r#"{"title": "Not a feed"}"#,
            r#"{"items": []}"#,
            r#"[{"id": 1}]"#,
            "<!DOCTYPE html><html><head><title>404 Not Found</title></head><body>Missing</body></html>",
        ] {
            assert!(
                parse_feed_document(bad, None, FeedType::Rss).is_err(),
                "expected Err for non-feed document: {bad}"
            );
        }
    }
}
