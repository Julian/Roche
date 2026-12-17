#![allow(clippy::needless_pass_by_value)]

use std::str::FromStr as _;

use chrono::DateTime;
use roche_core::{
    domain::{FeedType, NewEpisodesAction, PodcastFeedSettings},
    feeds::{
        DiscoveredFeedMetadata, MappedAntennaPodEpisodeOutcome, MappedAntennaPodFeedOutcome,
        OpmlDocument, OpmlExportEntry, ParsedFeedBatch, ParsedFeedItem, PodcastChapter,
        PodcastEpisodeMeta, RawAntennaPodEpisode, RawAntennaPodFeed, YouTubeBrowseItem,
        YouTubeBrowsePage, backfill_podcast_metadata_json_with_progress,
        build_youtube_browse_continuation_url, build_youtube_browse_post_body,
        clean_non_placeholder_title, count_antennapod_queue_changes, decode_html_entities,
        discover_feed_metadata, export_opml_xml, extract_feed_candidates_from_html,
        extract_html_favicon_urls, extract_innertube_api_key, extract_innertube_client_version,
        extract_podcast_metadata_from_value, extract_youtube_html_channel_avatar,
        extract_youtube_html_channel_title, extract_youtube_video_duration_secs,
        extract_yt_initial_data_json, format_plain_text_description_html,
        is_placeholder_feed_title, is_sync_placeholder_feed_title, is_url_placeholder_feed_title,
        is_valid_youtube_api_key, is_valid_youtube_client_version,
        is_valid_youtube_continuation_token, map_antennapod_episode, map_antennapod_feed,
        matches_podcast_episode_filter, merge_antennapod_feed_settings,
        merge_antennapod_queue_order, merge_podcast_metadata_json_with_progress,
        normalize_podcast_chapters, parse_chapters_from_episode_notes, parse_duration_secs,
        parse_feed_xml, parse_podcast_filter_terms, parse_podcast_json_chapters,
        parse_podlove_timestamp_ms, parse_relative_published_at,
        parse_youtube_browse_continuation_with_options, parse_youtube_browse_html_with_options,
        resolve_subscribed_feed_title, sanitize_entry_metadata_podcast_fields,
        validate_antennapod_db_header,
    },
};
use serde_json::Value;
use url::Url;

const MAX_OPML_INPUT_BYTES: usize = 10 * 1024 * 1024;

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum FfiFeedError {
    #[error("{reason}")]
    InvalidInput { reason: String },
}

