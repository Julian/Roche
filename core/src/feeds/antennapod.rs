use std::collections::HashSet;

use anyhow::Result;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use url::Url;

use super::podcast::{
    PodcastChapter, PodcastEpisodeMeta, merge_podcast_metadata_json_with_progress,
    normalize_podcast_chapters, sanitize_mime_opt,
};
use crate::{
    domain::{
        ContentType, InboxState, NewEpisodesAction, PODCAST_FILTER_MAX_CHARS,
        PODCAST_MIN_DURATION_SECS_MAX, PODCAST_PLAYBACK_SPEED_MAX, PODCAST_PLAYBACK_SPEED_MIN,
        PODCAST_SKIP_SECS_MAX, PodcastFeedSettings, VolumeBoost, round_playback_speed,
    },
    html::{HtmlSanitizer, MAX_SUMMARY_CHARS},
    identity::{MAX_FEED_GUID_LEN, canonicalize_sync_url},
    media_urls::{is_direct_video_url, resolve_and_validate_thumbnail_url},
    url_guard::parse_public_url,
};

/// Prefix for deterministic synthetic `feed_guid` values minted for GUID-less `AntennaPod`
/// episodes that share a URL and would otherwise require a non-idempotent random UUID.
pub const ANTENNAPOD_FALLBACK_GUID_PREFIX: &str = "ap-fallback:";

/// Standard 16-byte SQLite 3 database header magic bytes.
pub const ANTENNAPOD_SQLITE_MAGIC: &[u8; 16] = b"SQLite format 3\0";
/// Minimum valid SQLite 3 header size (100 bytes).
pub const MIN_ANTENNAPOD_DB_BYTES: u64 = 100;
/// Maximum accepted `AntennaPod` `.db` backup file size (512 MiB).
pub const MAX_ANTENNAPOD_DB_BYTES: u64 = 512 * 1024 * 1024;
/// Maximum character length read from URL columns in an `AntennaPod` SQLite backup.
pub const MAX_ANTENNAPOD_URL_CHARS: usize = 4_096;
/// Maximum character length read from titles, authors, tags, filters, and GUID columns.
pub const MAX_ANTENNAPOD_SHORT_TEXT_CHARS: usize = 4_096;
/// Maximum character length read from compact metadata columns (language, MIME type, credentials).
pub const MAX_ANTENNAPOD_TINY_TEXT_CHARS: usize = 256;
/// Maximum character length read from `Feeds.description`.
pub const MAX_ANTENNAPOD_FEED_DESC_CHARS: usize = 65_536;
/// Maximum character length read from `FeedItems.description` (episode show notes HTML).
pub const MAX_ANTENNAPOD_ITEM_DESC_CHARS: usize = 262_144;
/// Maximum character length accepted for a single `sqlite_master.sql` DDL statement.
pub const MAX_ANTENNAPOD_SCHEMA_SQL_CHARS: usize = 65_536;
/// Maximum cumulative decoded text bytes read across all tables of an `AntennaPod` backup.
pub const MAX_ANTENNAPOD_TOTAL_TEXT_BYTES: usize = 128 * 1024 * 1024;
/// Maximum number of feeds read from a single `AntennaPod` backup.
pub const MAX_ANTENNAPOD_FEEDS: usize = 5_000;
/// Maximum number of episode rows read from a single `AntennaPod` backup.
pub const MAX_ANTENNAPOD_ITEMS: usize = 250_000;
/// Maximum number of Up Next queue items restored from a single `AntennaPod` backup.
pub const MAX_ANTENNAPOD_QUEUE_ITEMS: usize = 2_000;
/// Maximum total number of `SimpleChapters` rows read from a single `AntennaPod` backup.
pub const MAX_ANTENNAPOD_CHAPTERS: usize = 500_000;
/// Maximum number of chapters retained per episode (aligned with `MAX_PODCAST_CHAPTERS`).
pub const MAX_ANTENNAPOD_CHAPTERS_PER_ITEM: usize = super::podcast::MAX_PODCAST_CHAPTERS;
/// Maximum number of human-readable warning strings retained in [`AntennaPodImportReport`].
const MAX_ANTENNAPOD_WARNINGS: usize = 50;
/// Upper progress cap for unplayed (`read != 1`) episodes so Roche does not auto-finish them.
const MAX_ANTENNAPOD_PROGRESS_UNPLAYED: f64 = 0.97;
/// Upper bound for valid epoch-millisecond timestamps (`9999-12-31T23:59:59.999Z`).
const MAX_VALID_EPOCH_MS: i64 = 253_402_300_799_999;

const ANTENNAPOD_STATE_NOT_SUBSCRIBED: i64 = 1;
const ANTENNAPOD_STATE_ARCHIVED: i64 = 2;
const ANTENNAPOD_NEW_EPISODES_NOTHING: i64 = 2;
const ANTENNAPOD_NEW_EPISODES_ADD_TO_QUEUE: i64 = 3;
const ANTENNAPOD_SKIP_SILENCE_OFF: i64 = 0;
const ANTENNAPOD_SKIP_SILENCE_AGGRESSIVE: i64 = 2;
const ANTENNAPOD_VOLUME_LIGHT_REDUCTION: i64 = 1;
const ANTENNAPOD_VOLUME_HEAVY_REDUCTION: i64 = 2;
const ANTENNAPOD_VOLUME_LIGHT_BOOST: i64 = 3;
const ANTENNAPOD_VOLUME_MEDIUM_BOOST: i64 = 4;
const ANTENNAPOD_VOLUME_HEAVY_BOOST: i64 = 5;
const ANTENNAPOD_READ_NEW: i64 = -1;
const ANTENNAPOD_READ_PLAYED: i64 = 1;

/// Summary returned by both dry-run preview and committed `AntennaPod` `.db` imports.
#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
pub struct AntennaPodImportReport {
    pub dry_run: bool,
    pub feeds_created: usize,
    pub feeds_matched: usize,
    pub feeds_updated: usize,
    pub feeds_skipped: usize,
    pub episodes_created: usize,
    pub episodes_updated: usize,
    pub episodes_skipped: usize,
    pub finished_logged: usize,
    pub favorites_added: usize,
    pub chapters_imported: usize,
    pub queue_items_restored: usize,
    pub warning_count: usize,
    pub warnings: Vec<String>,
}

impl AntennaPodImportReport {
    /// Increments `warning_count` and records `msg` while `warnings.len() < MAX_ANTENNAPOD_WARNINGS`.
    pub fn push_warning(&mut self, msg: impl Into<String>) {
        self.warning_count = self.warning_count.saturating_add(1);
        if self.warnings.len() < MAX_ANTENNAPOD_WARNINGS {
            self.warnings.push(msg.into());
        }
    }
}

/// Validates the SQLite 3 file header and byte length of an `AntennaPod` backup before opening it.
pub fn validate_antennapod_db_header(header: &[u8], total_bytes: u64) -> Result<()> {
    if total_bytes == 0 {
        anyhow::bail!("AntennaPod backup file is empty");
    }
    if total_bytes > MAX_ANTENNAPOD_DB_BYTES {
        anyhow::bail!(
            "AntennaPod backup exceeds maximum allowed size of {} MiB",
            MAX_ANTENNAPOD_DB_BYTES / (1024 * 1024)
        );
    }
    if header.starts_with(b"PK\x03\x04") || header.starts_with(b"PK\x05\x06") {
        anyhow::bail!(
            "This looks like a ZIP archive, not an AntennaPod SQLite database. \
             Extract the .db file or export via AntennaPod Settings → Import/Export → Database Export."
        );
    }
    let text_prefix = String::from_utf8_lossy(header);
    let trimmed_lower =
        text_prefix.trim_start_matches('\u{feff}').trim_start().to_ascii_lowercase();
    if trimmed_lower.starts_with("<?xml") || trimmed_lower.starts_with("<opml") {
        anyhow::bail!(
            "This looks like an OPML/XML file. Use OPML Import for feed lists, \
             or export a full backup via AntennaPod Settings → Import/Export → Database Export."
        );
    }
    if header.len() < ANTENNAPOD_SQLITE_MAGIC.len()
        || &header[..ANTENNAPOD_SQLITE_MAGIC.len()] != ANTENNAPOD_SQLITE_MAGIC
    {
        anyhow::bail!(
            "File is not a valid SQLite 3 database. \
             Export a backup via AntennaPod Settings → Import/Export → Database Export."
        );
    }
    if total_bytes < MIN_ANTENNAPOD_DB_BYTES {
        anyhow::bail!("SQLite database file is truncated");
    }
    Ok(())
}

