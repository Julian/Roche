#![allow(clippy::needless_pass_by_value)]

use std::str::FromStr as _;

use roche_core::{
    classify::{is_arxiv_url_str, is_youtube_feed_url_str},
    domain::{FeedType, NewEpisodesAction, PodcastFeedSettings},
    feeds::{
        ArxivParser, OpmlDocument, OpmlExportEntry, PodcastChapter, PodcastEpisodeMeta, RssParser,
        YouTubeBrowseItem, YouTubeBrowsePage, YouTubeParser,
        backfill_podcast_metadata_json_with_progress, build_youtube_browse_continuation_url,
        build_youtube_browse_post_body, clean_youtube_channel_title, decode_html_entities,
        export_opml_xml, extract_chapters_from_metadata_json_str,
        extract_feed_candidates_from_html, extract_innertube_api_key,
        extract_innertube_client_version, extract_youtube_html_channel_avatar,
        extract_youtube_html_channel_id, extract_youtube_html_channel_title,
        extract_youtube_video_duration_secs, extract_yt_initial_data_json,
        format_plain_description_to_html, is_valid_youtube_api_key,
        is_valid_youtube_client_version, is_valid_youtube_continuation_token,
        matches_podcast_episode_filter, merge_podcast_metadata_json_str,
        normalize_podcast_chapters, parse_duration_secs, parse_feed_date_iso,
        parse_iso8601_duration_secs, parse_podcast_filter_terms, parse_podcast_json_chapters,
        parse_podlove_timestamp_ms, parse_relative_published_at_epoch_secs,
        parse_youtube_browse_continuation_at_epoch, parse_youtube_browse_html_at_epoch,
        sanitize_entry_metadata_podcast_json_str, sanitize_mime_type,
    },
    media_urls::is_youtube_host,
};

const MAX_OPML_INPUT_BYTES: usize = 10 * 1024 * 1024;

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum FfiFeedError {
    #[error("{reason}")]
    InvalidInput { reason: String },
}

fn invalid_input(err: impl ToString) -> FfiFeedError {
    FfiFeedError::InvalidInput { reason: err.to_string() }
}

