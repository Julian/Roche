#![allow(clippy::needless_pass_by_value)]

use roche_core::{
    UtcDateTime,
    domain::{FeedType, OpmlOutline, PodcastFeedSettings},
    feeds::{
        DiscoveredFeedMetadata, FeedDocumentSubscriptionTarget, MappedAntennaPodEpisodeOutcome,
        MappedAntennaPodFeed, MappedAntennaPodFeedOutcome, OpmlDocument, OpmlExportEntry,
        ParsedFeedBatch, PodcastChapter, PodcastEpisodeMeta, RawAntennaPodEpisode,
        RawAntennaPodFeed, YouTubeBrowsePage, antennapod_fallback_episode_guid,
        antennapod_feed_guid_sets_conflict, antennapod_has_conflicting_feed_guid,
        backfill_podcast_metadata_json_with_progress, build_youtube_browse_continuation_url,
        build_youtube_browse_post_body, clean_non_placeholder_title,
        count_antennapod_queue_changes, discover_feed_metadata, export_opml_xml,
        extract_feed_document_subscription_target, extract_html_favicon_urls,
        extract_overcast_itunes_id_from_html, extract_podcast_metadata_from_json_str,
        extract_youtube_html_channel_avatar, extract_youtube_video_duration_secs,
        format_plain_text_description_html, is_antennapod_fallback_feed_guid,
        is_placeholder_feed_title, is_url_placeholder_feed_title, is_valid_youtube_api_key,
        is_valid_youtube_client_version, is_valid_youtube_continuation_token,
        map_antennapod_episode, map_antennapod_feed, matches_podcast_episode_filter,
        merge_antennapod_feed_settings, merge_antennapod_feed_settings_with_protected,
        merge_antennapod_queue_order, parse_chapters_from_episode_notes, parse_duration_secs,
        parse_feed_xml, parse_podcast_json_chapters,
        parse_youtube_browse_continuation_with_options, parse_youtube_browse_html_with_options,
        resolve_subscribed_feed_title, sanitize_entry_metadata_podcast_json_str,
        validate_antennapod_db_header,
    },
};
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

// ---------------------------------------------------------------------------
// Duration helper
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn feed_parse_duration_secs(raw: String) -> Option<i64> {
    parse_duration_secs(&raw)
}

// ---------------------------------------------------------------------------
// XML Feed Parsing (RSS / Atom / RDF / Podcast / arXiv / YouTube Atom)
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn feed_parse_xml(
    xml: String,
    feed_url: String,
    feed_type: FeedType,
) -> Result<ParsedFeedBatch, FfiFeedError> {
    let parsed_url = Url::parse(feed_url.trim()).ok();
    parse_feed_xml(&xml, parsed_url.as_ref(), feed_type).map_err(invalid_input)
}

// ---------------------------------------------------------------------------
// Podcast Metadata, Chapters, Filter & Feed Settings
// ---------------------------------------------------------------------------

#[uniffi::export]
#[must_use]
pub fn podcast_parse_show_notes_chapters(raw_html_or_text: String) -> Vec<PodcastChapter> {
    parse_chapters_from_episode_notes(&raw_html_or_text)
}

#[uniffi::export]
#[must_use]
pub fn podcast_parse_json_chapters(raw_json: String) -> Vec<PodcastChapter> {
    parse_podcast_json_chapters(&raw_json)
}

#[uniffi::export]
#[must_use]
pub fn podcast_extract_metadata_chapters(metadata_json: String) -> Vec<PodcastChapter> {
    extract_podcast_metadata_from_json_str(&metadata_json).chapters
}

#[uniffi::export]
#[must_use]
pub fn podcast_sanitize_metadata_json(raw_json: String) -> Option<String> {
    sanitize_entry_metadata_podcast_json_str(&raw_json)
}

#[uniffi::export]
#[must_use]
pub fn podcast_backfill_metadata_json(
    existing_metadata_json: String,
    meta: PodcastEpisodeMeta,
    played_duration_ms: Option<i64>,
    replace_video_url: bool,
) -> Option<String> {
    let rotated = replace_video_url.then_some(meta.video_url.as_deref()).flatten();
    backfill_podcast_metadata_json_with_progress(
        &existing_metadata_json,
        &meta,
        played_duration_ms,
        rotated,
    )
}