const fn is_sqlite_whitespace(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | 0x0B | 0x0C | b'\r')
}

fn skip_sqlite_ws_and_comments(bytes: &[u8], mut pos: usize) -> Option<usize> {
    loop {
        while pos < bytes.len() && is_sqlite_whitespace(bytes[pos]) {
            pos += 1;
        }
        if bytes.get(pos..pos + 2) == Some(b"--") {
            pos += 2;
            while pos < bytes.len() && bytes[pos] != b'\n' {
                pos += 1;
            }
            continue;
        }
        if bytes.get(pos..pos + 2) == Some(b"/*") {
            pos += 2;
            let mut closed = false;
            while pos + 1 < bytes.len() {
                if bytes[pos] == b'*' && bytes[pos + 1] == b'/' {
                    pos += 2;
                    closed = true;
                    break;
                }
                pos += 1;
            }
            if !closed {
                return None;
            }
            continue;
        }
        return Some(pos);
    }
}

/// Returns `true` when `sql` from `sqlite_master` declares an ordinary `CREATE TABLE`
/// (rejecting `CREATE VIRTUAL TABLE`, views, triggers, and malformed/unterminated DDL).
#[must_use]
pub fn is_plain_sqlite_table_ddl(sql: &str) -> bool {
    let bytes = sql.as_bytes();
    let Some(pos) = skip_sqlite_ws_and_comments(bytes, 0) else {
        return false;
    };
    let Some(after_create) =
        bytes.get(pos..pos + 6).filter(|tok| tok.eq_ignore_ascii_case(b"create")).map(|_| pos + 6)
    else {
        return false;
    };
    let Some(ws_after_create) = skip_sqlite_ws_and_comments(bytes, after_create) else {
        return false;
    };
    if ws_after_create == after_create {
        return false;
    }
    let Some(after_table) = bytes
        .get(ws_after_create..ws_after_create + 5)
        .filter(|tok| tok.eq_ignore_ascii_case(b"table"))
        .map(|_| ws_after_create + 5)
    else {
        return false;
    };
    bytes.get(after_table).is_some_and(|&b| !(b.is_ascii_alphanumeric() || b == b'_'))
}

/// Raw row extracted from `AntennaPod`'s `Feeds` table.
#[derive(Debug, Default, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RawAntennaPodFeed {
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
    pub feed_volume_adaption: Option<i64>,
    pub tags: Option<String>,
    pub state: i64,
    pub has_user_touched_episodes: bool,
}

/// Sanitized, Roche-ready podcast feed derived from an `AntennaPod` `Feeds` row.
#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MappedAntennaPodFeed {
    pub feed_url: String,
    pub site_url: Option<String>,
    pub title: String,
    pub description: Option<String>,
    pub language: Option<String>,
    pub author: Option<String>,
    pub thumbnail_url: Option<String>,
    pub is_active: bool,
    pub show_in_inbox: bool,
    pub podcast_settings: PodcastFeedSettings,
    pub tags: Vec<String>,
}

/// Outcome of mapping a single `AntennaPod` `Feeds` row.
#[derive(Debug, Clone, PartialEq)]
pub enum MappedAntennaPodFeedOutcome {
    Import(Box<MappedAntennaPodFeed>),
    Skip { reason: String },
}

fn clean_opt_str(raw: Option<&str>) -> Option<String> {
    raw.map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned)
}

fn truncate_chars(raw: &str, max_chars: usize) -> String {
    let trimmed = raw.trim();
    if trimmed.chars().count() <= max_chars {
        trimmed.to_owned()
    } else {
        trimmed.chars().take(max_chars).collect()
    }
}

fn parse_antennapod_feed_tags(raw: Option<&str>) -> Vec<String> {
    let Some(raw_str) = raw else {
        return Vec::new();
    };
    let mut tags = Vec::new();
    let mut seen = HashSet::new();
    for seg in raw_str.split('\u{001e}') {
        let trimmed = seg.trim();
        if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("@root") {
            continue;
        }
        let lower = trimmed.to_lowercase();
        if seen.insert(lower) {
            tags.push(trimmed.to_owned());
        }
    }
    tags
}

fn label_for_skipped_feed(raw: &RawAntennaPodFeed) -> String {
    clean_opt_str(raw.custom_title.as_deref())
        .or_else(|| clean_opt_str(raw.title.as_deref()))
        .unwrap_or_else(|| "Untitled feed".to_owned())
}

/// Maps an `AntennaPod` `Feeds` row into a validated Roche podcast feed or a skip reason.
#[must_use]
#[expect(clippy::too_many_lines)]
pub fn map_antennapod_feed(raw: &RawAntennaPodFeed) -> MappedAntennaPodFeedOutcome {
    let label = label_for_skipped_feed(raw);

    if clean_opt_str(raw.username.as_deref()).is_some()
        || clean_opt_str(raw.password.as_deref()).is_some()
    {
        return MappedAntennaPodFeedOutcome::Skip {
            reason: format!(
                "Skipped password-protected feed '{label}' (credentials are not imported)"
            ),
        };
    }

    let Some(raw_url) = clean_opt_str(raw.download_url.as_deref()) else {
        return MappedAntennaPodFeedOutcome::Skip {
            reason: format!("Skipped feed '{label}' with empty download_url"),
        };
    };
    if raw_url.to_ascii_lowercase().starts_with("antennapod_local:") {
        return MappedAntennaPodFeedOutcome::Skip {
            reason: format!("Skipped local-folder feed '{label}'"),
        };
    }
    let parsed_feed_url = match parse_public_url(&raw_url) {
        Ok(url) => url,
        Err(err) => {
            return MappedAntennaPodFeedOutcome::Skip {
                reason: format!("Skipped feed '{label}' with disallowed URL: {err}"),
            };
        }
    };

    let (is_active, show_in_inbox) = match raw.state {
        ANTENNAPOD_STATE_NOT_SUBSCRIBED => {
            if !raw.has_user_touched_episodes {
                return MappedAntennaPodFeedOutcome::Skip {
                    reason: format!("Skipped unsubscribed preview feed '{label}'"),
                };
            }
            (false, false)
        }
        ANTENNAPOD_STATE_ARCHIVED => (false, false),
        _ => (raw.keep_updated != 0, raw.new_episodes_action != ANTENNAPOD_NEW_EPISODES_NOTHING),
    };

    let site_url = clean_opt_str(raw.link.as_deref())
        .and_then(|u| parse_public_url(&u).ok())
        .map(String::from);
    let base_url = site_url
        .as_deref()
        .and_then(|u| Url::parse(u).ok())
        .unwrap_or_else(|| parsed_feed_url.clone());
    let thumbnail_url = clean_opt_str(raw.image_url.as_deref())
        .and_then(|u| resolve_and_validate_thumbnail_url(&u, Some(&base_url)));

    let title = clean_opt_str(raw.custom_title.as_deref())
        .or_else(|| clean_opt_str(raw.title.as_deref()))
        .unwrap_or_else(|| parsed_feed_url.as_str().to_owned());
    let description = clean_opt_str(raw.description.as_deref())
        .map(|d| HtmlSanitizer::plain_text_excerpt(&d, MAX_SUMMARY_CHARS))
        .filter(|d| !d.is_empty());
    let language = clean_opt_str(raw.language.as_deref()).map(|l| truncate_chars(&l, 64));
    let author = clean_opt_str(raw.author.as_deref());

    let custom_playback_speed =
        raw.feed_playback_speed.filter(|v| v.is_finite() && *v > 0.0).map(|v| {
            round_playback_speed(v.clamp(PODCAST_PLAYBACK_SPEED_MIN, PODCAST_PLAYBACK_SPEED_MAX))
        });
    let skip_intro_secs = raw.feed_skip_intro.clamp(0, PODCAST_SKIP_SECS_MAX);
    let skip_ending_secs = raw.feed_skip_ending.clamp(0, PODCAST_SKIP_SECS_MAX);
    let skip_silence = match raw.feed_skip_silence {
        Some(ANTENNAPOD_SKIP_SILENCE_OFF) => Some(false),
        Some(ANTENNAPOD_SKIP_SILENCE_AGGRESSIVE) => Some(true),
        _ => None,
    };
    let volume_boost = match raw.feed_volume_adaption {
        Some(ANTENNAPOD_VOLUME_LIGHT_REDUCTION) => Some(VolumeBoost::LightReduction),
        Some(ANTENNAPOD_VOLUME_HEAVY_REDUCTION) => Some(VolumeBoost::HeavyReduction),
        Some(ANTENNAPOD_VOLUME_LIGHT_BOOST) => Some(VolumeBoost::LightBoost),
        Some(ANTENNAPOD_VOLUME_MEDIUM_BOOST) => Some(VolumeBoost::MediumBoost),
        Some(ANTENNAPOD_VOLUME_HEAVY_BOOST) => Some(VolumeBoost::HeavyBoost),
        _ => None,
    };
    let new_episodes_action = match raw.new_episodes_action {
        ANTENNAPOD_NEW_EPISODES_ADD_TO_QUEUE => NewEpisodesAction::QueueBottom,
        _ => NewEpisodesAction::Inbox,
    };
    let min_duration_secs = raw
        .minimal_duration_filter
        .filter(|&v| v > 0)
        .map(|v| v.min(PODCAST_MIN_DURATION_SECS_MAX));
    let include_filter = raw
        .include_filter
        .as_deref()
        .map_or_else(String::new, |s| truncate_chars(s, PODCAST_FILTER_MAX_CHARS));
    let exclude_filter = raw
        .exclude_filter
        .as_deref()
        .map_or_else(String::new, |s| truncate_chars(s, PODCAST_FILTER_MAX_CHARS));

    let podcast_settings = PodcastFeedSettings {
        auto_download_episodes: raw.auto_download != 0 && is_active,
        custom_playback_speed,
        skip_intro_secs,
        skip_ending_secs,
        skip_silence,
        volume_boost,
        new_episodes_action,
        include_filter,
        exclude_filter,
        min_duration_secs,
    }
    .sanitize_for_sync();

    MappedAntennaPodFeedOutcome::Import(Box::new(MappedAntennaPodFeed {
        feed_url: parsed_feed_url.into(),
        site_url,
        title,
        description,
        language,
        author,
        thumbnail_url,
        is_active,
        show_in_inbox,
        podcast_settings,
        tags: parse_antennapod_feed_tags(raw.tags.as_deref()),
    }))
}