fn non_empty_opt(s: String) -> Option<String> {
    (!s.trim().is_empty()).then_some(s)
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

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiOpmlOutline {
    pub feed_type: String,
    pub xml_url: String,
    pub title: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiOpmlExportEntry {
    pub feed_type: String,
    pub xml_url: String,
    pub title: String,
    pub html_url: Option<String>,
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
// Date, duration, HTML entity helpers
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn feed_parse_date_iso(raw: String) -> Option<String> {
    parse_feed_date_iso(&raw)
}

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

fn parse_youtube_feed_ffi(xml: &str) -> Result<FfiParsedFeedBatch, FfiFeedError> {
    let yt = YouTubeParser::parse(xml).map_err(invalid_input)?;
    let items = yt
        .items
        .into_iter()
        .map(|video| {
            let is_youtube_plain_description =
                video.raw_content.is_none() && !video.description.is_empty();
            FfiParsedFeedItem {
                title: video.title,
                url: Some(video.watch_url.into()),
                guid: video.guid,
                authors: video.explicit_author.into_iter().collect(),
                published_at_epoch_secs: video.published_at.map(|dt| dt.timestamp()),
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
    Ok(FfiParsedFeedBatch {
        title: non_empty_opt(yt.channel_title),
        description: None,
        language: None,
        site_url: yt.site_url.map(String::from),
        feed_thumbnail_url: None,
        items,
    })
}

fn parse_arxiv_feed_ffi(xml: &str, feed_url: &str) -> Result<FfiParsedFeedBatch, FfiFeedError> {
    let arxiv = ArxivParser::parse_with_base_str(xml, Some(feed_url)).map_err(invalid_input)?;
    let items = arxiv
        .items
        .into_iter()
        .map(|paper| {
            let content_html = (!paper.summary.trim().is_empty()).then(|| paper.summary.clone());
            FfiParsedFeedItem {
                title: paper.title,
                url: paper.abstract_url.map(String::from),
                guid: paper.guid,
                authors: paper.authors,
                published_at_epoch_secs: paper.published_at.map(|dt| dt.timestamp()),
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
    Ok(FfiParsedFeedBatch {
        title: non_empty_opt(arxiv.title),
        description: None,
        language: None,
        site_url: arxiv.site_url.map(String::from),
        feed_thumbnail_url: None,
        items,
    })
}

fn parse_rss_feed_ffi(xml: &str, feed_url: &str) -> Result<FfiParsedFeedBatch, FfiFeedError> {
    let (feed, raw_items) =
        RssParser::parse_with_base_str(xml, Some(feed_url)).map_err(invalid_input)?;
    let items = raw_items
        .into_iter()
        .map(|item| {
            let is_short = item.link.as_ref().is_some_and(|u| {
                is_youtube_host(u.host_str())
                    && u.as_str().to_ascii_lowercase().contains("/shorts/")
            });
            FfiParsedFeedItem {
                title: item.title,
                url: item.link.map(String::from),
                guid: item.guid,
                authors: item.authors,
                published_at_epoch_secs: item.pub_date.map(|dt| dt.timestamp()),
                description: item.description,
                content_html: item.content_html,
                thumbnail_url: item.item_thumbnail_url,
                audio_url: item.audio_url.map(String::from),
                video_url: item.video_url.map(String::from),
                enclosure_mime_type: item.enclosure_mime_type,
                enclosure_file_size: item.enclosure_file_size,
                duration_secs: item.duration,
                chapters: item.chapters.into_iter().map(FfiPodcastChapter::from).collect(),
                podcastindex_chapter_url: item.podcastindex_chapter_url,
                podcastindex_transcript_url: item.podcastindex_transcript_url,
                podcastindex_transcript_type: item.podcastindex_transcript_type,
                is_short,
                is_youtube_plain_description: false,
            }
        })
        .collect();
    Ok(FfiParsedFeedBatch {
        title: non_empty_opt(feed.title),
        description: non_empty_opt(feed.description),
        language: non_empty_opt(feed.language),
        site_url: feed.site_url.map(String::from),
        feed_thumbnail_url: feed.feed_thumbnail_url,
        items,
    })
}

#[uniffi::export]
pub fn feed_parse_xml(
    xml: String,
    feed_url: String,
    feed_type: String,
) -> Result<FfiParsedFeedBatch, FfiFeedError> {
    let trimmed_type = feed_type.trim();
    if trimmed_type.eq_ignore_ascii_case("youtube") || is_youtube_feed_url_str(&feed_url) {
        return parse_youtube_feed_ffi(&xml);
    }
    if trimmed_type.eq_ignore_ascii_case("arxiv") || is_arxiv_url_str(&feed_url) {
        return parse_arxiv_feed_ffi(&xml, &feed_url);
    }
    parse_rss_feed_ffi(&xml, &feed_url)
}

// ---------------------------------------------------------------------------
// Podcast Metadata, Chapters, Filter & Feed Settings
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn podcast_sanitize_mime_type(raw: String) -> Option<String> {
    sanitize_mime_type(&raw)
}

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
pub fn podcast_extract_metadata_chapters(metadata_json: String) -> Vec<FfiPodcastChapter> {
    extract_chapters_from_metadata_json_str(&metadata_json)
        .into_iter()
        .map(FfiPodcastChapter::from)
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn podcast_sanitize_metadata_json(raw_json: String) -> Option<String> {
    sanitize_entry_metadata_podcast_json_str(&raw_json)
}

#[uniffi::export]
#[must_use]
pub fn podcast_merge_metadata_json(
    existing_json: Option<String>,
    patch: FfiPodcastEpisodeMetaPatch,
) -> String {
    let (meta, played_duration_ms) = patch.into_core_and_progress();
    merge_podcast_metadata_json_str(existing_json.as_deref(), &meta, played_duration_ms)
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
        })
        .collect();
    export_opml_xml(&core_entries, &head_title)
}

// ---------------------------------------------------------------------------
// YouTube Discovery & HTML Feed Discovery
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn youtube_clean_channel_title(raw: String) -> Option<String> {
    clean_youtube_channel_title(&raw)
}

#[uniffi::export]
#[must_use]
pub fn youtube_parse_iso8601_duration_secs(raw: String) -> Option<i64> {
    parse_iso8601_duration_secs(&raw)
}

#[uniffi::export]
#[must_use]
pub fn youtube_extract_video_duration_secs(raw_html: String) -> Option<i64> {
    extract_youtube_video_duration_secs(&raw_html)
}

#[uniffi::export]
#[must_use]
pub fn youtube_format_plain_description_html(raw_text: String) -> String {
    format_plain_description_to_html(&raw_text)
}

#[uniffi::export]
#[must_use]
pub fn youtube_extract_html_channel_id(raw_html: String, page_url: String) -> Option<String> {
    extract_youtube_html_channel_id(&raw_html, &page_url)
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
    parse_relative_published_at_epoch_secs(&raw, now_epoch_secs)
}

#[uniffi::export]
pub fn youtube_parse_browse_html(
    html: String,
    now_epoch_secs: i64,
    is_playlist: bool,
    default_author: Option<String>,
) -> Result<FfiYoutubeBrowsePage, FfiFeedError> {
    parse_youtube_browse_html_at_epoch(
        &html,
        now_epoch_secs,
        is_playlist,
        default_author.as_deref(),
    )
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
    parse_youtube_browse_continuation_at_epoch(
        &json_body,
        now_epoch_secs,
        is_playlist,
        default_author.as_deref(),
    )
    .map(FfiYoutubeBrowsePage::from)
    .map_err(invalid_input)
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
            vec![FfiOpmlExportEntry {
                feed_type: "podcast".to_owned(),
                xml_url: "https://shows.example.com/feed.xml".to_owned(),
                title: "My\u{0007} Pod".to_owned(),
                html_url: Some("https://shows.example.com/".to_owned()),
            }],
            "Roche Feeds Export".to_owned(),
        );
        assert!(!exported.contains('\u{0007}'));
        assert!(exported.contains(r#"rocheFeedType="podcast""#));
        assert!(exported.contains(r#"htmlUrl="https://shows.example.com/""#));
        let parsed = opml_parse_document(exported).unwrap();
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].feed_type, "podcast");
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
    }
}
