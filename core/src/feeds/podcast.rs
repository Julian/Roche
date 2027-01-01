use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use super::parse_clock_duration_parts;
use crate::{
    document_meta::collapse_whitespace,
    html::{
        dom::{DomNode, parse_html_fragment},
        policy::{PROSE_CLEAN_CONTENT_TAGS, is_block_tag},
    },
    url_guard::{MAX_SYNC_URL_LEN, parse_public_url},
};

/// Maximum number of structured chapters retained per episode.
pub(super) const MAX_PODCAST_CHAPTERS: usize = 500;
/// Maximum raw JSON chapter elements inspected before sorting and truncating.
const MAX_RAW_JSON_CHAPTERS: usize = 4_096;
/// Maximum byte length accepted for a Podcasting 2.0 JSON chapters document (2 MiB).
const MAX_CHAPTERS_JSON_BYTES: usize = 2 * 1024 * 1024;
/// Maximum allowed length for MIME type strings stored in podcast episode metadata.
const MAX_MIME_TYPE_LEN: usize = 128;
/// Maximum allowed chapter title length in characters.
const MAX_CHAPTER_TITLE_CHARS: usize = 512;
/// Upper bound on JSON chapter `startTime` seconds (~1 year) to prevent `f64 -> i64` overflow.
const MAX_CHAPTER_START_SECS: f64 = 31_536_000.0;
/// Upper bound on chapter `start_ms` (~1 year).
pub const MAX_CHAPTER_START_MS: i64 = 31_536_000_000;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct PodcastChapter {
    pub title: String,
    pub start_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub link: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub image_url: Option<String>,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct PodcastEpisodeMeta {
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub chapters: Vec<PodcastChapter>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub podcastindex_chapter_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub podcastindex_transcript_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub podcastindex_transcript_type: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub enclosure_mime_type: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub enclosure_file_size: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional))]
    pub video_url: Option<String>,
}

impl PodcastEpisodeMeta {
    #[must_use]
    pub const fn is_empty(&self) -> bool {
        self.chapters.is_empty()
            && self.podcastindex_chapter_url.is_none()
            && self.podcastindex_transcript_url.is_none()
            && self.podcastindex_transcript_type.is_none()
            && self.enclosure_mime_type.is_none()
            && self.enclosure_file_size.is_none()
            && self.video_url.is_none()
    }
}

/// Parses a Podlove Simple Chapters / Normal Play Time (NPT) timestamp into milliseconds.
///
/// Accepts `HH:MM:SS.mmm`, `HH:MM:SS`, `MM:SS.mmm`, `MM:SS`, `SS.mmm`, and `SS`, capped at
/// [`MAX_CHAPTER_START_MS`] (~1 year).
#[must_use]
pub(super) fn parse_podlove_timestamp_ms(raw: &str) -> Option<i64> {
    let (total_secs, ms) = parse_clock_duration_parts(raw, true)?;
    let total_ms = total_secs.checked_mul(1_000)?.checked_add(ms)?;
    (0..=MAX_CHAPTER_START_MS).contains(&total_ms).then_some(total_ms)
}

fn sanitize_public_url_opt(raw: Option<&str>) -> Option<String> {
    let trimmed = raw.map(str::trim).filter(|s| !s.is_empty() && s.len() <= MAX_SYNC_URL_LEN)?;
    parse_public_url(trimmed)
        .ok()
        .filter(|u| u.as_str().len() <= MAX_SYNC_URL_LEN)
        .map(String::from)
}

/// Validates and trims a podcast MIME type string, rejecting empty values, control characters,
/// and strings longer than 128 characters.
#[must_use]
pub(super) fn sanitize_mime_opt(raw: Option<&str>) -> Option<String> {
    let trimmed = raw.map(str::trim).filter(|s| !s.is_empty())?;
    if trimmed.chars().count() > MAX_MIME_TYPE_LEN || trimmed.chars().any(char::is_control) {
        return None;
    }
    Some(trimmed.to_owned())
}

fn sanitize_chapter_title(raw: &str) -> Option<String> {
    let clean = crate::math::normalize_plain_text(raw);
    if clean.is_empty() {
        return None;
    }
    if clean.chars().count() <= MAX_CHAPTER_TITLE_CHARS {
        Some(clean)
    } else {
        Some(clean.chars().take(MAX_CHAPTER_TITLE_CHARS).collect())
    }
}

/// Validates, normalizes, sorts by `start_ms`, deduplicates by `start_ms`, and caps chapters at
/// [`MAX_PODCAST_CHAPTERS`].
#[must_use]
pub(super) fn normalize_podcast_chapters(chapters: Vec<PodcastChapter>) -> Vec<PodcastChapter> {
    let mut cleaned: Vec<PodcastChapter> = chapters
        .into_iter()
        .filter_map(|ch| {
            if !(0..=MAX_CHAPTER_START_MS).contains(&ch.start_ms) {
                return None;
            }
            let title = sanitize_chapter_title(&ch.title)?;
            Some(PodcastChapter {
                title,
                start_ms: ch.start_ms,
                link: sanitize_public_url_opt(ch.link.as_deref()),
                image_url: sanitize_public_url_opt(ch.image_url.as_deref()),
            })
        })
        .collect();
    cleaned.sort_by_key(|ch| ch.start_ms);
    cleaned.dedup_by_key(|ch| ch.start_ms);
    cleaned.truncate(MAX_PODCAST_CHAPTERS);
    cleaned
}