/// Raw episode joined from `AntennaPod`'s `FeedItems`, `FeedMedia`, `SimpleChapters`, and `Queue` tables.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RawAntennaPodEpisode {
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
    pub chapters: Vec<PodcastChapter>,
    pub fallback_author: Option<String>,
    pub fallback_thumbnail_url: Option<String>,
    pub import_now_ms: i64,
}

/// Sanitized, Roche-ready podcast episode derived from an `AntennaPod` `FeedItems` + `FeedMedia` pair.
#[derive(Debug, Clone, PartialEq)]
pub struct MappedAntennaPodEpisode {
    pub url: String,
    pub has_shared_url: bool,
    pub title: String,
    pub guid: Option<String>,
    pub published_at_ms: Option<i64>,
    pub summary: Option<String>,
    pub content_html: Option<String>,
    pub thumbnail_url: Option<String>,
    pub creators: Vec<String>,
    pub content_type: ContentType,
    pub audio_url: Option<String>,
    pub video_url: Option<String>,
    pub duration_secs: Option<i64>,
    pub file_size: Option<i64>,
    pub inbox_state: InboxState,
    pub is_finished: bool,
    pub read_at_ms: Option<i64>,
    pub progress: f64,
    pub interaction_updated_at_ms: Option<i64>,
    pub played_duration_ms: Option<i64>,
    pub podcast_meta: PodcastEpisodeMeta,
    pub metadata_json: String,
}

/// Outcome of mapping a single `AntennaPod` episode.
#[derive(Debug, Clone, PartialEq)]
pub enum MappedAntennaPodEpisodeOutcome {
    Import(Box<MappedAntennaPodEpisode>),
    Skip { reason: String },
}

fn valid_epoch_ms(ms: Option<i64>) -> Option<i64> {
    ms.filter(|m| (1..=MAX_VALID_EPOCH_MS).contains(m))
}

fn ms_to_duration_secs(ms: Option<i64>) -> Option<i64> {
    let valid_ms = ms.filter(|&v| v > 0)?;
    Some((valid_ms.saturating_add(500) / 1_000).max(1))
}

/// Maps an `AntennaPod` `FeedItems` + optional `FeedMedia` + `SimpleChapters` bundle into a
/// validated Roche episode or a skip reason.
#[must_use]
#[expect(clippy::too_many_lines)]
pub fn map_antennapod_episode(raw: &RawAntennaPodEpisode) -> MappedAntennaPodEpisodeOutcome {
    let parsed_link = clean_opt_str(raw.link.as_deref()).and_then(|u| parse_public_url(&u).ok());
    let parsed_media_url =
        clean_opt_str(raw.media_download_url.as_deref()).and_then(|u| parse_public_url(&u).ok());

    let chosen = if raw.is_shared_link {
        parsed_media_url.clone().map(|u| (u, false)).or_else(|| parsed_link.map(|u| (u, true)))
    } else {
        parsed_link.or_else(|| parsed_media_url.clone()).map(|u| (u, false))
    };
    let Some((canonical_url, has_shared_url)) = chosen else {
        let title_hint =
            clean_opt_str(raw.title.as_deref()).unwrap_or_else(|| "Untitled episode".to_owned());
        return MappedAntennaPodEpisodeOutcome::Skip {
            reason: format!(
                "Skipped episode '{title_hint}' with no valid public link or media URL"
            ),
        };
    };

    let title =
        clean_opt_str(raw.title.as_deref()).unwrap_or_else(|| canonical_url.as_str().to_owned());
    let guid =
        clean_opt_str(raw.item_identifier.as_deref()).filter(|g| g.len() <= MAX_FEED_GUID_LEN);
    let published_at_ms = valid_epoch_ms(raw.pub_date_ms);

    let enclosure_mime_type = sanitize_mime_opt(raw.media_mime_type.as_deref());
    let file_size = raw.media_filesize.filter(|&n| n > 0);
    let duration_secs = ms_to_duration_secs(raw.media_duration_ms);

    let (content_type, audio_url, video_url) =
        parsed_media_url.map_or((ContentType::Article, None, None), |media_url| {
            let is_video = enclosure_mime_type
                .as_deref()
                .is_some_and(|m| m.to_ascii_lowercase().starts_with("video/"))
                || is_direct_video_url(&media_url);
            if is_video {
                (ContentType::Video, None, Some(media_url.into()))
            } else {
                (ContentType::Audio, Some(media_url.into()), None)
            }
        });

    let content_html = clean_opt_str(raw.description.as_deref())
        .map(|html| HtmlSanitizer::clean_with_base(&html, Some(&canonical_url)))
        .filter(|s| !s.trim().is_empty());
    let summary = content_html
        .as_deref()
        .map(|clean| HtmlSanitizer::plain_text_excerpt_from_clean(clean, MAX_SUMMARY_CHARS))
        .filter(|s| !s.is_empty());

    let thumbnail_url = clean_opt_str(raw.image_url.as_deref())
        .and_then(|u| resolve_and_validate_thumbnail_url(&u, Some(&canonical_url)))
        .or_else(|| {
            clean_opt_str(raw.fallback_thumbnail_url.as_deref())
                .and_then(|u| parse_public_url(&u).ok())
                .map(String::from)
        });

    let creators = clean_opt_str(raw.fallback_author.as_deref()).into_iter().collect();

    let is_finished = raw.read == ANTENNAPOD_READ_PLAYED;
    let has_position = raw.media_position_ms.is_some_and(|ms| ms > 0);
    let inbox_state = if is_finished {
        InboxState::Dismissed
    } else if raw.read == ANTENNAPOD_READ_NEW || raw.in_queue || has_position {
        InboxState::Unread
    } else {
        InboxState::Dismissed
    };

    let finished_at_ms = if is_finished {
        valid_epoch_ms(raw.media_playback_completion_ms)
            .or_else(|| valid_epoch_ms(raw.media_last_played_ms))
            .or(published_at_ms)
    } else {
        None
    };

    let pos_ms = raw.media_position_ms.filter(|&ms| ms > 0);
    let dur_ms = raw.media_duration_ms.filter(|&ms| ms > 0);
    let progress = if is_finished {
        1.0
    } else if let (Some(pos), Some(dur)) = (pos_ms, dur_ms) {
        #[expect(clippy::cast_precision_loss)]
        let ratio = (pos as f64) / (dur as f64);
        if ratio.is_finite() { ratio.clamp(0.0, MAX_ANTENNAPOD_PROGRESS_UNPLAYED) } else { 0.0 }
    } else {
        0.0
    };

    let interaction_updated_at_ms =
        if is_finished { finished_at_ms } else { valid_epoch_ms(raw.media_last_played_ms) };

    let played_duration_ms = if is_finished {
        raw.media_played_duration_ms.filter(|&ms| ms > 0).or(dur_ms)
    } else {
        pos_ms
    };

    let podcast_meta = PodcastEpisodeMeta {
        chapters: normalize_podcast_chapters(raw.chapters.clone()),
        podcastindex_chapter_url: clean_opt_str(raw.podcastindex_chapter_url.as_deref())
            .and_then(|u| parse_public_url(&u).ok())
            .map(String::from),
        podcastindex_transcript_url: clean_opt_str(raw.podcastindex_transcript_url.as_deref())
            .and_then(|u| parse_public_url(&u).ok())
            .map(String::from),
        podcastindex_transcript_type: sanitize_mime_opt(
            raw.podcastindex_transcript_type.as_deref(),
        ),
        enclosure_mime_type,
        enclosure_file_size: file_size,
        video_url: video_url.clone(),
    };

    let metadata_json =
        merge_podcast_metadata_json_with_progress(None, &podcast_meta, played_duration_ms)
            .map_or_else(|| "{}".to_owned(), |v| v.to_string());

    MappedAntennaPodEpisodeOutcome::Import(Box::new(MappedAntennaPodEpisode {
        url: canonical_url.into(),
        has_shared_url,
        title,
        guid,
        published_at_ms,
        summary,
        content_html,
        thumbnail_url,
        creators,
        content_type,
        audio_url,
        video_url,
        duration_secs,
        file_size,
        inbox_state,
        is_finished,
        read_at_ms: finished_at_ms,
        progress,
        interaction_updated_at_ms,
        played_duration_ms,
        podcast_meta,
        metadata_json,
    }))
}