#[uniffi::export]
#[must_use]
pub fn podcast_matches_episode_filter(
    settings: PodcastFeedSettings,
    title: String,
    duration_secs: Option<i64>,
) -> bool {
    matches_podcast_episode_filter(&settings, &title, duration_secs)
}

#[uniffi::export]
#[must_use]
pub fn podcast_sanitize_feed_settings(settings: PodcastFeedSettings) -> PodcastFeedSettings {
    settings.sanitize_for_sync()
}

// ---------------------------------------------------------------------------
// OPML Import & Export
// ---------------------------------------------------------------------------

#[uniffi::export]
pub fn opml_parse_document(opml_xml: String) -> Result<Vec<OpmlOutline>, FfiFeedError> {
    if opml_xml.len() > MAX_OPML_INPUT_BYTES {
        return Err(invalid_input("OPML file is too large"));
    }
    OpmlDocument::parse_strict(&opml_xml).map_err(invalid_input)
}

#[uniffi::export]
#[must_use]
pub fn opml_export_xml(entries: Vec<OpmlExportEntry>, head_title: String) -> String {
    export_opml_xml(&entries, &head_title)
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
pub fn youtube_extract_html_channel_avatar(raw_html: String, page_url: String) -> Option<String> {
    extract_youtube_html_channel_avatar(&raw_html, &page_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_extract_html_favicon_urls(html: String, page_url: String) -> Vec<String> {
    extract_html_favicon_urls(&html, &page_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_discover_metadata(raw_html: String, base_url: String) -> DiscoveredFeedMetadata {
    let Ok(parsed_url) = Url::parse(base_url.trim()) else {
        return DiscoveredFeedMetadata::default();
    };
    discover_feed_metadata(&raw_html, &parsed_url)
}

#[uniffi::export]
#[must_use]
pub fn feed_extract_document_subscription_target(
    content: String,
) -> Option<FeedDocumentSubscriptionTarget> {
    extract_feed_document_subscription_target(&content)
}

#[uniffi::export]
#[must_use]
pub fn feed_extract_overcast_itunes_id(raw_html: String, base_url: String) -> Option<String> {
    let parsed_url = Url::parse(base_url.trim()).ok()?;
    extract_overcast_itunes_id_from_html(&raw_html, &parsed_url)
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
pub fn youtube_parse_browse_html(
    html: String,
    now_epoch_secs: i64,
    is_playlist: bool,
    default_author: Option<String>,
) -> Result<YouTubeBrowsePage, FfiFeedError> {
    let now = UtcDateTime::from_unix_secs(now_epoch_secs).ok_or_else(|| {
        invalid_input("Invalid UTC epoch timestamp for YouTube browse HTML parse")
    })?;
    parse_youtube_browse_html_with_options(&html, now, is_playlist, default_author.as_deref())
        .map_err(invalid_input)
}

#[uniffi::export]
pub fn youtube_parse_browse_continuation(
    json_body: String,
    now_epoch_secs: i64,
    is_playlist: bool,
    default_author: Option<String>,
) -> Result<YouTubeBrowsePage, FfiFeedError> {
    let now = UtcDateTime::from_unix_secs(now_epoch_secs).ok_or_else(|| {
        invalid_input("Invalid UTC epoch timestamp for YouTube browse continuation parse")
    })?;
    parse_youtube_browse_continuation_with_options(
        &json_body,
        now,
        is_playlist,
        default_author.as_deref(),
    )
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

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiAntennaPodMappedFeedResult {
    pub feed: Option<MappedAntennaPodFeed>,
    pub skip_reason: Option<String>,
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
    pub inbox_state: String,
    pub is_finished: bool,
    pub read_at_ms: Option<i64>,
    pub progress: f64,
    pub interaction_updated_at_ms: Option<i64>,
    pub played_duration_ms: Option<i64>,
    pub podcast_meta: PodcastEpisodeMeta,
    pub metadata_json: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiAntennaPodMappedEpisodeResult {
    pub episode: Option<FfiAntennaPodMappedEpisode>,
    pub skip_reason: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiAntennaPodMergedFeedSettings {
    pub settings: PodcastFeedSettings,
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
pub fn antennapod_map_feed(raw: RawAntennaPodFeed) -> FfiAntennaPodMappedFeedResult {
    match map_antennapod_feed(&raw) {
        MappedAntennaPodFeedOutcome::Import(boxed) => {
            FfiAntennaPodMappedFeedResult { feed: Some(*boxed), skip_reason: None }
        }
        MappedAntennaPodFeedOutcome::Skip { reason } => {
            FfiAntennaPodMappedFeedResult { feed: None, skip_reason: Some(reason) }
        }
    }
}

#[uniffi::export]
#[must_use]
pub fn antennapod_map_episode(raw: RawAntennaPodEpisode) -> FfiAntennaPodMappedEpisodeResult {
    match map_antennapod_episode(&raw) {
        MappedAntennaPodEpisodeOutcome::Import(boxed) => {
            let ep = *boxed;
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
                    inbox_state: ep.inbox_state.as_str().to_owned(),
                    is_finished: ep.is_finished,
                    read_at_ms: ep.read_at_ms,
                    progress: ep.progress,
                    interaction_updated_at_ms: ep.interaction_updated_at_ms,
                    played_duration_ms: ep.played_duration_ms,
                    podcast_meta: ep.podcast_meta,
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
    existing: PodcastFeedSettings,
    imported: PodcastFeedSettings,
) -> FfiAntennaPodMergedFeedSettings {
    let (settings, changed) = merge_antennapod_feed_settings(&existing, &imported);
    FfiAntennaPodMergedFeedSettings { settings, changed }
}

#[uniffi::export]
#[must_use]
pub fn antennapod_merge_feed_settings_with_protected(
    existing: PodcastFeedSettings,
    imported: PodcastFeedSettings,
    protected_fields: Vec<String>,
    is_active: bool,
) -> FfiAntennaPodMergedFeedSettings {
    let (settings, changed) = merge_antennapod_feed_settings_with_protected(
        &existing,
        &imported,
        &protected_fields,
        is_active,
    );
    FfiAntennaPodMergedFeedSettings { settings, changed }
}

#[uniffi::export]
#[must_use]
pub fn antennapod_fallback_guid(
    url: String,
    title: String,
    published_at_ms: Option<i64>,
    occurrence: u32,
) -> String {
    antennapod_fallback_episode_guid(&url, &title, published_at_ms, occurrence as usize)
}

#[uniffi::export]
#[must_use]
pub fn antennapod_entry_has_conflicting_feed_guid(
    existing_guids: Vec<String>,
    roche_feed_id: String,
    real_feed_guid: Option<String>,
    fallback_feed_guid: Option<String>,
) -> bool {
    antennapod_has_conflicting_feed_guid(
        &existing_guids,
        &roche_feed_id,
        real_feed_guid.as_deref(),
        fallback_feed_guid.as_deref(),
    )
}

#[uniffi::export]
#[must_use]
pub fn antennapod_feed_guid_sets_conflict_ffi(
    existing_guids: Vec<String>,
    incoming_guids: Vec<String>,
) -> bool {
    antennapod_feed_guid_sets_conflict(&existing_guids, &incoming_guids)
}

#[uniffi::export]
#[must_use]
pub fn antennapod_is_fallback_guid(feed_guid_val: String) -> bool {
    is_antennapod_fallback_feed_guid(&feed_guid_val)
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
    use roche_core::domain::{NewEpisodesAction, VolumeBoost};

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
            FeedType::Podcast,
        )
        .unwrap();
        assert_eq!(batch.title.as_deref(), Some("Test Pod"));
        assert_eq!(batch.site_url.as_ref().map(Url::as_str), Some("https://pod.example.com/"));
        assert_eq!(batch.feed_thumbnail_url.as_deref(), Some("https://pod.example.com/art.jpg"));
        assert_eq!(batch.items.len(), 1);
        assert_eq!(batch.items[0].duration_secs, Some(3_723));
        assert_eq!(
            batch.items[0].audio_url.as_ref().map(Url::as_str),
            Some("https://pod.example.com/ep1.mp3")
        );

        let xxe_xml = r#"<!DOCTYPE rss [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <rss version="2.0"><channel><title>&xxe;</title></channel></rss>"#;
        assert!(
            feed_parse_xml(
                xxe_xml.to_owned(),
                "https://example.com/rss.xml".to_owned(),
                FeedType::Rss,
            )
            .is_err()
        );
    }

    #[test]
    fn test_podcast_and_opml_ffi_wrappers_handle_edge_cases() {
        let sanitized = podcast_sanitize_metadata_json(
            r#"{"podcastindex_transcript_url":"javascript:alert(1)","podcastindex_transcript_type":"text/vtt","keep":1}"#.to_owned(),
        )
        .unwrap();
        assert!(!sanitized.contains("podcastindex_transcript_url"));
        assert!(!sanitized.contains("podcastindex_transcript_type"));
        assert!(sanitized.contains(r#""keep":1"#));

        let exported = opml_export_xml(
            vec![
                OpmlExportEntry {
                    feed_type: FeedType::Podcast,
                    xml_url: "https://shows.example.com/feed.xml".to_owned(),
                    title: "My\u{0007} Pod".to_owned(),
                    html_url: Some("https://shows.example.com/".to_owned()),
                    show_in_inbox: true,
                },
                OpmlExportEntry {
                    feed_type: FeedType::Rss,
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
        assert_eq!(parsed[0].feed_type, FeedType::Podcast);
        assert_eq!(parsed[0].html_url.as_deref(), Some("https://shows.example.com/"));
        assert!(parsed[0].show_in_inbox);
        assert_eq!(parsed[1].feed_type, FeedType::Rss);
        assert!(!parsed[1].show_in_inbox);
    }

    #[test]
    fn test_youtube_browse_overflow_and_invalid_inputs_never_panic() {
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

        // >4 KB YouTube continuation token + hex-escaped mobile HTML round-trip across FFI
        let big_token = "4qmFsg".to_owned() + &"a".repeat(5_000);
        assert!(youtube_is_valid_continuation_token(big_token.clone()));
        assert!(youtube_build_browse_post_body(big_token, None).is_ok());
        let mobile_html = concat!(
            "<html><body><script>var ytInitialData = '\\x7b\\x22contents\\x22:\\x7b",
            "\\x22singleColumnBrowseResultsRenderer\\x22:\\x7b\\x22tabs\\x22:[\\x7b\\x22tabRenderer\\x22:",
            "\\x7b\\x22selected\\x22:true,\\x22content\\x22:\\x7b\\x22richGridRenderer\\x22:",
            "\\x7b\\x22contents\\x22:[\\x7b\\x22videoWithContextRenderer\\x22:\\x7b",
            "\\x22videoId\\x22:\\x22aircAruvnKk\\x22,\\x22headline\\x22:\\x7b\\x22simpleText\\x22:\\x22Talk\\x22\\x7d",
            "\\x7d\\x7d]\\x7d\\x7d\\x7d\\x7d]\\x7d\\x7d\\x7d';</script></body></html>"
        );
        let parsed =
            youtube_parse_browse_html(mobile_html.to_owned(), 1_750_000_000, false, None).unwrap();
        assert_eq!(parsed.items.len(), 1);
        assert_eq!(parsed.items[0].video_id, "aircAruvnKk");
        assert_eq!(parsed.items[0].title, "Talk");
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
            meta.candidates.first().map(Url::as_str),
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

        let mapped_feed = antennapod_map_feed(RawAntennaPodFeed {
            title: Some("Show".to_owned()),
            download_url: Some("https://pod.example.com/rss.xml".to_owned()),
            keep_updated: 1,
            new_episodes_action: 3,
            feed_skip_silence: Some(2),
            feed_volume_adaption: Some(3),
            ..Default::default()
        });
        let feed = mapped_feed.feed.unwrap();
        assert_eq!(feed.podcast_settings.new_episodes_action, NewEpisodesAction::QueueBottom);
        assert_eq!(feed.podcast_settings.skip_silence, Some(true));
        assert_eq!(feed.podcast_settings.volume_boost, Some(VolumeBoost::LightBoost));

        let mapped_ep = antennapod_map_episode(RawAntennaPodEpisode {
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

        let cleared_ep = antennapod_map_episode(RawAntennaPodEpisode {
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
            PodcastFeedSettings {
                auto_download_episodes: false,
                custom_playback_speed: Some(1.5),
                skip_intro_secs: 0,
                skip_ending_secs: 0,
                skip_silence: None,
                volume_boost: None,
                new_episodes_action: NewEpisodesAction::Inbox,
                include_filter: String::new(),
                exclude_filter: String::new(),
                min_duration_secs: None,
            },
            feed.podcast_settings,
        );
        assert!(merged.changed);
        assert_eq!(merged.settings.custom_playback_speed, Some(1.5));
        assert_eq!(merged.settings.volume_boost, Some(VolumeBoost::LightBoost));
        assert_eq!(merged.settings.new_episodes_action, NewEpisodesAction::QueueBottom);

        assert_eq!(
            antennapod_merge_queue_order(
                vec!["a".to_owned(), "b".to_owned()],
                vec!["b".to_owned(), "c".to_owned()],
            ),
            vec!["b", "c", "a"]
        );
        assert_eq!(
            antennapod_count_queue_changes(
                vec!["a".to_owned(), "b".to_owned()],
                vec!["b".to_owned(), "c".to_owned()],
            ),
            1
        );
        assert_eq!(
            antennapod_count_queue_changes(
                vec!["a".to_owned(), "b".to_owned()],
                vec!["a".to_owned(), "b".to_owned(), "c".to_owned()],
            ),
            0
        );
        assert_eq!(
            antennapod_count_queue_changes(
                vec!["b".to_owned(), "a".to_owned()],
                vec!["a".to_owned(), "b".to_owned(), "c".to_owned()],
            ),
            0
        );

        let fb = antennapod_fallback_guid(
            "https://show.example.com/".to_owned(),
            "Bonus".to_owned(),
            Some(1_700_000_000_000),
            0,
        );
        assert!(fb.starts_with("ap-fallback:"));
        assert!(!antennapod_entry_has_conflicting_feed_guid(
            vec!["feed-1:rss-guid".to_owned()],
            "feed-1".to_owned(),
            None,
            Some(format!("feed-1:{fb}")),
        ));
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

    #[test]
    fn test_antennapod_mapped_podcast_meta_backfills_directly_without_reparse() {
        let mapped_ep = antennapod_map_episode(RawAntennaPodEpisode {
            title: Some("Ep 1".to_owned()),
            read: 0,
            in_queue: false,
            media_download_url: Some("https://cdn.example.com/ep1.mp3".to_owned()),
            media_mime_type: Some("audio/mpeg".to_owned()),
            media_filesize: Some(98_765),
            media_duration_ms: Some(1_000_000),
            media_position_ms: Some(500_000),
            chapters: vec![PodcastChapter {
                title: "Intro".to_owned(),
                start_ms: 0,
                link: None,
                image_url: None,
            }],
            import_now_ms: 1_700_000_000_000,
            ..Default::default()
        });
        let ep = mapped_ep.episode.unwrap();
        assert_eq!(ep.podcast_meta.chapters.len(), 1);
        assert_eq!(ep.podcast_meta.enclosure_mime_type.as_deref(), Some("audio/mpeg"));
        assert_eq!(ep.podcast_meta.enclosure_file_size, Some(98_765));

        let backfilled = podcast_backfill_metadata_json(
            r#"{"keep":true}"#.to_owned(),
            ep.podcast_meta,
            ep.played_duration_ms,
            false,
        )
        .unwrap();
        assert!(backfilled.contains(r#""keep":true"#));
        assert!(backfilled.contains(r#""enclosure_file_size":98765"#));
        assert!(backfilled.contains(r#""played_duration_ms":500000"#));
        assert_eq!(podcast_extract_metadata_chapters(backfilled).len(), 1);
    }

    #[test]
    fn ffi_podcast_auto_detection_and_share_placeholder_title_hygiene() {
        let pod_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>VSI Podcast</title>
            <link>https://oxfordacademic.blubrry.net/</link>
            <itunes:category text="Education"/>
            <itunes:explicit>false</itunes:explicit>
            <itunes:image href="https://oxfordacademic.blubrry.net/cover.jpg"/>
            <item>
              <title>Ep 1</title>
              <link>https://oxfordacademic.blubrry.net/ep1</link>
              <enclosure url="https://media.blubrry.com/vsi/ep1.mp3" type="audio/mpeg" length="10000"/>
              <itunes:duration>10:00</itunes:duration>
            </item>
          </channel>
        </rss>"#;
        let batch = feed_parse_xml(
            pod_xml.to_owned(),
            "https://oxfordacademic.blubrry.net/feed/podcast/".to_owned(),
            FeedType::Rss,
        )
        .unwrap();
        assert_eq!(batch.resolved_feed_type, FeedType::Podcast);
        assert_eq!(
            batch.feed_thumbnail_url.as_deref(),
            Some("https://oxfordacademic.blubrry.net/cover.jpg")
        );

        let feed_url = "https://oxfordacademic.blubrry.net/feed/podcast/".to_owned();
        assert!(feed_is_placeholder_title(Some("Share link".to_owned()), feed_url.clone()));
        assert!(feed_is_url_placeholder_title(Some("Share link".to_owned()), feed_url.clone()));
        assert_eq!(
            feed_clean_non_placeholder_title(
                Some("Share link".to_owned()),
                feed_url.clone(),
                feed_url.clone(),
            ),
            None
        );
        assert_eq!(
            feed_resolve_subscribed_title(
                "oxfordacademic.blubrry.net".to_owned(),
                feed_url,
                Some("Share link".to_owned()),
                "VSI Podcast".to_owned(),
            ),
            "VSI Podcast"
        );
    }

    #[test]
    fn ffi_json_feed_new_feed_url_json_chapters_and_opml_podcast_inference() {
        // 1. JSON Feed 1.1 parsed seamlessly through feed_parse_xml
        let json_feed = r#"{
            "version": "https://jsonfeed.org/version/1.1",
            "title": "JSON Podcast",
            "home_page_url": "https://jpod.example.org/",
            "items": [
                {
                    "id": "ep-1",
                    "url": "https://jpod.example.org/ep1",
                    "title": "Ep 1",
                    "content_html": "<p>Notes</p><script>bad()</script>",
                    "attachments": [
                        {"url": "https://cdn.jpod.example.org/ep1.mp3", "mime_type": "audio/mpeg", "size_in_bytes": 12000000, "duration_in_seconds": 600}
                    ]
                }
            ]
        }"#;
        let json_batch = feed_parse_xml(
            json_feed.to_owned(),
            "https://jpod.example.org/feed.json".to_owned(),
            FeedType::Rss,
        )
        .unwrap();
        assert_eq!(json_batch.resolved_feed_type, FeedType::Podcast);
        assert_eq!(json_batch.title.as_deref(), Some("JSON Podcast"));
        assert_eq!(json_batch.items.len(), 1);
        assert_eq!(json_batch.items[0].content_html.as_deref(), Some("<p>Notes</p>"));
        assert_eq!(json_batch.items[0].duration_secs, Some(600));

        // 2. <itunes:new-feed-url> surfaced on ParsedFeedBatch
        let moved_xml = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>Moved Pod</title>
            <itunes:new-feed-url>https://new.example.org/feed.xml</itunes:new-feed-url>
          </channel>
        </rss>"#;
        let moved_batch = feed_parse_xml(
            moved_xml.to_owned(),
            "https://old.example.org/feed.xml".to_owned(),
            FeedType::Podcast,
        )
        .unwrap();
        assert_eq!(moved_batch.new_feed_url.as_deref(), Some("https://new.example.org/feed.xml"));

        // 3. Podcasting 2.0 JSON chapters via FFI
        let chapters = podcast_parse_json_chapters(
            r#"{"version":"1.2.0","chapters":[
                {"startTime": 30, "title": "Topic", "url": "https://example.org/t"},
                {"startTime": 0, "title": "Intro", "img": "http://127.0.0.1/ssrf.jpg"},
                {"startTime": 15, "title": "Ad", "toc": false}
            ]}"#
            .to_owned(),
        );
        assert_eq!(chapters.len(), 2);
        assert_eq!(chapters[0].title, "Intro");
        assert_eq!(chapters[0].start_ms, 0);
        assert_eq!(chapters[0].image_url, None);
        assert_eq!(chapters[1].title, "Topic");
        assert_eq!(chapters[1].start_ms, 30_000);
        assert_eq!(chapters[1].link.as_deref(), Some("https://example.org/t"));

        // 4. OPML podcast host inference & explicit_feed_type across FFI
        let opml = r#"<opml version="2.0"><body>
            <outline type="rss" text="Megaphone" xmlUrl="https://feeds.megaphone.fm/demo" />
            <outline type="rss" rocheFeedType="rss" text="Explicit RSS" xmlUrl="https://feeds.megaphone.fm/rss-only" />
        </body></opml>"#;
        let outlines = opml_parse_document(opml.to_owned()).unwrap();
        assert_eq!(outlines.len(), 2);
        assert_eq!(outlines[0].feed_type, FeedType::Podcast);
        assert!(!outlines[0].explicit_feed_type);
        assert_eq!(outlines[1].feed_type, FeedType::Rss);
        assert!(outlines[1].explicit_feed_type);

        // 5. Strict OPML validation rejects plain text, RSS XML, and truncated OPML
        assert!(opml_parse_document("not opml at all".to_owned()).is_err());
        assert!(opml_parse_document("<rss version=\"2.0\"><channel/></rss>".to_owned()).is_err());
        assert!(
            opml_parse_document("<opml version=\"2.0\"><body><outline text=\"Unclosed".to_owned())
                .is_err()
        );

        // 6. Overcast HTML5 iTunes ID extraction across FFI
        let overcast_html = r#"<html><head><script>if (a < b) { x = "/itunes111"; }</script></head>
            <body><!-- <a href="/itunes222">c</a> --><a data-href="/itunes999" href="/about">x</a>
            <a title="1 > 0" href="/itunes123456">Show</a></body></html>"#;
        assert_eq!(
            feed_extract_overcast_itunes_id(
                overcast_html.to_owned(),
                "https://overcast.fm/+AbCdEf".to_owned()
            ),
            Some("123456".to_owned())
        );
    }

    #[test]
    fn ffi_extract_document_subscription_target() {
        let downloaded_vsi = r#"<?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom"
             xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
          <channel>
            <title>The Very Short Introductions Podcast</title>
            <atom:link rel="self" type="application/rss+xml"
                       href="https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"/>
            <link>https://oxfordacademic.blubrry.net/subscribe-to-the-vsi-podcast/</link>
            <itunes:category text="Education"/>
            <itunes:explicit>false</itunes:explicit>
          </channel>
        </rss>"#;
        assert_eq!(
            feed_extract_document_subscription_target(downloaded_vsi.to_owned()),
            Some(FeedDocumentSubscriptionTarget {
                url:
                    "https://oxfordacademic.blubrry.net/feed/the-very-short-introductions-podcast/"
                        .to_owned(),
                is_direct_feed_url: true,
                title: Some("The Very Short Introductions Podcast".to_owned()),
                feed_type: FeedType::Podcast,
            })
        );
        assert_eq!(
            feed_extract_document_subscription_target(
                "<html><body>Not a feed</body></html>".to_owned()
            ),
            None
        );
    }
}