/// Parses a Podcasting 2.0 JSON chapters document (`{"chapters": [...]}`).
///
/// Strips an optional leading UTF-8 BOM, enforces a 2 MiB size cap, skips hidden (`toc: false`)
/// and malformed elements, validates `url`/`img` via [`parse_public_url`], sorts ascending by
/// `start_ms`, deduplicates by `start_ms`, and caps at [`MAX_PODCAST_CHAPTERS`].
#[must_use]
pub fn parse_podcast_json_chapters(raw_json: &str) -> Vec<PodcastChapter> {
    let clean = raw_json.strip_prefix('\u{FEFF}').unwrap_or(raw_json).trim();
    if clean.is_empty() || clean.len() > MAX_CHAPTERS_JSON_BYTES {
        return Vec::new();
    }
    let Ok(Value::Object(root)) = serde_json::from_str::<Value>(clean) else {
        return Vec::new();
    };
    let Some(arr) = root.get("chapters").and_then(Value::as_array) else {
        return Vec::new();
    };
    let parsed: Vec<PodcastChapter> = arr
        .iter()
        .take(MAX_RAW_JSON_CHAPTERS)
        .filter_map(|el| {
            let obj = el.as_object()?;
            if obj.get("toc").and_then(Value::as_bool) == Some(false) {
                return None;
            }
            let secs = obj.get("startTime").and_then(Value::as_f64)?;
            if !secs.is_finite() || !(0.0..=MAX_CHAPTER_START_SECS).contains(&secs) {
                return None;
            }
            #[expect(clippy::cast_possible_truncation)]
            let start_ms = ((secs * 1_000.0).round() as i64).max(0);
            let title = obj.get("title").and_then(Value::as_str)?.to_owned();
            Some(PodcastChapter {
                title,
                start_ms,
                link: obj.get("url").and_then(Value::as_str).map(str::to_owned),
                image_url: obj.get("img").and_then(Value::as_str).map(str::to_owned),
            })
        })
        .collect();
    normalize_podcast_chapters(parsed)
}

/// Extracts timestamped chapters from podcast/video episode show notes (HTML or plain text).
///
/// Supports optional leading bullets (`-`, `*`, `•`, `·`), bracketed (`[M:SS]`, `(H:MM:SS)`)
/// and bare (`M:SS`, `H:MM:SS`) leading timestamps, optional separator punctuation, HTML entity
/// decoding, and block/line-break splitting via `html5ever`. Rejects unbracketed clock times
/// (e.g. `10:30 AM meeting`, `2:00 p.m. call`, `9:00am`) while allowing bracketed timestamps
/// (e.g. `[02:00] AM radio`). Sorts ascending by `start_ms`, deduplicates keeping first
/// occurrence, and enforces standard chapter count/length limits via [`normalize_podcast_chapters`].
#[must_use]
pub fn parse_chapters_from_episode_notes(raw_html_or_text: &str) -> Vec<PodcastChapter> {
    if raw_html_or_text.trim().is_empty() {
        return Vec::new();
    }
    let logical_text = show_notes_to_logical_lines(raw_html_or_text);
    let parsed: Vec<PodcastChapter> =
        logical_text.split('\n').filter_map(parse_single_show_notes_chapter_line).collect();
    normalize_podcast_chapters(parsed)
}

fn push_normalized_note_text(raw: &str, out: &mut String) {
    let mut chars = raw.chars().peekable();
    while let Some(ch) = chars.next() {
        match ch {
            '\r' => {
                if chars.peek() == Some(&'\n') {
                    chars.next();
                }
                out.push('\n');
            }
            '\u{00A0}' => out.push(' '),
            other => out.push(other),
        }
    }
}

fn show_notes_to_logical_lines(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    if !raw.contains('<') && !raw.contains('&') {
        push_normalized_note_text(raw, &mut out);
        return out;
    }
    let nodes = parse_html_fragment(raw);
    collect_show_notes_lines(&nodes, &mut out);
    out
}

fn collect_show_notes_lines(nodes: &[DomNode], out: &mut String) {
    for node in nodes {
        match node {
            DomNode::Text(text) => push_normalized_note_text(text, out),
            DomNode::TrustedRawHtml(_) => {}
            DomNode::Element(el) => {
                let tag = el.tag.as_str();
                if PROSE_CLEAN_CONTENT_TAGS.contains(&tag) {
                    continue;
                }
                if tag == "br" {
                    out.push('\n');
                } else if matches!(tag, "td" | "th") {
                    if !out.is_empty() && !out.ends_with(['\n', ' ']) {
                        out.push(' ');
                    }
                    collect_show_notes_lines(&el.children, out);
                    if !out.is_empty() && !out.ends_with(['\n', ' ']) {
                        out.push(' ');
                    }
                } else if is_block_tag(tag) {
                    if !out.is_empty() && !out.ends_with('\n') {
                        out.push('\n');
                    }
                    collect_show_notes_lines(&el.children, out);
                    if !out.is_empty() && !out.ends_with('\n') {
                        out.push('\n');
                    }
                } else {
                    collect_show_notes_lines(&el.children, out);
                }
            }
        }
    }
}