/// Computes a deterministic fallback `AntennaPod` episode GUID (`"ap-fallback:<32-hex>"`).
///
/// Uses immutable episode attributes so GUID-less episodes sharing a homepage or repeated link
/// remain idempotent across repeated imports and converge identically across Server and Android.
#[must_use]
pub fn antennapod_fallback_episode_guid(
    url: &str,
    title: &str,
    published_at_ms: Option<i64>,
    occurrence: usize,
) -> String {
    let canon_url = canonicalize_sync_url(url);
    let clean_title = title.trim();
    let pub_str = published_at_ms.map_or_else(String::new, |ms| ms.to_string());
    let occ_str = occurrence.to_string();

    let mut hasher = Sha256::new();
    hasher.update(b"roche:antennapod:fallback-guid:v1:");
    for part in
        [canon_url.as_bytes(), clean_title.as_bytes(), pub_str.as_bytes(), occ_str.as_bytes()]
    {
        hasher.update((part.len() as u64).to_be_bytes());
        hasher.update(part);
    }
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(ANTENNAPOD_FALLBACK_GUID_PREFIX.len() + 32);
    hex.push_str(ANTENNAPOD_FALLBACK_GUID_PREFIX);
    for byte in &digest[..16] {
        use std::fmt::Write as _;
        let _ = write!(hex, "{byte:02x}");
    }
    hex
}

/// Returns `true` when `feed_guid_val` (either a raw GUID or a scoped `"<feed_id>:<guid>"`
/// `entry_identifiers` value) carries a synthetic [`ANTENNAPOD_FALLBACK_GUID_PREFIX`] GUID.
#[must_use]
pub fn is_antennapod_fallback_feed_guid(feed_guid_val: &str) -> bool {
    let trimmed = feed_guid_val.trim();
    trimmed.starts_with(ANTENNAPOD_FALLBACK_GUID_PREFIX)
        || trimmed
            .split_once(':')
            .is_some_and(|(_, guid_part)| guid_part.starts_with(ANTENNAPOD_FALLBACK_GUID_PREFIX))
}

/// Returns `true` when `existing_guids` on a candidate Roche entry conflicts with an incoming
/// `AntennaPod` episode in `roche_feed_id`.
///
/// - When `real_feed_guid` is `Some`, any existing `feed_guid` that differs conflicts, EXCEPT a
///   synthetic `ap-fallback:` GUID belonging to the same `roche_feed_id` (allowing real RSS GUIDs
///   to match and upgrade previously GUID-less imported episodes).
/// - When `real_feed_guid` is `None`, existing GUIDs belonging to a different feed conflict, and
///   a different synthetic `ap-fallback:` GUID in the same feed conflicts, while a real non-fallback
///   RSS GUID in the same feed is allowed to match (preserving GUID-less enclosure/URL matching).
#[must_use]
pub fn antennapod_has_conflicting_feed_guid(
    existing_guids: &[String],
    roche_feed_id: &str,
    real_feed_guid: Option<&str>,
    fallback_feed_guid: Option<&str>,
) -> bool {
    if existing_guids.is_empty() {
        return false;
    }
    let expected_prefix = format!("{roche_feed_id}:");
    if let Some(rfg) = real_feed_guid {
        return existing_guids.iter().any(|val| {
            val != rfg
                && !(val.starts_with(&expected_prefix) && is_antennapod_fallback_feed_guid(val))
        });
    }
    existing_guids.iter().any(|val| {
        if !val.starts_with(&expected_prefix) {
            return true;
        }
        fallback_feed_guid.is_some_and(|ffg| is_antennapod_fallback_feed_guid(val) && val != ffg)
    })
}

/// Returns `true` when two sets of scoped `feed_guid` identifiers (`"<feed_id>:<guid>"`) conflict
/// during peer sync deduplication.
///
/// Allows an exact match OR a same-feed upgrade between one synthetic `ap-fallback:` GUID and one
/// real RSS GUID, while still blocking different real GUIDs, different `ap-fallback:` GUIDs, and
/// cross-feed collisions.
#[must_use]
pub fn antennapod_feed_guid_sets_conflict(
    existing_guids: &[String],
    incoming_guids: &[String],
) -> bool {
    if existing_guids.is_empty() || incoming_guids.is_empty() {
        return false;
    }
    for existing in existing_guids {
        for incoming in incoming_guids {
            if existing == incoming {
                return false;
            }
            if let (Some((ex_feed, _)), Some((in_feed, _))) =
                (existing.split_once(':'), incoming.split_once(':'))
                && !ex_feed.is_empty()
                && ex_feed == in_feed
                && is_antennapod_fallback_feed_guid(existing)
                    != is_antennapod_fallback_feed_guid(incoming)
            {
                return false;
            }
        }
    }
    true
}