fn invalid_input(err: impl ToString) -> FfiFeedError {
    FfiFeedError::InvalidInput { reason: err.to_string() }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiPodcastChapter {
    pub title: String,
    pub start_ms: i64,
    pub link: Option<String>,
    pub image_url: Option<String>,
}

impl From<PodcastChapter> for FfiPodcastChapter {
    fn from(ch: PodcastChapter) -> Self {
        Self { title: ch.title, start_ms: ch.start_ms, link: ch.link, image_url: ch.image_url }
    }
}

impl From<FfiPodcastChapter> for PodcastChapter {
    fn from(ch: FfiPodcastChapter) -> Self {
        Self { title: ch.title, start_ms: ch.start_ms, link: ch.link, image_url: ch.image_url }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiPodcastEpisodeMetaPatch {
    pub chapters: Vec<FfiPodcastChapter>,
    pub podcastindex_chapter_url: Option<String>,
    pub podcastindex_transcript_url: Option<String>,
    pub podcastindex_transcript_type: Option<String>,
    pub played_duration_ms: Option<i64>,
    pub enclosure_mime_type: Option<String>,
    pub enclosure_file_size: Option<i64>,
    pub video_url: Option<String>,
}

impl FfiPodcastEpisodeMetaPatch {
    fn into_core_and_progress(self) -> (PodcastEpisodeMeta, Option<i64>) {
        let meta = PodcastEpisodeMeta {
            chapters: self.chapters.into_iter().map(PodcastChapter::from).collect(),
            podcastindex_chapter_url: self.podcastindex_chapter_url,
            podcastindex_transcript_url: self.podcastindex_transcript_url,
            podcastindex_transcript_type: self.podcastindex_transcript_type,
            enclosure_mime_type: self.enclosure_mime_type,
            enclosure_file_size: self.enclosure_file_size,
            video_url: self.video_url,
        };
        (meta, self.played_duration_ms)
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiPodcastFeedSettings {
    pub auto_download_episodes: bool,
    pub custom_playback_speed: Option<f64>,
    pub skip_intro_secs: i64,
    pub skip_ending_secs: i64,
    pub skip_silence: Option<bool>,
    pub new_episodes_action: String,
    pub include_filter: String,
    pub exclude_filter: String,
    pub min_duration_secs: Option<i64>,
}

impl From<FfiPodcastFeedSettings> for PodcastFeedSettings {
    fn from(s: FfiPodcastFeedSettings) -> Self {
        Self {
            auto_download_episodes: s.auto_download_episodes,
            custom_playback_speed: s.custom_playback_speed,
            skip_intro_secs: s.skip_intro_secs,
            skip_ending_secs: s.skip_ending_secs,
            skip_silence: s.skip_silence,
            new_episodes_action: NewEpisodesAction::from_str(&s.new_episodes_action)
                .unwrap_or_default(),
            include_filter: s.include_filter,
            exclude_filter: s.exclude_filter,
            min_duration_secs: s.min_duration_secs,
        }
    }
}

impl From<PodcastFeedSettings> for FfiPodcastFeedSettings {
    fn from(s: PodcastFeedSettings) -> Self {
        Self {
            auto_download_episodes: s.auto_download_episodes,
            custom_playback_speed: s.custom_playback_speed,
            skip_intro_secs: s.skip_intro_secs,
            skip_ending_secs: s.skip_ending_secs,
            skip_silence: s.skip_silence,
            new_episodes_action: s.new_episodes_action.as_str().to_owned(),
            include_filter: s.include_filter,
            exclude_filter: s.exclude_filter,
            min_duration_secs: s.min_duration_secs,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiParsedFeedItem {
    pub title: String,
    pub url: Option<String>,
    pub guid: Option<String>,
    pub authors: Vec<String>,
    pub published_at_epoch_secs: Option<i64>,
    pub description: String,
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    pub audio_url: Option<String>,
    pub video_url: Option<String>,
    pub enclosure_mime_type: Option<String>,
    pub enclosure_file_size: Option<i64>,
    pub duration_secs: Option<i64>,
    pub chapters: Vec<FfiPodcastChapter>,
    pub podcastindex_chapter_url: Option<String>,
    pub podcastindex_transcript_url: Option<String>,
    pub podcastindex_transcript_type: Option<String>,
    pub is_short: bool,
    pub is_youtube_plain_description: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiParsedFeedBatch {
    pub title: Option<String>,
    pub description: Option<String>,
    pub language: Option<String>,
    pub site_url: Option<String>,
    pub feed_thumbnail_url: Option<String>,
    pub items: Vec<FfiParsedFeedItem>,
}

impl From<ParsedFeedItem> for FfiParsedFeedItem {
    fn from(item: ParsedFeedItem) -> Self {
        Self {
            title: item.title,
            url: item.url.map(String::from),
            guid: item.guid,
            authors: item.authors,
            published_at_epoch_secs: item.published_at.map(|dt| dt.timestamp()),
            description: item.description,
            content_html: item.content_html,
            thumbnail_url: item.thumbnail_url,
            audio_url: item.audio_url.map(String::from),
            video_url: item.video_url.map(String::from),
            enclosure_mime_type: item.enclosure_mime_type,
            enclosure_file_size: item.enclosure_file_size,
            duration_secs: item.duration_secs,
            chapters: item.chapters.into_iter().map(FfiPodcastChapter::from).collect(),
            podcastindex_chapter_url: item.podcastindex_chapter_url,
            podcastindex_transcript_url: item.podcastindex_transcript_url,
            podcastindex_transcript_type: item.podcastindex_transcript_type,
            is_short: item.is_short,
            is_youtube_plain_description: item.is_youtube_plain_description,
        }
    }
}

impl From<ParsedFeedBatch> for FfiParsedFeedBatch {
    fn from(batch: ParsedFeedBatch) -> Self {
        Self {
            title: batch.title,
            description: batch.description,
            language: batch.language,
            site_url: batch.site_url.map(String::from),
            feed_thumbnail_url: batch.feed_thumbnail_url,
            items: batch.items.into_iter().map(FfiParsedFeedItem::from).collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiOpmlOutline {
    pub feed_type: String,
    pub xml_url: String,
    pub title: Option<String>,
    pub html_url: Option<String>,
    pub show_in_inbox: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiOpmlExportEntry {
    pub feed_type: String,
    pub xml_url: String,
    pub title: String,
    pub html_url: Option<String>,
    pub show_in_inbox: bool,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiDiscoveredFeedMetadata {
    pub candidates: Vec<String>,
    pub page_title: Option<String>,
    pub site_favicon_url: Option<String>,
    pub site_favicon_urls: Vec<String>,
    pub youtube_channel_id: Option<String>,
    pub youtube_channel_title: Option<String>,
    pub youtube_channel_avatar_url: Option<String>,
}

impl From<DiscoveredFeedMetadata> for FfiDiscoveredFeedMetadata {
    fn from(meta: DiscoveredFeedMetadata) -> Self {
        Self {
            candidates: meta.candidates.into_iter().map(String::from).collect(),
            page_title: meta.page_title,
            site_favicon_url: meta.site_favicon_url,
            site_favicon_urls: meta.site_favicon_urls,
            youtube_channel_id: meta.youtube_channel_id,
            youtube_channel_title: meta.youtube_channel_title,
            youtube_channel_avatar_url: meta
                .youtube_channel_avatar_url
                .filter(|u| u.starts_with("https://")),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiYoutubeBrowseItem {
    pub video_id: String,
    pub watch_url: String,
    pub title: String,
    pub author: Option<String>,
    pub thumbnail_url: Option<String>,
    pub duration_secs: Option<i64>,
    pub published_at_epoch_secs: Option<i64>,
    pub is_short: bool,
}

impl From<YouTubeBrowseItem> for FfiYoutubeBrowseItem {
    fn from(item: YouTubeBrowseItem) -> Self {
        Self {
            video_id: item.video_id,
            watch_url: item.watch_url.into(),
            title: item.title,
            author: item.author,
            thumbnail_url: item.thumbnail_url,
            duration_secs: item.duration_secs,
            published_at_epoch_secs: item.published_at.map(|dt| dt.timestamp()),
            is_short: item.is_short,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiYoutubeBrowsePage {
    pub items: Vec<FfiYoutubeBrowseItem>,
    pub continuation: Option<String>,
    pub api_key: Option<String>,
    pub client_version: Option<String>,
    pub channel_title: Option<String>,
}

impl From<YouTubeBrowsePage> for FfiYoutubeBrowsePage {
    fn from(page: YouTubeBrowsePage) -> Self {
        Self {
            items: page.items.into_iter().map(FfiYoutubeBrowseItem::from).collect(),
            continuation: page.continuation,
            api_key: page.api_key,
            client_version: page.client_version,
            channel_title: page.channel_title,
        }
    }
}

// ---------------------------------------------------------------------------
// Duration & HTML entity helpers
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn feed_parse_duration_secs(raw: String) -> Option<i64> {
    parse_duration_secs(&raw)
}

#[uniffi::export]
#[must_use]
pub fn feed_decode_html_entities(raw: String) -> String {
    decode_html_entities(&raw)
}

// ---------------------------------------------------------------------------
// XML Feed Parsing (RSS / Atom / RDF / Podcast / arXiv / YouTube Atom)
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn feed_parse_xml(
    xml: String,
    feed_url: String,
    feed_type: String,
) -> Result<FfiParsedFeedBatch, FfiFeedError> {
    let parsed_url = Url::parse(feed_url.trim()).ok();
    parse_feed_xml(&xml, parsed_url.as_ref(), parse_feed_type_opt(&feed_type))
        .map(FfiParsedFeedBatch::from)
        .map_err(invalid_input)
}

// ---------------------------------------------------------------------------
// Podcast Metadata, Chapters, Filter & Feed Settings
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn podcast_parse_podlove_timestamp_ms(raw: String) -> Option<i64> {
    parse_podlove_timestamp_ms(&raw)
}

#[uniffi::export]
#[must_use]
pub fn podcast_normalize_chapters(chapters: Vec<FfiPodcastChapter>) -> Vec<FfiPodcastChapter> {
    let core_chapters: Vec<PodcastChapter> =
        chapters.into_iter().map(PodcastChapter::from).collect();
    normalize_podcast_chapters(core_chapters).into_iter().map(FfiPodcastChapter::from).collect()
}

#[uniffi::export]
#[must_use]
pub fn podcast_parse_json_chapters(raw_json: String) -> Vec<FfiPodcastChapter> {
    parse_podcast_json_chapters(&raw_json).into_iter().map(FfiPodcastChapter::from).collect()
}

#[uniffi::export]
#[must_use]
pub fn podcast_parse_show_notes_chapters(raw_html_or_text: String) -> Vec<FfiPodcastChapter> {
    parse_chapters_from_episode_notes(&raw_html_or_text)
        .into_iter()
        .map(FfiPodcastChapter::from)
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn podcast_extract_metadata_chapters(metadata_json: String) -> Vec<FfiPodcastChapter> {
    let Ok(val) = serde_json::from_str::<Value>(&metadata_json) else {
        return Vec::new();
    };
    extract_podcast_metadata_from_value(Some(&val))
        .chapters
        .into_iter()
        .map(FfiPodcastChapter::from)
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn podcast_sanitize_metadata_json(raw_json: String) -> Option<String> {
    let trimmed = raw_json.trim();
    if trimmed.is_empty() {
        return None;
    }
    let mut val = serde_json::from_str::<Value>(trimmed).ok()?;
    if !val.is_object() {
        return None;
    }
    sanitize_entry_metadata_podcast_fields(&mut val);
    Some(val.to_string())
}

#[uniffi::export]
#[must_use]
pub fn podcast_merge_metadata_json(
    existing_json: Option<String>,
    patch: FfiPodcastEpisodeMetaPatch,
) -> String {
    let (meta, played_duration_ms) = patch.into_core_and_progress();
    let existing = existing_json.as_deref().and_then(|raw| serde_json::from_str::<Value>(raw).ok());
    merge_podcast_metadata_json_with_progress(existing.as_ref(), &meta, played_duration_ms)
        .as_ref()
        .map_or_else(|| "{}".to_owned(), ToString::to_string)
}

#[uniffi::export]
#[must_use]
pub fn podcast_backfill_metadata_json(
    existing_json: String,
    patch: FfiPodcastEpisodeMetaPatch,
    replace_video_url: bool,
) -> Option<String> {
    let (meta, played_duration_ms) = patch.into_core_and_progress();
    let rotated = replace_video_url.then_some(meta.video_url.as_deref()).flatten();
    backfill_podcast_metadata_json_with_progress(&existing_json, &meta, played_duration_ms, rotated)
}

#[uniffi::export]
#[must_use]
pub fn podcast_parse_filter_terms(raw: String) -> Vec<String> {
    parse_podcast_filter_terms(&raw)
}

#[uniffi::export]
#[must_use]
pub fn podcast_matches_episode_filter(
    settings: FfiPodcastFeedSettings,
    title: String,
    duration_secs: Option<i64>,
) -> bool {
    let core_settings = PodcastFeedSettings::from(settings);
    matches_podcast_episode_filter(&core_settings, &title, duration_secs)
}

#[uniffi::export]
#[must_use]
pub fn podcast_sanitize_feed_settings(settings: FfiPodcastFeedSettings) -> FfiPodcastFeedSettings {
    PodcastFeedSettings::from(settings).sanitize_for_sync().into()
}

// ---------------------------------------------------------------------------
// OPML Import & Export
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn opml_parse_document(opml_xml: String) -> Result<Vec<FfiOpmlOutline>, FfiFeedError> {
    if opml_xml.len() > MAX_OPML_INPUT_BYTES {
        return Err(invalid_input("OPML file is too large"));
    }
    if opml_xml.trim().is_empty() {
        return Ok(Vec::new());
    }
    let outlines = OpmlDocument::parse(&opml_xml)
        .into_iter()
        .map(|o| FfiOpmlOutline {
            feed_type: o.feed_type.as_str().to_owned(),
            xml_url: o.xml_url.into(),
            title: o.title,
            html_url: o.html_url,
            show_in_inbox: o.show_in_inbox,
        })
        .collect();
    Ok(outlines)
}

fn parse_feed_type_opt(raw: &str) -> FeedType {
    match raw.trim().to_ascii_lowercase().as_str() {
        "podcast" => FeedType::Podcast,
        "youtube" => FeedType::Youtube,
        "arxiv" => FeedType::Arxiv,
        _ => FeedType::Rss,
    }
}

#[uniffi::export]
#[must_use]
pub fn opml_export_xml(entries: Vec<FfiOpmlExportEntry>, head_title: String) -> String {
    let core_entries: Vec<OpmlExportEntry> = entries
        .into_iter()
        .map(|entry| OpmlExportEntry {
            feed_type: parse_feed_type_opt(&entry.feed_type),
            xml_url: entry.xml_url,
            title: entry.title,
            html_url: entry.html_url,
            show_in_inbox: entry.show_in_inbox,
        })
        .collect();
    export_opml_xml(&core_entries, &head_title)
}

// ---------------------------------------------------------------------------
// YouTube Discovery & HTML Feed Discovery
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn youtube_extract_video_duration_secs(raw_html: String) -> Option<i64> {
    extract_youtube_video_duration_secs(&raw_html)
}

#[uniffi::export]
#[must_use]
pub fn youtube_format_plain_description_html(raw_text: String) -> String {
    format_plain_text_description_html(&raw_text)
}

#[uniffi::export]
#[must_use]
pub fn youtube_extract_html_channel_title(raw_html: String, page_url: String) -> Option<String> {
    extract_youtube_html_channel_title(&raw_html, &page_url)
}

#[uniffi::export]
#[must_use]
pub fn youtube_extract_html_channel_avatar(raw_html: String, page_url: String) -> Option<String> {
    extract_youtube_html_channel_avatar(&raw_html, &page_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_extract_candidates_from_html(raw_html: String, base_url: String) -> Vec<String> {
    extract_feed_candidates_from_html(&raw_html, &base_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_extract_html_favicon_urls(html: String, page_url: String) -> Vec<String> {
    extract_html_favicon_urls(&html, &page_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_discover_metadata(raw_html: String, base_url: String) -> FfiDiscoveredFeedMetadata {
    let Ok(parsed_url) = Url::parse(base_url.trim()) else {
        return FfiDiscoveredFeedMetadata::default();
    };
    discover_feed_metadata(&raw_html, &parsed_url).into()
}

// ---------------------------------------------------------------------------
// YouTube Browse Backfill
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn youtube_is_valid_api_key(value: String) -> bool {
    is_valid_youtube_api_key(&value)
}

#[uniffi::export]
#[must_use]
pub fn youtube_is_valid_client_version(value: String) -> bool {
    is_valid_youtube_client_version(&value)
}

#[uniffi::export]
#[must_use]
pub fn youtube_is_valid_continuation_token(value: String) -> bool {
    is_valid_youtube_continuation_token(&value)
}

#[uniffi::export]
pub fn youtube_build_browse_continuation_url(api_key: String) -> Result<String, FfiFeedError> {
    build_youtube_browse_continuation_url(&api_key)
        .ok_or_else(|| invalid_input("Invalid YouTube API key"))
}

#[uniffi::export]
pub fn youtube_build_browse_post_body(
    continuation: String,
    client_version: Option<String>,
) -> Result<String, FfiFeedError> {
    build_youtube_browse_post_body(&continuation, client_version.as_deref())
        .ok_or_else(|| invalid_input("Invalid YouTube continuation token"))
}

#[uniffi::export]
#[must_use]
pub fn youtube_extract_innertube_api_key(html: String) -> Option<String> {
    extract_innertube_api_key(&html)
}

#[uniffi::export]
#[must_use]
pub fn youtube_extract_innertube_client_version(html: String) -> Option<String> {
    extract_innertube_client_version(&html)
}

#[uniffi::export]
#[must_use]
pub fn youtube_extract_yt_initial_data_json(html: String) -> Option<String> {
    extract_yt_initial_data_json(&html)
}

#[uniffi::export]
#[must_use]
pub fn youtube_parse_relative_published_at_epoch_secs(
    raw: String,
    now_epoch_secs: i64,
) -> Option<i64> {
    let now = DateTime::from_timestamp(now_epoch_secs, 0)?;
    parse_relative_published_at(&raw, now).map(|dt| dt.timestamp())
}

#[uniffi::export]
pub fn youtube_parse_browse_html(
    html: String,
    now_epoch_secs: i64,
    is_playlist: bool,
    default_author: Option<String>,
) -> Result<FfiYoutubeBrowsePage, FfiFeedError> {
    let now = DateTime::from_timestamp(now_epoch_secs, 0).ok_or_else(|| {
        invalid_input("Invalid UTC epoch timestamp for YouTube browse HTML parse")
    })?;
    parse_youtube_browse_html_with_options(&html, now, is_playlist, default_author.as_deref())
        .map(FfiYoutubeBrowsePage::from)
        .map_err(invalid_input)
}

#[uniffi::export]
pub fn youtube_parse_browse_continuation(
    json_body: String,
    now_epoch_secs: i64,
    is_playlist: bool,
    default_author: Option<String>,
) -> Result<FfiYoutubeBrowsePage, FfiFeedError> {
    let now = DateTime::from_timestamp(now_epoch_secs, 0).ok_or_else(|| {
        invalid_input("Invalid UTC epoch timestamp for YouTube browse continuation parse")
    })?;
    parse_youtube_browse_continuation_with_options(
        &json_body,
        now,
        is_playlist,
        default_author.as_deref(),
    )
    .map(FfiYoutubeBrowsePage::from)
    .map_err(invalid_input)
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

#[derive(Debug, Default, Clone, PartialEq, uniffi::Record)]
pub struct FfiAntennaPodRawFeed {
    pub title: Option<String>,
    pub custom_title: Option<String>,
    pub download_url: Option<String>,
    pub link: Option<String>,
    pub description: Option<String>,
    pub language: Option<String>,
    pub author: Option<String>,
    pub image_url: Option<String>,
    pub username: Option<String>,
    pub password: Option<String>,
    pub auto_download: i64,
    pub include_filter: Option<String>,
    pub exclude_filter: Option<String>,
    pub minimal_duration_filter: Option<i64>,
    pub keep_updated: i64,
    pub feed_playback_speed: Option<f64>,
    pub feed_skip_intro: i64,
    pub feed_skip_ending: i64,
    pub new_episodes_action: i64,
    pub feed_skip_silence: Option<i64>,
    pub tags: Option<String>,
    pub state: i64,
    pub has_user_touched_episodes: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiAntennaPodMappedFeed {
    pub feed_url: String,
    pub site_url: Option<String>,
    pub title: String,
    pub description: Option<String>,
    pub language: Option<String>,
    pub author: Option<String>,
    pub thumbnail_url: Option<String>,
    pub is_active: bool,
    pub show_in_inbox: bool,
    pub podcast_settings: FfiPodcastFeedSettings,
    pub tags: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiAntennaPodMappedFeedResult {
    pub feed: Option<FfiAntennaPodMappedFeed>,
    pub skip_reason: Option<String>,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiAntennaPodRawEpisode {
    pub title: Option<String>,
    pub pub_date_ms: Option<i64>,
    pub read: i64,
    pub in_queue: bool,
    pub is_shared_link: bool,
    pub link: Option<String>,
    pub description: Option<String>,
    pub item_identifier: Option<String>,
    pub image_url: Option<String>,
    pub podcastindex_chapter_url: Option<String>,
    pub podcastindex_transcript_url: Option<String>,
    pub podcastindex_transcript_type: Option<String>,
    pub media_download_url: Option<String>,
    pub media_duration_ms: Option<i64>,
    pub media_position_ms: Option<i64>,
    pub media_filesize: Option<i64>,
    pub media_mime_type: Option<String>,
    pub media_playback_completion_ms: Option<i64>,
    pub media_last_played_ms: Option<i64>,
    pub media_played_duration_ms: Option<i64>,
    pub chapters: Vec<FfiPodcastChapter>,
    pub fallback_author: Option<String>,
    pub fallback_thumbnail_url: Option<String>,
    pub import_now_ms: i64,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiAntennaPodMappedEpisode {
    pub url: String,
    pub has_shared_url: bool,
    pub title: String,
    pub guid: Option<String>,
    pub published_at_ms: Option<i64>,
    pub summary: Option<String>,
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    pub creators: Vec<String>,
    pub content_type: String,
    pub audio_url: Option<String>,
    pub video_url: Option<String>,
    pub duration_secs: Option<i64>,
    pub file_size: Option<i64>,
    pub inbox_state: String,
    pub is_finished: bool,
    pub read_at_ms: Option<i64>,
    pub progress: f64,
    pub interaction_updated_at_ms: Option<i64>,
    pub played_duration_ms: Option<i64>,
    pub chapters_count: u64,
    pub metadata_json: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiAntennaPodMappedEpisodeResult {
    pub episode: Option<FfiAntennaPodMappedEpisode>,
    pub skip_reason: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiAntennaPodMergedFeedSettings {
    pub settings: FfiPodcastFeedSettings,
    pub changed: bool,
}

#[uniffi::export]
pub fn antennapod_validate_db_header(
    header: Vec<u8>,
    total_bytes: u64,
) -> Result<(), FfiFeedError> {
    validate_antennapod_db_header(&header, total_bytes).map_err(invalid_input)
}

#[uniffi::export]
#[must_use]
pub fn antennapod_map_feed(raw: FfiAntennaPodRawFeed) -> FfiAntennaPodMappedFeedResult {
    let core_raw = RawAntennaPodFeed {
        title: raw.title,
        custom_title: raw.custom_title,
        download_url: raw.download_url,
        link: raw.link,
        description: raw.description,
        language: raw.language,
        author: raw.author,
        image_url: raw.image_url,
        username: raw.username,
        password: raw.password,
        auto_download: raw.auto_download,
        include_filter: raw.include_filter,
        exclude_filter: raw.exclude_filter,
        minimal_duration_filter: raw.minimal_duration_filter,
        keep_updated: raw.keep_updated,
        feed_playback_speed: raw.feed_playback_speed,
        feed_skip_intro: raw.feed_skip_intro,
        feed_skip_ending: raw.feed_skip_ending,
        new_episodes_action: raw.new_episodes_action,
        feed_skip_silence: raw.feed_skip_silence,
        tags: raw.tags,
        state: raw.state,
        has_user_touched_episodes: raw.has_user_touched_episodes,
    };
    match map_antennapod_feed(&core_raw) {
        MappedAntennaPodFeedOutcome::Import(boxed) => {
            let f = *boxed;
            FfiAntennaPodMappedFeedResult {
                feed: Some(FfiAntennaPodMappedFeed {
                    feed_url: f.feed_url,
                    site_url: f.site_url,
                    title: f.title,
                    description: f.description,
                    language: f.language,
                    author: f.author,
                    thumbnail_url: f.thumbnail_url,
                    is_active: f.is_active,
                    show_in_inbox: f.show_in_inbox,
                    podcast_settings: FfiPodcastFeedSettings::from(f.podcast_settings),
                    tags: f.tags,
                }),
                skip_reason: None,
            }
        }
        MappedAntennaPodFeedOutcome::Skip { reason } => {
            FfiAntennaPodMappedFeedResult { feed: None, skip_reason: Some(reason) }
        }
    }
}

#[uniffi::export]
#[must_use]
pub fn antennapod_map_episode(raw: FfiAntennaPodRawEpisode) -> FfiAntennaPodMappedEpisodeResult {
    let core_raw = RawAntennaPodEpisode {
        title: raw.title,
        pub_date_ms: raw.pub_date_ms,
        read: raw.read,
        in_queue: raw.in_queue,
        is_shared_link: raw.is_shared_link,
        link: raw.link,
        description: raw.description,
        item_identifier: raw.item_identifier,
        image_url: raw.image_url,
        podcastindex_chapter_url: raw.podcastindex_chapter_url,
        podcastindex_transcript_url: raw.podcastindex_transcript_url,
        podcastindex_transcript_type: raw.podcastindex_transcript_type,
        media_download_url: raw.media_download_url,
        media_duration_ms: raw.media_duration_ms,
        media_position_ms: raw.media_position_ms,
        media_filesize: raw.media_filesize,
        media_mime_type: raw.media_mime_type,
        media_playback_completion_ms: raw.media_playback_completion_ms,
        media_last_played_ms: raw.media_last_played_ms,
        media_played_duration_ms: raw.media_played_duration_ms,
        chapters: raw.chapters.into_iter().map(PodcastChapter::from).collect(),
        fallback_author: raw.fallback_author,
        fallback_thumbnail_url: raw.fallback_thumbnail_url,
        import_now_ms: raw.import_now_ms,
    };
    match map_antennapod_episode(&core_raw) {
        MappedAntennaPodEpisodeOutcome::Import(boxed) => {
            let ep = *boxed;
            let chapters_count = u64::try_from(ep.podcast_meta.chapters.len()).unwrap_or(0);
            FfiAntennaPodMappedEpisodeResult {
                episode: Some(FfiAntennaPodMappedEpisode {
                    url: ep.url,
                    has_shared_url: ep.has_shared_url,
                    title: ep.title,
                    guid: ep.guid,
                    published_at_ms: ep.published_at_ms,
                    summary: ep.summary,
                    content_html: ep.content_html,
                    thumbnail_url: ep.thumbnail_url,
                    creators: ep.creators,
                    content_type: ep.content_type.as_str().to_owned(),
                    audio_url: ep.audio_url,
                    video_url: ep.video_url,
                    duration_secs: ep.duration_secs,
                    file_size: ep.file_size,
                    inbox_state: ep.inbox_state.as_str().to_owned(),
                    is_finished: ep.is_finished,
                    read_at_ms: ep.read_at_ms,
                    progress: ep.progress,
                    interaction_updated_at_ms: ep.interaction_updated_at_ms,
                    played_duration_ms: ep.played_duration_ms,
                    chapters_count,
                    metadata_json: ep.metadata_json,
                }),
                skip_reason: None,
            }
        }
        MappedAntennaPodEpisodeOutcome::Skip { reason } => {
            FfiAntennaPodMappedEpisodeResult { episode: None, skip_reason: Some(reason) }
        }
    }
}

#[uniffi::export]
#[must_use]
pub fn antennapod_merge_feed_settings(
    existing: FfiPodcastFeedSettings,
    imported: FfiPodcastFeedSettings,
) -> FfiAntennaPodMergedFeedSettings {
    let (merged, changed) = merge_antennapod_feed_settings(
        &PodcastFeedSettings::from(existing),
        &PodcastFeedSettings::from(imported),
    );
    FfiAntennaPodMergedFeedSettings { settings: FfiPodcastFeedSettings::from(merged), changed }
}

#[uniffi::export]
#[must_use]
pub fn antennapod_merge_queue_order(
    imported_ids: Vec<String>,
    existing_ids: Vec<String>,
) -> Vec<String> {
    merge_antennapod_queue_order(&imported_ids, &existing_ids)
}

#[uniffi::export]
#[must_use]
pub fn antennapod_count_queue_changes(imported_ids: Vec<String>, existing_ids: Vec<String>) -> u32 {
    u32::try_from(count_antennapod_queue_changes(&imported_ids, &existing_ids)).unwrap_or(u32::MAX)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_feed_parse_xml_dispatches_rss_arxiv_youtube_and_rejects_xxe() {
        let rss_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Test Pod</title>
            <link>https://pod.example.com/</link>
            <itunes:image href="https://pod.example.com/art.jpg"/>
            <item>
              <title>Ep 1</title>
              <link>https://pod.example.com/ep1</link>
              <enclosure url="https://pod.example.com/ep1.mp3" type="audio/mpeg" length="12345"/>
              <itunes:duration>01:02:03</itunes:duration>
            </item>
          </channel>
        </rss>"#;
        let batch = feed_parse_xml(
            rss_xml.to_owned(),
            "https://pod.example.com/feed.xml".to_owned(),
            "podcast".to_owned(),
        )
        .unwrap();
        assert_eq!(batch.title.as_deref(), Some("Test Pod"));
        assert_eq!(batch.site_url.as_deref(), Some("https://pod.example.com/"));
        assert_eq!(batch.feed_thumbnail_url.as_deref(), Some("https://pod.example.com/art.jpg"));
        assert_eq!(batch.items.len(), 1);
        assert_eq!(batch.items[0].duration_secs, Some(3_723));
        assert_eq!(batch.items[0].audio_url.as_deref(), Some("https://pod.example.com/ep1.mp3"));

        let xxe_xml = r#"<!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <rss version="2.0"><channel><title>&xxe;</title></channel></rss>"#;
        assert!(
            feed_parse_xml(
                xxe_xml.to_owned(),
                "https://example.com/rss.xml".to_owned(),
                "rss".to_owned(),
            )
            .is_err()
        );
    }

    #[test]
    fn test_podcast_and_opml_ffi_wrappers_handle_edge_cases() {
        assert_eq!(podcast_parse_podlove_timestamp_ms("31536000".to_owned()), Some(31_536_000_000));
        assert_eq!(podcast_parse_podlove_timestamp_ms("31536001".to_owned()), None);
        assert_eq!(podcast_parse_podlove_timestamp_ms("-5".to_owned()), None);

        let sanitized = podcast_sanitize_metadata_json(
            r#"{"podcastindex_transcript_url":"javascript:alert(1)","podcastindex_transcript_type":"text/vtt","keep":1}"#.to_owned(),
        )
        .unwrap();
        assert!(!sanitized.contains("podcastindex_transcript_url"));
        assert!(!sanitized.contains("podcastindex_transcript_type"));
        assert!(sanitized.contains(r#""keep":1"#));

        let exported = opml_export_xml(
            vec![
                FfiOpmlExportEntry {
                    feed_type: "podcast".to_owned(),
                    xml_url: "https://shows.example.com/feed.xml".to_owned(),
                    title: "My\u{0007} Pod".to_owned(),
                    html_url: Some("https://shows.example.com/".to_owned()),
                    show_in_inbox: true,
                },
                FfiOpmlExportEntry {
                    feed_type: "rss".to_owned(),
                    xml_url: "https://muted.example.com/feed.xml".to_owned(),
                    title: "Muted Blog".to_owned(),
                    html_url: None,
                    show_in_inbox: false,
                },
            ],
            "Roche Feeds Export".to_owned(),
        );
        assert!(!exported.contains('\u{0007}'));
        assert!(exported.contains(r#"rocheFeedType="podcast""#));
        assert!(exported.contains(r#"htmlUrl="https://shows.example.com/""#));
        assert!(exported.contains(r#"rocheShowInInbox="false""#));
        assert_eq!(exported.matches("rocheShowInInbox").count(), 1);
        let parsed = opml_parse_document(exported).unwrap();
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].feed_type, "podcast");
        assert_eq!(parsed[0].html_url.as_deref(), Some("https://shows.example.com/"));
        assert!(parsed[0].show_in_inbox);
        assert_eq!(parsed[1].feed_type, "rss");
        assert!(!parsed[1].show_in_inbox);
    }

    #[test]
    fn test_youtube_browse_overflow_and_invalid_inputs_never_panic() {
        assert_eq!(
            youtube_parse_relative_published_at_epoch_secs("2w ago".to_owned(), i64::MAX),
            None
        );
        assert_eq!(
            youtube_parse_relative_published_at_epoch_secs("2w ago".to_owned(), i64::MIN),
            None
        );
        assert!(
            youtube_parse_browse_html("<html></html>".to_owned(), i64::MAX, false, None).is_err()
        );
        assert!(youtube_build_browse_continuation_url("bad key!".to_owned()).is_err());
        assert!(youtube_build_browse_post_body("   ".to_owned(), None).is_err());

        let yt_feed =
            "https://www.youtube.com/feeds/videos.xml?channel_id=UCYO_jab_esuFRV4b17AJtAw"
                .to_owned();
        assert!(feed_is_placeholder_title(Some("youtube.com".to_owned()), yt_feed.clone()));
        assert!(!feed_is_placeholder_title(Some("3Blue1Brown".to_owned()), yt_feed));
    }

    #[test]
    fn test_feed_discover_metadata_and_show_notes_chapters_ffi() {
        let blog_html = r#"<html><head>
            <title>Systems Notes</title>
            <link rel="icon" type="image/svg+xml" href="/mark.svg">
            <link rel="apple-touch-icon" sizes="180x180" href="/apple-180.png">
            <link rel="alternate" type="application/rss+xml" href="/index.xml">
        </head><body></body></html>"#;
        let meta =
            feed_discover_metadata(blog_html.to_owned(), "https://systems.example.com".to_owned());
        assert_eq!(meta.page_title.as_deref(), Some("Systems Notes"));
        assert_eq!(
            meta.site_favicon_url.as_deref(),
            Some("https://systems.example.com/apple-180.png")
        );
        assert_eq!(
            meta.site_favicon_urls,
            vec![
                "https://systems.example.com/apple-180.png",
                "https://systems.example.com/mark.svg",
            ]
        );
        assert_eq!(
            feed_extract_html_favicon_urls(
                blog_html.to_owned(),
                "https://systems.example.com".to_owned(),
            ),
            vec![
                "https://systems.example.com/apple-180.png",
                "https://systems.example.com/mark.svg",
            ]
        );
        assert_eq!(
            meta.candidates.first().map(String::as_str),
            Some("https://systems.example.com/index.xml")
        );
        assert_eq!(meta.youtube_channel_avatar_url, None);

        let yt_html = r#"<html><head>
            <meta property="og:title" content="3Blue1Brown - YouTube">
            <meta property="og:image" content="https://yt3.googleusercontent.com/avatar=s900">
            <link rel="canonical" href="https://www.youtube.com/channel/UCYO_jab_esuFRV4b17AJtAw">
        </head><body></body></html>"#;
        let yt_meta = feed_discover_metadata(
            yt_html.to_owned(),
            "https://www.youtube.com/@3Blue1Brown".to_owned(),
        );
        assert_eq!(yt_meta.youtube_channel_id.as_deref(), Some("UCYO_jab_esuFRV4b17AJtAw"));
        assert_eq!(yt_meta.youtube_channel_title.as_deref(), Some("3Blue1Brown"));
        assert_eq!(
            yt_meta.youtube_channel_avatar_url.as_deref(),
            Some("https://yt3.googleusercontent.com/avatar=s900")
        );

        let chapters = podcast_parse_show_notes_chapters(
            "<p>00:00 Intro &amp; Welcome<br/>[05:30] Deep Dive</p><p>10:30 AM Call</p>".to_owned(),
        );
        assert_eq!(chapters.len(), 2);
        assert_eq!(chapters[0].title, "Intro & Welcome");
        assert_eq!(chapters[0].start_ms, 0);
        assert_eq!(chapters[1].title, "Deep Dive");
        assert_eq!(chapters[1].start_ms, 330_000);
    }

    #[test]
    fn test_antennapod_ffi_wrappers_roundtrip() {
        assert!(antennapod_validate_db_header(b"SQLite format 3\0".to_vec(), 4096).is_ok());
        assert!(antennapod_validate_db_header(b"not sqlite".to_vec(), 4096).is_err());

        let mapped_feed = antennapod_map_feed(FfiAntennaPodRawFeed {
            title: Some("Show".to_owned()),
            download_url: Some("https://pod.example.com/rss.xml".to_owned()),
            keep_updated: 1,
            new_episodes_action: 3,
            feed_skip_silence: Some(2),
            ..Default::default()
        });
        let feed = mapped_feed.feed.unwrap();
        assert_eq!(feed.podcast_settings.new_episodes_action, "queue_bottom");
        assert_eq!(feed.podcast_settings.skip_silence, Some(true));

        let mapped_ep = antennapod_map_episode(FfiAntennaPodRawEpisode {
            title: Some("Ep 1".to_owned()),
            read: 0,
            in_queue: false,
            media_download_url: Some("https://cdn.example.com/ep1.mp3".to_owned()),
            media_duration_ms: Some(1_000_000),
            media_position_ms: Some(500_000),
            import_now_ms: 1_700_000_000_000,
            ..Default::default()
        });
        let ep = mapped_ep.episode.unwrap();
        assert_eq!(ep.inbox_state, "unread");
        assert_eq!(ep.content_type, "audio");
        assert!((ep.progress - 0.5).abs() < 1e-9);

        let cleared_ep = antennapod_map_episode(FfiAntennaPodRawEpisode {
            title: Some("Ep 2".to_owned()),
            read: 0,
            in_queue: false,
            media_download_url: Some("https://cdn.example.com/ep2.mp3".to_owned()),
            media_duration_ms: Some(1_000_000),
            media_position_ms: Some(0),
            import_now_ms: 1_700_000_000_000,
            ..Default::default()
        });
        assert_eq!(cleared_ep.episode.unwrap().inbox_state, "dismissed");

        let merged = antennapod_merge_feed_settings(
            FfiPodcastFeedSettings {
                auto_download_episodes: false,
                custom_playback_speed: Some(1.5),
                skip_intro_secs: 0,
                skip_ending_secs: 0,
                skip_silence: None,
                new_episodes_action: "inbox".to_owned(),
                include_filter: String::new(),
                exclude_filter: String::new(),
                min_duration_secs: None,
            },
            feed.podcast_settings,
        );
        assert!(merged.changed);
        assert_eq!(merged.settings.custom_playback_speed, Some(1.5));
        assert_eq!(merged.settings.new_episodes_action, "queue_bottom");

        assert_eq!(
            antennapod_merge_queue_order(
                vec!["a".to_owned(), "b".to_owned()],
                vec!["b".to_owned(), "c".to_owned()],
            ),
            vec!["a", "b", "c"]
        );
        assert_eq!(
            antennapod_count_queue_changes(
                vec!["a".to_owned(), "b".to_owned()],
                vec!["b".to_owned(), "c".to_owned()],
            ),
            2
        );
        assert_eq!(
            antennapod_count_queue_changes(
                vec!["a".to_owned(), "b".to_owned()],
                vec!["a".to_owned(), "b".to_owned(), "c".to_owned()],
            ),
            0
        );
    }

    #[test]
    fn ffi_youtube_format_plain_description_html_sanitized_contract() {
        let formatted = youtube_format_plain_description_html(
            "First line\nSecond line https://example.com/a.\n\nThird line http://127.0.0.1/bad"
                .to_owned(),
        );
        assert_eq!(
            formatted,
            "<p>First line<br>Second line <a href=\"https://example.com/a\" rel=\"noopener noreferrer\">https://example.com/a</a>.</p><p>Third line http://127.0.0.1/bad</p>"
        );
        assert_eq!(
            youtube_format_plain_description_html(
                "<p>Safe <b>HTML</b></p><script>alert(1)</script>".to_owned()
            ),
            "<p>Safe <b>HTML</b></p>"
        );
        assert_eq!(
            youtube_format_plain_description_html(
                "Implement Option<P>\n\nUsage: cli <address> <header> https://example.com"
                    .to_owned()
            ),
            "<p>Implement Option&lt;P&gt;</p><p>Usage: cli &lt;address&gt; &lt;header&gt; <a href=\"https://example.com/\" rel=\"noopener noreferrer\">https://example.com</a></p>"
        );
        assert_eq!(youtube_format_plain_description_html("   ".to_owned()), "");
    }
}