fn parse_single_show_notes_chapter_line(line: &str) -> Option<PodcastChapter> {
    let mut s = line.trim();
    if s.is_empty() {
        return None;
    }
    if let Some(first) = s.chars().next()
        && matches!(first, '-' | '*' | '•' | '·')
    {
        let after_bullet = &s[first.len_utf8()..];
        if after_bullet.chars().next().is_some_and(char::is_whitespace) {
            s = after_bullet.trim_start();
        }
    }

    let (ts_str, rest, bracketed) = if let Some(after_open) = s.strip_prefix('[') {
        let close = after_open.find(']')?;
        (&after_open[..close], &after_open[close + 1..], true)
    } else if let Some(after_open) = s.strip_prefix('(') {
        let close = after_open.find(')')?;
        (&after_open[..close], &after_open[close + 1..], true)
    } else {
        let scan_len = s.bytes().take_while(|&b| b.is_ascii_digit() || b == b':').count();
        if scan_len == 0 {
            return None;
        }
        let (mut raw_ts, mut tail) = s.split_at(scan_len);
        if let Some(stripped) = raw_ts.strip_suffix(':') {
            raw_ts = stripped;
            tail = &s[raw_ts.len()..];
        }
        (raw_ts, tail, false)
    };

    if !bracketed {
        let first = rest.chars().next()?;
        let valid_boundary = first.is_whitespace()
            || matches!(first, '-' | '–' | '—' | '|' | '·')
            || (first == ':' && rest.as_bytes().get(1).is_none_or(|b| !b.is_ascii_digit()));
        if !valid_boundary {
            return None;
        }
    }

    let raw_rest = rest.trim_start();
    if !bracketed && has_clock_meridiem_prefix(raw_rest) {
        return None;
    }

    let start_ms = parse_show_notes_timestamp_ms(ts_str)?;
    let cleaned_start = raw_rest.trim_start_matches(|ch: char| {
        ch.is_whitespace() || matches!(ch, '-' | '–' | '—' | ':' | '|' | '•' | '·' | '*')
    });
    let title = collapse_whitespace(cleaned_start);
    if title.is_empty() || !title.chars().any(char::is_alphanumeric) {
        return None;
    }
    Some(PodcastChapter { title, start_ms, link: None, image_url: None })
}

fn has_clock_meridiem_prefix(s: &str) -> bool {
    let bytes = s.as_bytes();
    let Some(&first) = bytes.first() else {
        return false;
    };
    if !first.eq_ignore_ascii_case(&b'a') && !first.eq_ignore_ascii_case(&b'p') {
        return false;
    }
    let mut pos = 1usize;
    if bytes.get(pos) == Some(&b'.') {
        pos += 1;
    }
    if bytes.get(pos).is_none_or(|b| !b.eq_ignore_ascii_case(&b'm')) {
        return false;
    }
    pos += 1;
    if bytes.get(pos) == Some(&b'.') {
        pos += 1;
    }
    s.get(pos..).and_then(|tail| tail.chars().next()).is_none_or(|next| !next.is_alphanumeric())
}

fn parse_show_notes_timestamp_ms(raw: &str) -> Option<i64> {
    let mut parts = raw.split(':');
    let p1 = parts.next()?;
    let p2 = parts.next()?;
    let p3 = parts.next();
    if parts.next().is_some() {
        return None;
    }
    if !(1..=3).contains(&p1.len()) || !p1.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    if p2.len() != 2 || !p2.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let total_secs: i64 = match p3 {
        None => {
            let mins: i64 = p1.parse().ok()?;
            let secs: i64 = p2.parse().ok()?;
            if secs >= 60 {
                return None;
            }
            mins.checked_mul(60)?.checked_add(secs)?
        }
        Some(s3) => {
            if s3.len() != 2 || !s3.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            let hrs: i64 = p1.parse().ok()?;
            let mins: i64 = p2.parse().ok()?;
            let secs: i64 = s3.parse().ok()?;
            if mins >= 60 || secs >= 60 {
                return None;
            }
            hrs.checked_mul(3_600)?.checked_add(mins.checked_mul(60)?)?.checked_add(secs)?
        }
    };
    let start_ms = total_secs.checked_mul(1_000)?;
    (0..=MAX_CHAPTER_START_MS).contains(&start_ms).then_some(start_ms)
}

fn insert_if_some_str(
    obj: &mut Map<String, Value>,
    key: &str,
    val: Option<String>,
    overwrite: bool,
) -> bool {
    let Some(v) = val else {
        return false;
    };
    let should_write =
        overwrite || obj.get(key).and_then(Value::as_str).map(str::trim).is_none_or(str::is_empty);
    if !should_write {
        return false;
    }
    let next = Value::String(v);
    if obj.get(key) == Some(&next) {
        return false;
    }
    obj.insert(key.to_owned(), next);
    true
}

fn insert_if_some_i64(
    obj: &mut Map<String, Value>,
    key: &str,
    val: Option<i64>,
    overwrite: bool,
) -> bool {
    let Some(v) = val.filter(|&n| n > 0) else {
        return false;
    };
    let should_write = overwrite || obj.get(key).and_then(Value::as_i64).is_none_or(|n| n <= 0);
    if !should_write {
        return false;
    }
    let next = Value::Number(v.into());
    if obj.get(key) == Some(&next) {
        return false;
    }
    obj.insert(key.to_owned(), next);
    true
}

fn insert_if_some_non_neg_i64(
    obj: &mut Map<String, Value>,
    key: &str,
    val: Option<i64>,
    overwrite: bool,
) -> bool {
    let Some(v) = val.filter(|&n| n >= 0) else {
        return false;
    };
    let should_write = overwrite || obj.get(key).and_then(Value::as_i64).is_none_or(|n| n < 0);
    if !should_write {
        return false;
    }
    let next = Value::Number(v.into());
    if obj.get(key) == Some(&next) {
        return false;
    }
    obj.insert(key.to_owned(), next);
    true
}

fn insert_chapters_if_present(
    obj: &mut Map<String, Value>,
    chapters: &[PodcastChapter],
    overwrite: bool,
) -> bool {
    let normalized = normalize_podcast_chapters(chapters.to_vec());
    if normalized.is_empty() {
        return false;
    }
    let has_existing = obj.get("chapters").and_then(Value::as_array).is_some_and(|a| !a.is_empty());
    if !overwrite && has_existing {
        return false;
    }
    let Ok(next) = serde_json::to_value(&normalized) else {
        return false;
    };
    if obj.get("chapters") == Some(&next) {
        return false;
    }
    obj.insert("chapters".to_owned(), next);
    true
}