/// Merges imported `AntennaPod` per-podcast settings into an existing Roche feed's settings,
/// filling only default/unset fields that have not been explicitly edited inside Roche.
///
/// Sanitizes both `existing` and `imported` before merging and comparing so platform float
/// representation differences (e.g. Android `Float` -> `Double` widening of `1.2f`) never cause
/// spurious updates on re-import.
///
/// Returns `(merged_settings, changed)`.
#[must_use]
pub fn merge_antennapod_feed_settings_with_protected(
    existing: &PodcastFeedSettings,
    imported: &PodcastFeedSettings,
    protected_fields: &[String],
    is_active: bool,
) -> (PodcastFeedSettings, bool) {
    use crate::crdt::{
        FEED_SETTING_AUTO_DOWNLOAD_EPISODES, FEED_SETTING_CUSTOM_PLAYBACK_SPEED,
        FEED_SETTING_EXCLUDE_FILTER, FEED_SETTING_INCLUDE_FILTER, FEED_SETTING_MIN_DURATION_SECS,
        FEED_SETTING_NEW_EPISODES_ACTION, FEED_SETTING_SKIP_ENDING_SECS,
        FEED_SETTING_SKIP_INTRO_SECS, FEED_SETTING_SKIP_SILENCE, FEED_SETTING_VOLUME_BOOST,
    };

    let base = existing.clone().sanitize_for_sync();
    let incoming = imported.clone().sanitize_for_sync();
    let is_protected = |field: &str| protected_fields.iter().any(|f| f.trim() == field);

    let merged = PodcastFeedSettings {
        auto_download_episodes: if is_protected(FEED_SETTING_AUTO_DOWNLOAD_EPISODES) || !is_active {
            base.auto_download_episodes
        } else {
            base.auto_download_episodes || incoming.auto_download_episodes
        },
        custom_playback_speed: if is_protected(FEED_SETTING_CUSTOM_PLAYBACK_SPEED) {
            base.custom_playback_speed
        } else {
            base.custom_playback_speed.or(incoming.custom_playback_speed)
        },
        skip_intro_secs: if is_protected(FEED_SETTING_SKIP_INTRO_SECS) || base.skip_intro_secs != 0
        {
            base.skip_intro_secs
        } else {
            incoming.skip_intro_secs
        },
        skip_ending_secs: if is_protected(FEED_SETTING_SKIP_ENDING_SECS)
            || base.skip_ending_secs != 0
        {
            base.skip_ending_secs
        } else {
            incoming.skip_ending_secs
        },
        skip_silence: if is_protected(FEED_SETTING_SKIP_SILENCE) {
            base.skip_silence
        } else {
            base.skip_silence.or(incoming.skip_silence)
        },
        volume_boost: if is_protected(FEED_SETTING_VOLUME_BOOST) {
            base.volume_boost
        } else {
            base.volume_boost.or(incoming.volume_boost)
        },
        new_episodes_action: if is_protected(FEED_SETTING_NEW_EPISODES_ACTION)
            || base.new_episodes_action != NewEpisodesAction::Inbox
        {
            base.new_episodes_action
        } else {
            incoming.new_episodes_action
        },
        include_filter: if is_protected(FEED_SETTING_INCLUDE_FILTER)
            || !base.include_filter.trim().is_empty()
        {
            base.include_filter.clone()
        } else {
            incoming.include_filter
        },
        exclude_filter: if is_protected(FEED_SETTING_EXCLUDE_FILTER)
            || !base.exclude_filter.trim().is_empty()
        {
            base.exclude_filter.clone()
        } else {
            incoming.exclude_filter
        },
        min_duration_secs: if is_protected(FEED_SETTING_MIN_DURATION_SECS) {
            base.min_duration_secs
        } else {
            base.min_duration_secs.or(incoming.min_duration_secs)
        },
    }
    .sanitize_for_sync();
    let changed = merged != base;
    (merged, changed)
}

/// Merges imported `AntennaPod` per-podcast settings into an existing Roche feed's settings,
/// filling only default/unset fields so existing Roche user customizations are never clobbered.
///
/// Returns `(merged_settings, changed)`.
#[must_use]
pub fn merge_antennapod_feed_settings(
    existing: &PodcastFeedSettings,
    imported: &PodcastFeedSettings,
) -> (PodcastFeedSettings, bool) {
    merge_antennapod_feed_settings_with_protected(existing, imported, &[], true)
}

/// Merges an ordered list of imported `AntennaPod` queue entry IDs with existing Roche Up Next
/// entry IDs while preserving the exact order of all already-queued Roche entries.
///
/// Any distinct non-empty IDs in `imported_ids` not already present in `existing_ids` are appended
/// after `existing_ids` in their imported order (capped at [`MAX_ANTENNAPOD_QUEUE_ITEMS`] newly
/// added entries), guaranteeing that user Up Next reordering in Roche is never clobbered and
/// repeated imports are strictly idempotent.
#[must_use]
pub fn merge_antennapod_queue_order(
    imported_ids: &[String],
    existing_ids: &[String],
) -> Vec<String> {
    let mut out = Vec::with_capacity(
        existing_ids.len().saturating_add(imported_ids.len().min(MAX_ANTENNAPOD_QUEUE_ITEMS)),
    );
    let mut seen = HashSet::new();

    for raw in existing_ids {
        let trimmed = raw.trim();
        if !trimmed.is_empty() && seen.insert(trimmed.to_owned()) {
            out.push(trimmed.to_owned());
        }
    }
    let mut added = 0usize;
    for raw in imported_ids {
        if added >= MAX_ANTENNAPOD_QUEUE_ITEMS {
            break;
        }
        let trimmed = raw.trim();
        if !trimmed.is_empty() && seen.insert(trimmed.to_owned()) {
            out.push(trimmed.to_owned());
            added += 1;
        }
    }
    out
}