fn apply_podcast_metadata_patch(
    obj: &mut Map<String, Value>,
    patch: &PodcastEpisodeMeta,
    played_duration_ms: Option<i64>,
    overwrite: bool,
    rotated_video_url: Option<&str>,
) -> bool {
    let mut changed = false;
    changed |= insert_chapters_if_present(obj, &patch.chapters, overwrite);
    changed |= insert_if_some_str(
        obj,
        "podcastindex_chapter_url",
        sanitize_public_url_opt(patch.podcastindex_chapter_url.as_deref()),
        overwrite,
    );
    changed |= insert_if_some_str(
        obj,
        "podcastindex_transcript_url",
        sanitize_public_url_opt(patch.podcastindex_transcript_url.as_deref()),
        overwrite,
    );
    let has_transcript_url = obj
        .get("podcastindex_transcript_url")
        .and_then(Value::as_str)
        .is_some_and(|s| !s.trim().is_empty());
    if has_transcript_url {
        changed |= insert_if_some_str(
            obj,
            "podcastindex_transcript_type",
            sanitize_mime_opt(patch.podcastindex_transcript_type.as_deref()),
            overwrite,
        );
    }
    changed |= insert_if_some_non_neg_i64(obj, "played_duration_ms", played_duration_ms, overwrite);
    changed |= insert_if_some_str(
        obj,
        "enclosure_mime_type",
        sanitize_mime_opt(patch.enclosure_mime_type.as_deref()),
        overwrite,
    );
    changed |= insert_if_some_i64(obj, "enclosure_file_size", patch.enclosure_file_size, overwrite);
    if let Some(rotated) = rotated_video_url {
        changed |=
            insert_if_some_str(obj, "video_url", sanitize_public_url_opt(Some(rotated)), true);
    } else {
        changed |= insert_if_some_str(
            obj,
            "video_url",
            sanitize_public_url_opt(patch.video_url.as_deref()),
            overwrite,
        );
    }
    changed
}

/// Merges validated podcast episode metadata keys into `existing` without clobbering unrelated
/// keys. Returns `None` when the merged object would be empty.
#[must_use]
pub fn merge_podcast_metadata_json(
    existing: Option<&Value>,
    patch: &PodcastEpisodeMeta,
) -> Option<Value> {
    merge_podcast_metadata_json_with_progress(existing, patch, None)
}

/// Like [`merge_podcast_metadata_json`], additionally accepting an optional `played_duration_ms`
/// field. Returns `None` when the merged object would be empty.
#[must_use]
pub(super) fn merge_podcast_metadata_json_with_progress(
    existing: Option<&Value>,
    patch: &PodcastEpisodeMeta,
    played_duration_ms: Option<i64>,
) -> Option<Value> {
    let mut obj = existing.and_then(Value::as_object).cloned().unwrap_or_default();
    if !patch.is_empty() || played_duration_ms.is_some() {
        let _ = apply_podcast_metadata_patch(&mut obj, patch, played_duration_ms, true, None);
    }
    (!obj.is_empty()).then_some(Value::Object(obj))
}

/// Backfills missing podcast metadata keys into `existing_json` without clobbering existing fields
/// or unrelated keys.
///
/// When `rotated_video_url` is `Some`, updates `"video_url"` even if already set (for DAI
/// enclosure rotation). Returns `Some(updated_json)` only when a key actually changed.
#[must_use]
pub fn backfill_podcast_metadata_json(
    existing_json: &str,
    patch: &PodcastEpisodeMeta,
    rotated_video_url: Option<&str>,
) -> Option<String> {
    backfill_podcast_metadata_json_with_progress(existing_json, patch, None, rotated_video_url)
}

/// Like [`backfill_podcast_metadata_json`], additionally accepting an optional `played_duration_ms`
/// field to fill when absent.
#[must_use]
pub fn backfill_podcast_metadata_json_with_progress(
    existing_json: &str,
    patch: &PodcastEpisodeMeta,
    played_duration_ms: Option<i64>,
    rotated_video_url: Option<&str>,
) -> Option<String> {
    if patch.is_empty() && played_duration_ms.is_none() && rotated_video_url.is_none() {
        return None;
    }
    let mut obj = serde_json::from_str::<Value>(existing_json)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let changed =
        apply_podcast_metadata_patch(&mut obj, patch, played_duration_ms, false, rotated_video_url);
    changed.then(|| Value::Object(obj).to_string())
}

/// Extracts structured podcast metadata (chapters, transcript/chapter links, enclosure details,
/// video URL) from a parsed `entries.metadata_json` JSON value.
#[must_use]
pub fn extract_podcast_metadata_from_value(val: Option<&Value>) -> PodcastEpisodeMeta {
    let Some(obj) = val.and_then(Value::as_object) else {
        return PodcastEpisodeMeta::default();
    };
    let chapters = obj
        .get("chapters")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|el| serde_json::from_value::<PodcastChapter>(el.clone()).ok())
                .collect::<Vec<_>>()
        })
        .map_or_default(normalize_podcast_chapters);
    PodcastEpisodeMeta {
        chapters,
        podcastindex_chapter_url: sanitize_public_url_opt(
            obj.get("podcastindex_chapter_url").and_then(Value::as_str),
        ),
        podcastindex_transcript_url: sanitize_public_url_opt(
            obj.get("podcastindex_transcript_url").and_then(Value::as_str),
        ),
        podcastindex_transcript_type: sanitize_mime_opt(
            obj.get("podcastindex_transcript_type").and_then(Value::as_str),
        ),
        enclosure_mime_type: sanitize_mime_opt(
            obj.get("enclosure_mime_type").and_then(Value::as_str),
        ),
        enclosure_file_size: obj
            .get("enclosure_file_size")
            .and_then(Value::as_i64)
            .filter(|&n| n > 0),
        video_url: sanitize_public_url_opt(obj.get("video_url").and_then(Value::as_str)),
    }
}

/// Extracts structured podcast metadata from a raw `entries.metadata_json` JSON string.
///
/// Returns [`PodcastEpisodeMeta::default`] when `raw_json` is blank or malformed JSON.
#[must_use]
pub fn extract_podcast_metadata_from_json_str(raw_json: &str) -> PodcastEpisodeMeta {
    let Ok(val) = serde_json::from_str::<Value>(raw_json) else {
        return PodcastEpisodeMeta::default();
    };
    extract_podcast_metadata_from_value(Some(&val))
}

fn sanitize_json_key(
    obj: &mut Map<String, Value>,
    key: &str,
    clean: impl FnOnce(&Value) -> Option<Value>,
) {
    let Some(val) = obj.get(key) else {
        return;
    };
    match clean(val) {
        Some(sanitized) => {
            obj.insert(key.to_owned(), sanitized);
        }
        None => {
            obj.remove(key);
        }
    }
}

/// Sanitizes podcast metadata keys inside `entries.metadata_json` in place.
///
/// Strips disallowed/private/non-HTTP(S) URLs, malformed chapters, control-character MIME strings,
/// and negative/non-integer sizes or durations while leaving unrelated keys untouched.
pub fn sanitize_entry_metadata_podcast_fields(val: &mut Value) {
    let Some(obj) = val.as_object_mut() else {
        return;
    };
    let clean_url = |v: &Value| sanitize_public_url_opt(v.as_str()).map(Value::String);
    let clean_mime = |v: &Value| sanitize_mime_opt(v.as_str()).map(Value::String);
    let clean_non_neg_i64 =
        |v: &Value| v.as_i64().filter(|&n| n >= 0).map(|n| Value::Number(n.into()));

    let had_transcript_url = obj.contains_key("podcastindex_transcript_url");
    for key in ["video_url", "podcastindex_chapter_url", "podcastindex_transcript_url"] {
        sanitize_json_key(obj, key, clean_url);
    }
    if had_transcript_url && !obj.contains_key("podcastindex_transcript_url") {
        obj.remove("podcastindex_transcript_type");
    }
    for key in ["podcastindex_transcript_type", "enclosure_mime_type"] {
        sanitize_json_key(obj, key, clean_mime);
    }
    for key in ["enclosure_file_size", "played_duration_ms"] {
        sanitize_json_key(obj, key, clean_non_neg_i64);
    }

    if obj.contains_key("chapters") {
        let normalized = obj
            .get("chapters")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(|el| serde_json::from_value::<PodcastChapter>(el.clone()).ok())
                    .collect::<Vec<_>>()
            })
            .map_or_default(normalize_podcast_chapters);
        if normalized.is_empty() {
            obj.remove("chapters");
        } else if let Ok(serialized) = serde_json::to_value(&normalized) {
            obj.insert("chapters".to_owned(), serialized);
        } else {
            obj.remove("chapters");
        }
    }
}