/// Counts how many distinct imported Up Next queue IDs would be newly appended relative to
/// `existing_ids`.
///
/// Matches [`merge_antennapod_queue_order`] exactly: already-queued IDs are never moved, and
/// returns `0` whenever every imported ID is already present in `existing_ids`.
#[must_use]
pub fn count_antennapod_queue_changes(imported_ids: &[String], existing_ids: &[String]) -> usize {
    let mut seen: HashSet<&str> =
        existing_ids.iter().map(|s| s.trim()).filter(|s| !s.is_empty()).collect();
    let mut added = 0usize;
    for raw in imported_ids {
        if added >= MAX_ANTENNAPOD_QUEUE_ITEMS {
            break;
        }
        let trimmed = raw.trim();
        if !trimmed.is_empty() && seen.insert(trimmed) {
            added += 1;
        }
    }
    added
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_validate_antennapod_db_header_checks_magic_and_bounds() {
        assert!(validate_antennapod_db_header(ANTENNAPOD_SQLITE_MAGIC, 4096).is_ok());
        assert!(validate_antennapod_db_header(ANTENNAPOD_SQLITE_MAGIC, 0).is_err());
        assert!(validate_antennapod_db_header(ANTENNAPOD_SQLITE_MAGIC, 50).is_err());
        assert!(
            validate_antennapod_db_header(ANTENNAPOD_SQLITE_MAGIC, MAX_ANTENNAPOD_DB_BYTES + 1)
                .is_err()
        );
        let generic_err = validate_antennapod_db_header(b"Not SQLite file!", 4096).unwrap_err();
        assert!(generic_err.to_string().contains("Database Export"));
        assert!(validate_antennapod_db_header(b"short", 4096).is_err());

        let zip_err = validate_antennapod_db_header(b"PK\x03\x04rest of zip", 4096).unwrap_err();
        assert!(zip_err.to_string().contains("ZIP archive"));
        let zip_empty_err =
            validate_antennapod_db_header(b"PK\x05\x06empty zip", 4096).unwrap_err();
        assert!(zip_empty_err.to_string().contains("ZIP archive"));

        let xml_err = validate_antennapod_db_header(b"\xef\xbb\xbf  <?xml version=\"1.0\"?>", 4096)
            .unwrap_err();
        assert!(xml_err.to_string().contains("OPML/XML"));
        let opml_err = validate_antennapod_db_header(b"<OPML version=\"2.0\">", 4096).unwrap_err();
        assert!(opml_err.to_string().contains("OPML/XML"));
    }

    fn sample_raw_feed() -> RawAntennaPodFeed {
        RawAntennaPodFeed {
            title: Some("Original Name".to_owned()),
            custom_title: Some("My Custom Show".to_owned()),
            download_url: Some("https://feeds.example.com/show.xml".to_owned()),
            link: Some("https://example.com/show".to_owned()),
            description: Some("<p>A <b>great</b> show.</p>".to_owned()),
            language: Some("en-US".to_owned()),
            author: Some("Host Name".to_owned()),
            image_url: Some("/art/cover.jpg".to_owned()),
            auto_download: 1,
            include_filter: Some("  systems  ".to_owned()),
            exclude_filter: Some("trailer".to_owned()),
            minimal_duration_filter: Some(600),
            keep_updated: 1,
            feed_playback_speed: Some(f64::from(1.25_f32)),
            feed_skip_intro: 30,
            feed_skip_ending: 45,
            new_episodes_action: 3,        // ADD_TO_QUEUE -> QueueBottom
            feed_skip_silence: Some(2),    // AGGRESSIVE -> Some(true)
            feed_volume_adaption: Some(4), // MEDIUM_BOOST -> Some(VolumeBoost::MediumBoost)
            tags: Some("@root\u{001e}Tech\u{001e}\u{001e}tech\u{001e}Favorites".to_owned()),
            state: 0,
            ..Default::default()
        }
    }

    #[test]
    fn test_map_antennapod_feed_settings_and_actions() {
        let raw = sample_raw_feed();
        let MappedAntennaPodFeedOutcome::Import(mapped) = map_antennapod_feed(&raw) else {
            panic!("expected Import");
        };
        assert_eq!(mapped.title, "My Custom Show");
        assert_eq!(mapped.feed_url, "https://feeds.example.com/show.xml");
        assert_eq!(mapped.site_url.as_deref(), Some("https://example.com/show"));
        assert_eq!(mapped.thumbnail_url.as_deref(), Some("https://example.com/art/cover.jpg"));
        assert!(mapped.is_active);
        assert!(mapped.show_in_inbox);
        assert!(mapped.podcast_settings.auto_download_episodes);
        assert_eq!(mapped.podcast_settings.custom_playback_speed, Some(1.25));
        assert_eq!(mapped.podcast_settings.skip_intro_secs, 30);
        assert_eq!(mapped.podcast_settings.skip_ending_secs, 45);
        assert_eq!(mapped.podcast_settings.skip_silence, Some(true));
        assert_eq!(mapped.podcast_settings.volume_boost, Some(VolumeBoost::MediumBoost));
        assert_eq!(mapped.podcast_settings.new_episodes_action, NewEpisodesAction::QueueBottom);
        assert_eq!(mapped.podcast_settings.include_filter, "systems");
        assert_eq!(mapped.podcast_settings.exclude_filter, "trailer");
        assert_eq!(mapped.podcast_settings.min_duration_secs, Some(600));
        assert_eq!(mapped.tags, vec!["Tech", "Favorites"]);

        // new_episodes_action == 2 (NOTHING) -> Inbox + show_in_inbox = false, skip_silence 0 -> Some(false)
        let nothing_feed = RawAntennaPodFeed {
            new_episodes_action: 2,
            feed_skip_silence: Some(0),
            feed_volume_adaption: Some(0),
            feed_playback_speed: Some(-1.0),
            minimal_duration_filter: Some(-1),
            ..raw.clone()
        };
        let MappedAntennaPodFeedOutcome::Import(m_nothing) = map_antennapod_feed(&nothing_feed)
        else {
            panic!("expected Import");
        };
        assert!(!m_nothing.show_in_inbox);
        assert_eq!(m_nothing.podcast_settings.new_episodes_action, NewEpisodesAction::Inbox);
        assert_eq!(m_nothing.podcast_settings.skip_silence, Some(false));
        assert_eq!(m_nothing.podcast_settings.volume_boost, None);
        assert_eq!(m_nothing.podcast_settings.custom_playback_speed, None);
        assert_eq!(m_nothing.podcast_settings.min_duration_secs, None);

        for (raw_code, expected) in [
            (Some(0), None),
            (Some(1), Some(VolumeBoost::LightReduction)),
            (Some(2), Some(VolumeBoost::HeavyReduction)),
            (Some(3), Some(VolumeBoost::LightBoost)),
            (Some(4), Some(VolumeBoost::MediumBoost)),
            (Some(5), Some(VolumeBoost::HeavyBoost)),
            (Some(99), None),
            (None, None),
        ] {
            let f = RawAntennaPodFeed { feed_volume_adaption: raw_code, ..raw.clone() };
            let MappedAntennaPodFeedOutcome::Import(mapped_vb) = map_antennapod_feed(&f) else {
                panic!("expected Import");
            };
            assert_eq!(mapped_vb.podcast_settings.volume_boost, expected);
        }
    }

    #[test]
    fn test_map_antennapod_feed_states_and_security_filters() {
        let raw = sample_raw_feed();

        // STATE_ARCHIVED (2) forces paused, show_in_inbox = false, auto_download = false
        let archived =
            RawAntennaPodFeed { state: 2, auto_download: 1, keep_updated: 1, ..raw.clone() };
        let MappedAntennaPodFeedOutcome::Import(m_arch) = map_antennapod_feed(&archived) else {
            panic!("expected Import");
        };
        assert!(!m_arch.is_active);
        assert!(!m_arch.show_in_inbox);
        assert!(!m_arch.podcast_settings.auto_download_episodes);

        // STATE_NOT_SUBSCRIBED (1) skipped without user history, imported paused with history
        let preview_untouched =
            RawAntennaPodFeed { state: 1, has_user_touched_episodes: false, ..raw.clone() };
        assert!(matches!(
            map_antennapod_feed(&preview_untouched),
            MappedAntennaPodFeedOutcome::Skip { .. }
        ));
        let preview_touched =
            RawAntennaPodFeed { state: 1, has_user_touched_episodes: true, ..raw.clone() };
        let MappedAntennaPodFeedOutcome::Import(m_touched) = map_antennapod_feed(&preview_touched)
        else {
            panic!("expected Import for user-touched preview feed");
        };
        assert!(!m_touched.is_active);
        assert!(!m_touched.show_in_inbox);
        assert!(!m_touched.podcast_settings.auto_download_episodes);

        // Password-protected, local-folder, and SSRF feeds are skipped
        let secret_feed = RawAntennaPodFeed {
            username: Some("alice".to_owned()),
            password: Some("supersecret".to_owned()),
            ..raw.clone()
        };
        let MappedAntennaPodFeedOutcome::Skip { reason } = map_antennapod_feed(&secret_feed) else {
            panic!("expected Skip");
        };
        assert!(!reason.contains("supersecret"), "warning must never leak password");

        let local_feed = RawAntennaPodFeed {
            download_url: Some("antennapod_local:content://local/folder".to_owned()),
            ..raw.clone()
        };
        assert!(matches!(
            map_antennapod_feed(&local_feed),
            MappedAntennaPodFeedOutcome::Skip { .. }
        ));

        let ssrf_feed = RawAntennaPodFeed {
            download_url: Some("http://127.0.0.1:8080/internal.xml".to_owned()),
            ..raw
        };
        assert!(matches!(
            map_antennapod_feed(&ssrf_feed),
            MappedAntennaPodFeedOutcome::Skip { .. }
        ));
    }

    #[test]
    fn test_map_antennapod_episode_inbox_states_progress_and_chapters() {
        // 1. Unplayed in-progress episode (read = 0, position > 0 -> InboxState::Unread, progress capped at 0.97)
        let in_prog = RawAntennaPodEpisode {
            title: Some("Ep 10".to_owned()),
            pub_date_ms: Some(1_700_000_000_000),
            read: 0,
            in_queue: false,
            link: Some("https://show.example.com/ep10".to_owned()),
            description: Some("<p>Notes</p><script>alert(1)</script>".to_owned()),
            item_identifier: Some("guid-ep-10".to_owned()),
            media_download_url: Some("https://cdn.example.com/ep10.mp3".to_owned()),
            media_duration_ms: Some(1_000_000),
            media_position_ms: Some(995_000), // 99.5% -> capped at 0.97 because read != 1
            media_filesize: Some(42_000_000),
            media_mime_type: Some("audio/mpeg".to_owned()),
            media_last_played_ms: Some(1_700_005_000_000),
            chapters: vec![PodcastChapter {
                title: "Intro".to_owned(),
                start_ms: 0,
                link: Some("http://127.0.0.1/ssrf".to_owned()),
                image_url: Some("https://cdn.example.com/ch.png".to_owned()),
            }],
            podcastindex_chapter_url: Some("https://cdn.example.com/ch.json".to_owned()),
            podcastindex_transcript_url: Some("https://cdn.example.com/ep10.vtt".to_owned()),
            podcastindex_transcript_type: Some("text/vtt".to_owned()),
            import_now_ms: 1_710_000_000_000,
            ..Default::default()
        };
        let MappedAntennaPodEpisodeOutcome::Import(ep) = map_antennapod_episode(&in_prog) else {
            panic!("expected Import");
        };
        assert_eq!(ep.inbox_state, InboxState::Unread);
        assert!(!ep.is_finished);
        assert_eq!(ep.read_at_ms, None);
        assert!((ep.progress - 0.97).abs() < 1e-9);
        assert_eq!(ep.played_duration_ms, Some(995_000));
        assert_eq!(ep.duration_secs, Some(1_000));
        assert_eq!(ep.content_type, ContentType::Audio);
        assert_eq!(ep.audio_url.as_deref(), Some("https://cdn.example.com/ep10.mp3"));
        assert!(!ep.content_html.as_deref().unwrap().contains("<script"));
        assert_eq!(ep.podcast_meta.chapters.len(), 1);
        assert!(ep.podcast_meta.chapters[0].link.is_none(), "SSRF chapter link stripped");

        // 2. Unplayed, unqueued, position = 0 -> InboxState::Dismissed (hidden from Inbox, visible in feed)
        let cleared = RawAntennaPodEpisode { media_position_ms: Some(0), ..in_prog.clone() };
        let MappedAntennaPodEpisodeOutcome::Import(c) = map_antennapod_episode(&cleared) else {
            panic!("expected Import");
        };
        assert_eq!(c.inbox_state, InboxState::Dismissed);
        assert!(!c.is_finished);

        // 3. Unplayed, position = 0, but in Queue -> InboxState::Unread (eligible for Up Next)
        let queued = RawAntennaPodEpisode { media_position_ms: Some(0), in_queue: true, ..in_prog };
        let MappedAntennaPodEpisodeOutcome::Import(q) = map_antennapod_episode(&queued) else {
            panic!("expected Import");
        };
        assert_eq!(q.inbox_state, InboxState::Unread);
        assert!(!q.is_finished);
    }

    #[test]
    fn test_map_antennapod_episode_video_played_new_and_url_guard() {
        // 1. Played video podcast episode (read = 1 -> Dismissed, finished, progress = 1.0, video_url set)
        let played_vid = RawAntennaPodEpisode {
            title: Some("Video Ep".to_owned()),
            pub_date_ms: Some(1_700_000_000_000),
            read: 1,
            in_queue: true, // even if queued, played stays Dismissed + finished
            link: None,     // falls back to media_download_url
            media_download_url: Some("https://cdn.example.com/vid.mp4".to_owned()),
            media_duration_ms: Some(600_000),
            media_mime_type: Some("video/mp4".to_owned()),
            media_playback_completion_ms: Some(1_700_099_000_000),
            import_now_ms: 1_710_000_000_000,
            ..Default::default()
        };
        let MappedAntennaPodEpisodeOutcome::Import(v) = map_antennapod_episode(&played_vid) else {
            panic!("expected Import");
        };
        assert_eq!(v.content_type, ContentType::Video);
        assert_eq!(v.url, "https://cdn.example.com/vid.mp4");
        assert!(v.audio_url.is_none());
        assert_eq!(v.video_url.as_deref(), Some("https://cdn.example.com/vid.mp4"));
        assert_eq!(v.inbox_state, InboxState::Dismissed);
        assert!(v.is_finished);
        assert_eq!(v.read_at_ms, Some(1_700_099_000_000));
        assert!((v.progress - 1.0).abs() < 1e-9);

        // 2. New inbox episode (read = -1 -> InboxState::Unread)
        let new_ep = RawAntennaPodEpisode { read: -1, in_queue: false, ..played_vid };
        let MappedAntennaPodEpisodeOutcome::Import(n) = map_antennapod_episode(&new_ep) else {
            panic!("expected Import");
        };
        assert_eq!(n.inbox_state, InboxState::Unread);
        assert!(!n.is_finished);

        // 3. Episode with no valid public URL is skipped
        let bad = RawAntennaPodEpisode {
            title: Some("Local Only".to_owned()),
            link: Some("http://127.0.0.1/local".to_owned()),
            media_download_url: Some("file:///sdcard/ep.mp3".to_owned()),
            ..Default::default()
        };
        assert!(matches!(
            map_antennapod_episode(&bad),
            MappedAntennaPodEpisodeOutcome::Skip { .. }
        ));

        // 4. Out-of-range / corrupt microsecond epoch timestamps are dropped to None
        let corrupt_ts = RawAntennaPodEpisode {
            title: Some("Corrupt TS".to_owned()),
            pub_date_ms: Some(i64::MAX),
            read: 1,
            link: Some("https://show.example.com/corrupt".to_owned()),
            media_playback_completion_ms: Some(1_700_000_000_000_000), // microseconds (> year 9999)
            media_last_played_ms: Some(MAX_VALID_EPOCH_MS + 1),
            import_now_ms: 1_710_000_000_000,
            ..Default::default()
        };
        let MappedAntennaPodEpisodeOutcome::Import(ct) = map_antennapod_episode(&corrupt_ts) else {
            panic!("expected Import");
        };
        assert_eq!(ct.published_at_ms, None);
        assert_eq!(ct.read_at_ms, None);
        assert_eq!(ct.interaction_updated_at_ms, None);
    }

    #[test]
    fn test_map_antennapod_episode_shared_link_handling() {
        // Shared homepage <link>: prefers media URL (has_shared_url = false), or marks has_shared_url = true when text-only
        let shared_with_media = RawAntennaPodEpisode {
            title: Some("Shared Link Audio".to_owned()),
            is_shared_link: true,
            link: Some("https://show.example.com/".to_owned()),
            media_download_url: Some("https://cdn.example.com/ep-unique.mp3".to_owned()),
            ..Default::default()
        };
        let MappedAntennaPodEpisodeOutcome::Import(sm) = map_antennapod_episode(&shared_with_media)
        else {
            panic!("expected Import");
        };
        assert_eq!(sm.url, "https://cdn.example.com/ep-unique.mp3");
        assert!(!sm.has_shared_url);

        let shared_text_only = RawAntennaPodEpisode {
            title: Some("Shared Link Text".to_owned()),
            is_shared_link: true,
            link: Some("https://show.example.com/".to_owned()),
            media_download_url: None,
            ..Default::default()
        };
        let MappedAntennaPodEpisodeOutcome::Import(st) = map_antennapod_episode(&shared_text_only)
        else {
            panic!("expected Import");
        };
        assert_eq!(st.url, "https://show.example.com/");
        assert!(st.has_shared_url);
    }

    #[test]
    #[expect(clippy::too_many_lines)]
    fn test_merge_feed_settings_and_queue_order_are_non_clobbering_and_idempotent() {
        let existing = PodcastFeedSettings {
            auto_download_episodes: false,
            custom_playback_speed: Some(1.75),
            skip_intro_secs: 0,
            skip_ending_secs: 20,
            skip_silence: None,
            volume_boost: None,
            new_episodes_action: NewEpisodesAction::Inbox,
            include_filter: "rust".to_owned(),
            exclude_filter: String::new(),
            min_duration_secs: None,
        };
        let imported = PodcastFeedSettings {
            auto_download_episodes: true,
            custom_playback_speed: Some(1.25), // must NOT overwrite existing 1.75
            skip_intro_secs: 35,               // fills default 0
            skip_ending_secs: 60,              // must NOT overwrite existing 20
            skip_silence: Some(true),          // fills None
            volume_boost: Some(VolumeBoost::LightBoost), // fills None
            new_episodes_action: NewEpisodesAction::QueueBottom, // fills Inbox
            include_filter: "systems".to_owned(), // must NOT overwrite existing "rust"
            exclude_filter: "trailer".to_owned(), // fills empty
            min_duration_secs: Some(300),      // fills None
        };
        let (merged, changed) = merge_antennapod_feed_settings(&existing, &imported);
        assert!(changed);
        assert!(merged.auto_download_episodes);
        assert_eq!(merged.custom_playback_speed, Some(1.75));
        assert_eq!(merged.skip_intro_secs, 35);
        assert_eq!(merged.skip_ending_secs, 20);
        assert_eq!(merged.skip_silence, Some(true));
        assert_eq!(merged.volume_boost, Some(VolumeBoost::LightBoost));
        assert_eq!(merged.new_episodes_action, NewEpisodesAction::QueueBottom);
        assert_eq!(merged.include_filter, "rust");
        assert_eq!(merged.exclude_filter, "trailer");
        assert_eq!(merged.min_duration_secs, Some(300));

        // Existing user customization of volume_boost is never clobbered by import
        let custom_vb =
            PodcastFeedSettings { volume_boost: Some(VolumeBoost::Off), ..merged.clone() };
        let (merged_custom, changed_custom) = merge_antennapod_feed_settings(&custom_vb, &imported);
        assert!(!changed_custom);
        assert_eq!(merged_custom.volume_boost, Some(VolumeBoost::Off));

        // Second merge is a no-op
        let (merged2, changed2) = merge_antennapod_feed_settings(&merged, &imported);
        assert!(!changed2);
        assert_eq!(merged2, merged);

        // Android Float -> Double precision widening (e.g. 1.2f32 as f64 = 1.2000000476837158)
        // must NOT trigger false `changed == true` on re-import!
        for speed_tenths in [6_u32, 7, 8, 9, 11, 12, 13, 14, 16, 17, 18, 19, 21, 22, 23] {
            #[expect(clippy::cast_precision_loss)]
            let speed_f32 = (speed_tenths as f32) / 10.0_f32;
            let existing_widened = PodcastFeedSettings {
                custom_playback_speed: Some(f64::from(speed_f32)),
                ..merged.clone()
            };
            let imported_exact = PodcastFeedSettings {
                custom_playback_speed: Some(f64::from(speed_tenths) / 10.0_f64),
                ..imported.clone()
            };
            let (m_speed, changed_speed) =
                merge_antennapod_feed_settings(&existing_widened, &imported_exact);
            assert!(
                !changed_speed,
                "widened f32 speed {speed_f32} must not trigger spurious change on re-import"
            );
            assert_eq!(
                m_speed.custom_playback_speed,
                Some(round_playback_speed(f64::from(speed_f32)))
            );
        }

        // Protected user-edited settings (even when reset back to default/unset) and paused-feed
        // auto_download are never overridden by re-imported AntennaPod backups.
        let reset_defaults = PodcastFeedSettings::default();
        let all_protected: Vec<String> = [
            "auto_download_episodes",
            "custom_playback_speed",
            "skip_intro_secs",
            "skip_ending_secs",
            "skip_silence",
            "volume_boost",
            "new_episodes_action",
            "include_filter",
            "exclude_filter",
            "min_duration_secs",
        ]
        .into_iter()
        .map(str::to_owned)
        .collect();
        let (prot_merged, prot_changed) = merge_antennapod_feed_settings_with_protected(
            &reset_defaults,
            &imported,
            &all_protected,
            true,
        );
        assert!(!prot_changed);
        assert_eq!(prot_merged, reset_defaults);

        // Paused Roche feed must never have auto_download_episodes flipped ON by backup.
        let (paused_merged, _) =
            merge_antennapod_feed_settings_with_protected(&reset_defaults, &imported, &[], false);
        assert!(!paused_merged.auto_download_episodes);
        assert_eq!(paused_merged.skip_intro_secs, 35);

        // Queue order merge preserves existing Roche order, appends only newly imported IDs,
        // never clobbers user reordering, and is strictly idempotent.
        let imported_q = vec!["a".to_owned(), "b".to_owned(), "a".to_owned()];
        let existing_q = vec!["b".to_owned(), "c".to_owned(), "d".to_owned()];
        let q1 = merge_antennapod_queue_order(&imported_q, &existing_q);
        assert_eq!(q1, vec!["b", "c", "d", "a"]);
        assert_eq!(count_antennapod_queue_changes(&imported_q, &existing_q), 1);
        let q2 = merge_antennapod_queue_order(&imported_q, &q1);
        assert_eq!(q2, q1);
        assert_eq!(count_antennapod_queue_changes(&imported_q, &q1), 0);
        assert_eq!(count_antennapod_queue_changes(&imported_q, &[]), 2);
        assert_eq!(
            merge_antennapod_queue_order(
                &["b".to_owned(), "a".to_owned()],
                &["a".to_owned(), "b".to_owned(), "c".to_owned()],
            ),
            vec!["a", "b", "c"]
        );
        assert_eq!(
            count_antennapod_queue_changes(
                &["b".to_owned(), "a".to_owned()],
                &["a".to_owned(), "b".to_owned(), "c".to_owned()],
            ),
            0
        );
    }

    #[test]
    fn test_antennapod_fallback_guid_determinism_and_conflict_rules() {
        let g1 = antennapod_fallback_episode_guid(
            "https://show.example.com/",
            "Bonus Note 1",
            Some(1_750_000_000_000),
            0,
        );
        let g1_repeat = antennapod_fallback_episode_guid(
            "HTTPS://SHOW.EXAMPLE.COM/",
            "  Bonus Note 1  ",
            Some(1_750_000_000_000),
            0,
        );
        let g1_occ1 = antennapod_fallback_episode_guid(
            "https://show.example.com/",
            "Bonus Note 1",
            Some(1_750_000_000_000),
            1,
        );
        let g2 = antennapod_fallback_episode_guid(
            "https://show.example.com/",
            "Bonus Note 2",
            Some(1_750_000_000_000),
            0,
        );
        assert!(g1.starts_with(ANTENNAPOD_FALLBACK_GUID_PREFIX));
        assert_eq!(g1, g1_repeat);
        assert_ne!(g1, g1_occ1);
        assert_ne!(g1, g2);
        assert!(is_antennapod_fallback_feed_guid(&g1));
        assert!(is_antennapod_fallback_feed_guid(&format!("feed-1:{g1}")));
        assert!(!is_antennapod_fallback_feed_guid("feed-1:real-rss-guid"));

        // Conflict rules:
        // - Real RSS GUID in same feed does NOT conflict with GUID-less incoming episode
        assert!(!antennapod_has_conflicting_feed_guid(
            &["feed-1:real-rss-guid".to_owned()],
            "feed-1",
            None,
            Some(&format!("feed-1:{g2}")),
        ));
        // - Different synthetic ap-fallback GUID in same feed DOES conflict
        assert!(antennapod_has_conflicting_feed_guid(
            &[format!("feed-1:{g1}")],
            "feed-1",
            None,
            Some(&format!("feed-1:{g2}")),
        ));
        // - Same synthetic ap-fallback GUID in same feed does NOT conflict
        assert!(!antennapod_has_conflicting_feed_guid(
            &[format!("feed-1:{g1}")],
            "feed-1",
            None,
            Some(&format!("feed-1:{g1}")),
        ));
        // - Real RSS GUID in same feed may match & upgrade a same-feed ap-fallback GUID
        assert!(!antennapod_has_conflicting_feed_guid(
            &[format!("feed-1:{g1}")],
            "feed-1",
            Some("feed-1:real-rss-guid"),
            None,
        ));
        // - Real RSS GUID still conflicts with a different real GUID or cross-feed fallback GUID
        assert!(antennapod_has_conflicting_feed_guid(
            &["feed-1:other-real-guid".to_owned()],
            "feed-1",
            Some("feed-1:real-rss-guid"),
            None,
        ));
        assert!(antennapod_has_conflicting_feed_guid(
            &[format!("feed-2:{g1}")],
            "feed-1",
            Some("feed-1:real-rss-guid"),
            None,
        ));
        // - PeerSync GUID set conflict rules (symmetric fallback <-> real upgrade)
        assert!(!antennapod_feed_guid_sets_conflict(
            &[format!("feed-1:{g1}")],
            &["feed-1:real-rss-guid".to_owned()],
        ));
        assert!(!antennapod_feed_guid_sets_conflict(
            &["feed-1:real-rss-guid".to_owned()],
            &[format!("feed-1:{g1}")],
        ));
        assert!(antennapod_feed_guid_sets_conflict(
            &[format!("feed-1:{g1}")],
            &[format!("feed-1:{g2}")],
        ));
        assert!(antennapod_feed_guid_sets_conflict(
            &[format!("feed-1:{g1}")],
            &["feed-2:real-rss-guid".to_owned()],
        ));
        // - Any GUID from a different feed DOES conflict
        assert!(antennapod_has_conflicting_feed_guid(
            &["feed-2:real-rss-guid".to_owned()],
            "feed-1",
            None,
            Some(&format!("feed-1:{g1}")),
        ));
    }

    #[test]
    fn test_is_plain_sqlite_table_ddl() {
        assert!(is_plain_sqlite_table_ddl("CREATE TABLE Feeds (id INTEGER PRIMARY KEY)"));
        assert!(is_plain_sqlite_table_ddl("  create\n\tTABLE \"Feeds\" (id INT)"));
        assert!(is_plain_sqlite_table_ddl("CREATE\x0BTABLE\x0CFeeds (id INT)"));
        assert!(is_plain_sqlite_table_ddl("CREATE TABLE[Feeds](id INT)"));
        assert!(is_plain_sqlite_table_ddl("CREATE TABLE`Feeds`(id INT)"));
        assert!(is_plain_sqlite_table_ddl("/* note */ CREATE -- line\n TABLE Feeds (id INT)"));

        assert!(!is_plain_sqlite_table_ddl("CREATE\u{00A0}TABLE Feeds (id INT)"));
        assert!(!is_plain_sqlite_table_ddl("CREATE VIRTUAL TABLE Feeds USING fts5(title)"));
        assert!(!is_plain_sqlite_table_ddl(
            "CREATE /* sneak */ VIRTUAL TABLE Feeds USING rtree(id, x0, x1)"
        ));
        assert!(!is_plain_sqlite_table_ddl("CREATE VIEW Feeds AS SELECT 1"));
        assert!(!is_plain_sqlite_table_ddl("CREATE TEMP TABLE Feeds (id INT)"));
        assert!(!is_plain_sqlite_table_ddl("CREATE TABLE_EVIL (id INT)"));
        assert!(!is_plain_sqlite_table_ddl("/* unterminated CREATE TABLE Feeds (id INT)"));
        assert!(!is_plain_sqlite_table_ddl("CREATE TABLE"));
        assert!(!is_plain_sqlite_table_ddl(""));
    }
}