/// Parses `raw_json` as a JSON object, sanitizes podcast metadata fields in place via
/// [`sanitize_entry_metadata_podcast_fields`], and returns the serialized JSON string.
///
/// Returns `None` if `raw_json` is blank, malformed JSON, or not a JSON object.
#[must_use]
pub fn sanitize_entry_metadata_podcast_json_str(raw_json: &str) -> Option<String> {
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

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_podlove_timestamp_ms_formats() {
        assert_eq!(parse_podlove_timestamp_ms("00:00:00.000"), Some(0));
        assert_eq!(parse_podlove_timestamp_ms("00:00:00"), Some(0));
        assert_eq!(parse_podlove_timestamp_ms("01:02:03.456"), Some(3_723_456));
        assert_eq!(parse_podlove_timestamp_ms("01:02:03.5"), Some(3_723_500));
        assert_eq!(parse_podlove_timestamp_ms("01:02:03.05"), Some(3_723_050));
        assert_eq!(parse_podlove_timestamp_ms("01:02:03"), Some(3_723_000));
        assert_eq!(parse_podlove_timestamp_ms("12:34.500"), Some(754_500));
        assert_eq!(parse_podlove_timestamp_ms("12:34"), Some(754_000));
        assert_eq!(parse_podlove_timestamp_ms("90:05"), Some(5_405_000));
        assert_eq!(parse_podlove_timestamp_ms("45.25"), Some(45_250));
        assert_eq!(parse_podlove_timestamp_ms("45"), Some(45_000));
        assert_eq!(parse_podlove_timestamp_ms("  00:10:00  "), Some(600_000));

        for invalid in
            ["", "   ", "-5", "00:-1:00", "01:60:00", "01:00:60", "1:2:3:4", "abc", "12."]
        {
            assert_eq!(parse_podlove_timestamp_ms(invalid), None, "invalid={invalid}");
        }
    }

    #[test]
    fn test_parse_podcast_json_chapters_validates_sorts_dedupes_and_caps() {
        let raw = r#"{
            "version": "1.2.0",
            "chapters": [
                {"startTime": 120.5, "title": "  Main Topic  ", "url": "https://example.com/topic", "img": "https://cdn.example.com/topic.jpg"},
                {"startTime": 0, "title": "Intro", "url": "http://127.0.0.1/ssrf", "img": "javascript:alert(1)"},
                {"startTime": 120.5, "title": "Duplicate Timestamp"},
                {"startTime": 60, "title": "Hidden Ad", "toc": false},
                {"startTime": -5, "title": "Negative"},
                {"startTime": 10, "title": "   "}
            ]
        }"#;

        let chapters = parse_podcast_json_chapters(raw);
        assert_eq!(
            chapters,
            vec![
                PodcastChapter {
                    title: "Intro".to_owned(),
                    start_ms: 0,
                    link: None,
                    image_url: None,
                },
                PodcastChapter {
                    title: "Main Topic".to_owned(),
                    start_ms: 120_500,
                    link: Some("https://example.com/topic".to_owned()),
                    image_url: Some("https://cdn.example.com/topic.jpg".to_owned()),
                },
            ]
        );

        // Cap at MAX_PODCAST_CHAPTERS
        let many: Vec<PodcastChapter> = (0..600)
            .map(|i| PodcastChapter {
                title: format!("Chapter {i}"),
                start_ms: i64::from(i) * 1_000,
                link: None,
                image_url: None,
            })
            .collect();
        let normalized = normalize_podcast_chapters(many);
        assert_eq!(normalized.len(), MAX_PODCAST_CHAPTERS);
    }

    #[test]
    fn test_merge_and_backfill_podcast_metadata_json_preserves_unrelated_keys() {
        let existing = serde_json::json!({
            "edited_hlc": "001700000000000-0001-peer",
            "discussions": [{"source": "hacker_news", "url": "https://news.ycombinator.com/item?id=1"}]
        });
        let patch = PodcastEpisodeMeta {
            chapters: vec![PodcastChapter {
                title: "Intro".to_owned(),
                start_ms: 0,
                link: Some("https://example.com/intro".to_owned()),
                image_url: None,
            }],
            podcastindex_chapter_url: Some("https://example.com/chapters.json".to_owned()),
            podcastindex_transcript_url: Some("https://example.com/transcript.vtt".to_owned()),
            podcastindex_transcript_type: Some("text/vtt".to_owned()),
            enclosure_mime_type: Some("audio/mpeg".to_owned()),
            enclosure_file_size: Some(42_000_000),
            video_url: Some("http://127.0.0.1/blocked.mp4".to_owned()),
        };

        let merged = merge_podcast_metadata_json(Some(&existing), &patch).unwrap();
        assert_eq!(merged["edited_hlc"], "001700000000000-0001-peer");
        assert!(merged["discussions"].is_array());
        assert_eq!(merged["chapters"][0]["title"], "Intro");
        assert_eq!(merged["podcastindex_chapter_url"], "https://example.com/chapters.json");
        assert_eq!(merged["podcastindex_transcript_url"], "https://example.com/transcript.vtt");
        assert_eq!(merged["podcastindex_transcript_type"], "text/vtt");
        assert_eq!(merged["enclosure_mime_type"], "audio/mpeg");
        assert_eq!(merged["enclosure_file_size"], 42_000_000);
        assert!(merged.get("video_url").is_none(), "SSRF video_url must be dropped");

        // Backfill does not clobber already-populated keys, returns None when unchanged
        let merged_str = merged.to_string();
        let no_change = backfill_podcast_metadata_json(&merged_str, &patch, None);
        assert!(no_change.is_none());

        // Backfill updates video_url on explicit DAI rotation
        let rotated = backfill_podcast_metadata_json(
            &merged_str,
            &PodcastEpisodeMeta::default(),
            Some("https://cdn.example.com/ep1-v2.mp4"),
        )
        .unwrap();
        let parsed: Value = serde_json::from_str(&rotated).unwrap();
        assert_eq!(parsed["video_url"], "https://cdn.example.com/ep1-v2.mp4");
        assert_eq!(parsed["edited_hlc"], "001700000000000-0001-peer");
    }

    #[test]
    fn test_sanitize_entry_metadata_podcast_fields_strips_ssrf_and_invalid_values() {
        let mut meta = serde_json::json!({
            "edited_hlc": "001700000000000-0001-peer",
            "video_url": "http://127.0.0.1/private.mp4",
            "podcastindex_chapter_url": "javascript:alert(1)",
            "podcastindex_transcript_url": "https://cdn.example.com/ep.vtt",
            "podcastindex_transcript_type": "text/vtt\r\nX-Injected: 1",
            "enclosure_mime_type": "  audio/mpeg  ",
            "enclosure_file_size": -42,
            "played_duration_ms": 12345,
            "chapters": [
                {"title": "Bad Negative", "start_ms": -100},
                {"title": "Good", "start_ms": 5000, "link": "http://169.254.169.254/latest", "image_url": "https://cdn.example.com/img.png"},
                {"title": "Overflow", "start_ms": 99_999_999_999_i64}
            ]
        });

        sanitize_entry_metadata_podcast_fields(&mut meta);
        assert_eq!(meta["edited_hlc"], "001700000000000-0001-peer");
        assert!(meta.get("video_url").is_none());
        assert!(meta.get("podcastindex_chapter_url").is_none());
        assert_eq!(meta["podcastindex_transcript_url"], "https://cdn.example.com/ep.vtt");
        assert!(meta.get("podcastindex_transcript_type").is_none());
        assert_eq!(meta["enclosure_mime_type"], "audio/mpeg");
        assert!(meta.get("enclosure_file_size").is_none());
        assert_eq!(meta["played_duration_ms"], 12345);
        let chapters = meta["chapters"].as_array().unwrap();
        assert_eq!(chapters.len(), 1);
        assert_eq!(chapters[0]["title"], "Good");
        assert!(chapters[0].get("link").is_none());
        assert_eq!(chapters[0]["image_url"], "https://cdn.example.com/img.png");
    }

    #[test]
    fn test_podlove_one_year_cap_resilient_json_chapters_and_transcript_type_cleanup() {
        assert_eq!(parse_podlove_timestamp_ms("31536000"), Some(MAX_CHAPTER_START_MS));
        assert_eq!(parse_podlove_timestamp_ms("31536001"), None);
        assert_eq!(parse_podlove_timestamp_ms("9999999999999999999"), None);
        assert_eq!(parse_podlove_timestamp_ms("999999999999:00:00"), None);

        let long_title = "a".repeat(MAX_CHAPTER_TITLE_CHARS + 50);
        let mut raw_chapters = Vec::with_capacity(MAX_PODCAST_CHAPTERS + 10);
        raw_chapters.push(PodcastChapter {
            title: long_title,
            start_ms: 0,
            link: None,
            image_url: None,
        });
        raw_chapters.push(PodcastChapter {
            title: "Duplicate start".into(),
            start_ms: 0,
            link: None,
            image_url: None,
        });
        for idx in 1..=(MAX_PODCAST_CHAPTERS + 5) {
            let start_ms = i64::try_from(idx).unwrap() * 1_000;
            raw_chapters.push(PodcastChapter {
                title: format!("Chapter {idx}"),
                start_ms,
                link: None,
                image_url: None,
            });
        }
        let normalized = normalize_podcast_chapters(raw_chapters);
        assert_eq!(normalized.len(), MAX_PODCAST_CHAPTERS);
        assert_eq!(normalized[0].title.chars().count(), MAX_CHAPTER_TITLE_CHARS);
        assert_eq!(normalized[1].start_ms, 1_000);

        let mixed = r#"{"chapters":[
            {"startTime": "not-a-number", "title": "Malformed"},
            {"startTime": 15, "title": "Valid Chapter"}
        ]}"#;
        let parsed = parse_podcast_json_chapters(mixed);
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].title, "Valid Chapter");

        let mut val: Value = serde_json::from_str(
            r#"{"podcastindex_transcript_url":"javascript:alert(1)","podcastindex_transcript_type":"text/vtt","other":"ok"}"#,
        )
        .unwrap();
        sanitize_entry_metadata_podcast_fields(&mut val);
        assert!(val.get("podcastindex_transcript_url").is_none());
        assert!(val.get("podcastindex_transcript_type").is_none());
        assert_eq!(val["other"], "ok");
    }

    #[test]
    fn test_parse_chapters_from_episode_notes_plain_text_bullets_meridiems_and_brackets() {
        // Covers Android PodcastMetadataAndChaptersTest + Web chapters.test.ts plain-text vectors.
        let notes = [
            "Welcome to the show!",
            "00:00 Introduction",
            "[12:34] Main Topic & Discussion",
            "1:02:03 - Closing Thoughts",
            "(15:00) Sponsor Break",
            "- 05:30 — News Roundup",
            "* 105:00 Extended Q&A",
            "• 01:00:00 Hour Mark",
            "· 02:30 · Dot Bullet",
            "10:30 AM Live Q&A announcement",
            "2:15 p.m. Afternoon Session",
            "9:00am Standup",
            "9:00 a.m. Morning Briefing",
            "[02:00] AM Radio History",
            "00:30 America's Economy",
            "99:75 Invalid seconds",
            "04:00 ---",
            "[03:00) Mismatched brackets",
            "12:34:56:78 Four parts",
        ]
        .join("\r\n");

        let chapters = parse_chapters_from_episode_notes(&notes);
        let pairs: Vec<(i64, &str)> =
            chapters.iter().map(|c| (c.start_ms, c.title.as_str())).collect();
        assert_eq!(
            pairs,
            vec![
                (0, "Introduction"),
                (30_000, "America's Economy"),
                (120_000, "AM Radio History"),
                (150_000, "Dot Bullet"),
                (330_000, "News Roundup"),
                (754_000, "Main Topic & Discussion"),
                (900_000, "Sponsor Break"),
                (3_600_000, "Hour Mark"),
                (3_723_000, "Closing Thoughts"),
                (6_300_000, "Extended Q&A"),
            ]
        );
    }

    #[test]
    fn test_parse_chapters_from_episode_notes_html_entities_tables_scripts_and_dedup() {
        let html = r##"
            <script>00:01 Evil Script Chapter</script>
            <style>00:02 Fake Style Chapter</style>
            <template><p>00:03 Template Noise</p></template>
            <p>Episode topics:</p>
            <ul>
              <li><a href="#t=0">00:00</a> Intro &amp; Setup</li>
              <li>[08:15] Rust &amp; Svelte &#39;26</li>
              <li>01:10:05 | Wrap-up</li>
            </ul>
            <p>00:00 Duplicate intro line<br/>14:20: Extra&nbsp;Notes</p>
            <p>05:30 Bob&#39;s &quot;Big&quot; Idea &mdash; Deep Dive</p>
            <table><tr><td>20:00</td><td>Table Row Topic</td></tr></table>
        "##;

        let chapters = parse_chapters_from_episode_notes(html);
        let pairs: Vec<(i64, &str)> =
            chapters.iter().map(|c| (c.start_ms, c.title.as_str())).collect();
        assert_eq!(
            pairs,
            vec![
                (0, "Intro & Setup"),
                (330_000, "Bob's \"Big\" Idea — Deep Dive"),
                (495_000, "Rust & Svelte '26"),
                (860_000, "Extra Notes"),
                (1_200_000, "Table Row Topic"),
                (4_205_000, "Wrap-up"),
            ]
        );

        assert_eq!(parse_chapters_from_episode_notes(""), Vec::new());
        assert_eq!(
            parse_chapters_from_episode_notes("<p>Just regular show notes without chapters.</p>"),
            Vec::new()
        );

        // JSON chapter titles strip HTML and decode entities cleanly.
        let json_chapters = parse_podcast_json_chapters(
            r#"{"version":"1.2.0","chapters":[{"startTime":0,"title":"<i>Nature</i> &mdash; Intro"}]}"#,
        );
        assert_eq!(json_chapters.len(), 1);
        assert_eq!(json_chapters[0].title, "Nature — Intro");
    }

    #[test]
    fn test_podcast_metadata_json_str_helpers_handle_valid_blank_malformed_and_non_object() {
        let valid = r#"{"chapters":[{"title":"Intro","start_ms":0}],"enclosure_mime_type":"audio/mpeg","podcastindex_transcript_url":"http://127.0.0.1/bad.vtt","podcastindex_transcript_type":"text/vtt","keep":1}"#;
        let extracted = extract_podcast_metadata_from_json_str(valid);
        assert_eq!(extracted.chapters.len(), 1);
        assert_eq!(extracted.chapters[0].title, "Intro");
        assert_eq!(extracted.enclosure_mime_type.as_deref(), Some("audio/mpeg"));
        assert_eq!(extracted.podcastindex_transcript_url, None);

        let sanitized_str = sanitize_entry_metadata_podcast_json_str(valid).unwrap();
        let sanitized: Value = serde_json::from_str(&sanitized_str).unwrap();
        assert_eq!(sanitized["keep"], 1);
        assert_eq!(sanitized["enclosure_mime_type"], "audio/mpeg");
        assert!(sanitized.get("podcastindex_transcript_url").is_none());
        assert!(sanitized.get("podcastindex_transcript_type").is_none());

        for invalid in ["", "   ", "{not json", "[]", "null", "42", "\"text\""] {
            assert_eq!(
                extract_podcast_metadata_from_json_str(invalid),
                PodcastEpisodeMeta::default(),
                "expected default for {invalid:?}"
            );
            assert_eq!(
                sanitize_entry_metadata_podcast_json_str(invalid),
                None,
                "expected None for {invalid:?}"
            );
        }
    }

    #[test]
    fn test_parse_podcast_json_chapters_hardening_edge_cases() {
        use std::fmt::Write as _;

        // BOM prefix, unsorted, -0.0, fractional rounding, toc: true/false/omitted, SSRF urls, non-object elements
        let bom_doc = "\u{FEFF}{
            \"version\": \"1.2.0\",
            \"chapters\": [
                null,
                42,
                \"bad\",
                {\"startTime\": 90.125, \"title\": \"Third\", \"toc\": true, \"url\": \"https://example.com/3\", \"img\": \"https://cdn.example.com/3.webp\"},
                {\"startTime\": -0.0, \"title\": \"Zero\", \"url\": \"http://100.64.0.1/tailnet\", \"img\": \"https://user:pass@cdn.example.com/x.jpg\"},
                {\"startTime\": 45.0, \"title\": \"Hidden Sponsor\", \"toc\": false},
                {\"startTime\": 31536001, \"title\": \"Over One Year\"},
                {\"startTime\": 1e200, \"title\": \"Huge Float\"},
                {\"startTime\": -0.001, \"title\": \"Slightly Negative\"},
                {\"startTime\": 10, \"title\": \"\"},
                {\"startTime\": 10},
                {\"startTime\": 12.3456, \"title\": \"Second\"}
            ]
        }";
        let parsed = parse_podcast_json_chapters(bom_doc);
        assert_eq!(
            parsed,
            vec![
                PodcastChapter {
                    title: "Zero".to_owned(),
                    start_ms: 0,
                    link: None,
                    image_url: None,
                },
                PodcastChapter {
                    title: "Second".to_owned(),
                    start_ms: 12_346,
                    link: None,
                    image_url: None,
                },
                PodcastChapter {
                    title: "Third".to_owned(),
                    start_ms: 90_125,
                    link: Some("https://example.com/3".to_owned()),
                    image_url: Some("https://cdn.example.com/3.webp".to_owned()),
                },
            ]
        );

        // Overlong URLs (> MAX_SYNC_URL_LEN) are stripped while preserving the chapter itself
        let overlong_url = format!("https://example.com/{}", "a".repeat(MAX_SYNC_URL_LEN));
        let overlong_doc = format!(
            r#"{{"version":"1.2.0","chapters":[{{"startTime":5,"title":"Keep Me","url":"{overlong_url}","img":"{overlong_url}"}}]}}"#
        );
        let overlong_parsed = parse_podcast_json_chapters(&overlong_doc);
        assert_eq!(overlong_parsed.len(), 1);
        assert_eq!(overlong_parsed[0].title, "Keep Me");
        assert_eq!(overlong_parsed[0].link, None);
        assert_eq!(overlong_parsed[0].image_url, None);

        // Invalid / non-object / missing chapters / malformed JSON returns empty Vec
        for bad in [
            "",
            "   ",
            "[]",
            "null",
            "{\"version\":\"1.2.0\"}",
            "{\"chapters\":\"not-array\"}",
            "{invalid",
        ] {
            assert_eq!(parse_podcast_json_chapters(bad), Vec::new(), "bad={bad:?}");
        }

        // Caps chapters at MAX_PODCAST_CHAPTERS (500) even when >500 unsorted chapters are supplied
        let mut big = String::from(r#"{"version":"1.2.0","chapters":["#);
        for i in (0..650).rev() {
            if i != 649 {
                big.push(',');
            }
            let _ = write!(big, r#"{{"startTime":{i},"title":"Ch {i}"}}"#);
        }
        big.push_str("]}");
        let capped = parse_podcast_json_chapters(&big);
        assert_eq!(capped.len(), MAX_PODCAST_CHAPTERS);
        assert_eq!(capped[0].start_ms, 0);
        assert_eq!(capped[499].start_ms, 499_000);
    }
}
