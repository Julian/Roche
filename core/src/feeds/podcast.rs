use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::url_guard::parse_public_url;

/// Maximum number of structured chapters retained per episode.
pub(super) const MAX_PODCAST_CHAPTERS: usize = 500;
/// Maximum allowed length for MIME type strings stored in podcast episode metadata.
const MAX_MIME_TYPE_LEN: usize = 128;
/// Maximum allowed chapter title length in characters.
const MAX_CHAPTER_TITLE_CHARS: usize = 512;
/// Upper bound on JSON chapter `startTime` seconds (~1 year) to prevent `f64 -> i64` overflow.
const MAX_CHAPTER_START_SECS: f64 = 31_536_000.0;
/// Upper bound on chapter `start_ms` (~1 year).
const MAX_CHAPTER_START_MS: i64 = 31_536_000_000;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PodcastChapter {
    pub title: String,
    pub start_ms: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub link: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub image_url: Option<String>,
}

#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PodcastEpisodeMeta {
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub chapters: Vec<PodcastChapter>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub podcastindex_chapter_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub podcastindex_transcript_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub podcastindex_transcript_type: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub enclosure_mime_type: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub enclosure_file_size: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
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

fn parse_non_negative_u64_digits(s: &str) -> Option<i64> {
    let trimmed = s.trim();
    if trimmed.is_empty() || !trimmed.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    trimmed.parse::<i64>().ok().filter(|&v| v >= 0)
}

fn parse_seconds_and_millis(raw: &str) -> Option<(i64, i64)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    match trimmed.split_once('.') {
        None => Some((parse_non_negative_u64_digits(trimmed)?, 0)),
        Some((sec_part, frac_part)) => {
            if frac_part.is_empty() || !frac_part.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            let secs = parse_non_negative_u64_digits(sec_part)?;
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
    }
}

/// Parses a Podlove Simple Chapters / Normal Play Time (NPT) timestamp into milliseconds.
///
/// Accepts `HH:MM:SS.mmm`, `HH:MM:SS`, `MM:SS.mmm`, `MM:SS`, `SS.mmm`, and `SS`.
#[must_use]
pub(super) fn parse_podlove_timestamp_ms(raw: &str) -> Option<i64> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let parts: Vec<&str> = trimmed.split(':').collect();
    let (total_secs, ms) = match parts.as_slice() {
        [sec_str] => parse_seconds_and_millis(sec_str)?,
        [min_str, sec_str] => {
            let mins = parse_non_negative_u64_digits(min_str)?;
            let (secs, ms) = parse_seconds_and_millis(sec_str)?;
            if secs >= 60 {
                return None;
            }
            (mins.checked_mul(60)?.checked_add(secs)?, ms)
        }
        [hour_str, min_str, sec_str] => {
            let hours = parse_non_negative_u64_digits(hour_str)?;
            let mins = parse_non_negative_u64_digits(min_str)?;
            let (secs, ms) = parse_seconds_and_millis(sec_str)?;
            if mins >= 60 || secs >= 60 {
                return None;
            }
            let h_secs = hours.checked_mul(3_600)?;
            let m_secs = mins.checked_mul(60)?;
            (h_secs.checked_add(m_secs)?.checked_add(secs)?, ms)
        }
        _ => return None,
    };
    total_secs.checked_mul(1_000)?.checked_add(ms)
}

fn sanitize_public_url_opt(raw: Option<&str>) -> Option<String> {
    let trimmed = raw.map(str::trim).filter(|s| !s.is_empty())?;
    parse_public_url(trimmed).ok().map(String::from)
}

fn sanitize_mime_opt(raw: Option<&str>) -> Option<String> {
    let trimmed = raw.map(str::trim).filter(|s| !s.is_empty())?;
    if trimmed.chars().count() > MAX_MIME_TYPE_LEN || trimmed.chars().any(char::is_control) {
        return None;
    }
    Some(trimmed.to_owned())
}

fn sanitize_chapter_title(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.chars().count() <= MAX_CHAPTER_TITLE_CHARS {
        Some(trimmed.to_owned())
    } else {
        Some(trimmed.chars().take(MAX_CHAPTER_TITLE_CHARS).collect())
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

#[derive(Debug, Deserialize)]
struct RawPodcastJsonChaptersDoc {
    #[serde(default)]
    chapters: Vec<RawPodcastJsonChapter>,
}

#[derive(Debug, Deserialize)]
struct RawPodcastJsonChapter {
    #[serde(rename = "startTime")]
    start_time: Option<f64>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    url: Option<String>,
    #[serde(default)]
    img: Option<String>,
    #[serde(default)]
    toc: Option<bool>,
}

/// Parses a Podcasting 2.0 JSON chapters document (`{"chapters": [...]}`), validating URLs via
/// [`parse_public_url`], sorting by `start_ms`, deduplicating, and capping at
/// [`MAX_PODCAST_CHAPTERS`].
#[must_use]
pub fn parse_podcast_json_chapters(raw_json: &str) -> Vec<PodcastChapter> {
    let Ok(doc) = serde_json::from_str::<RawPodcastJsonChaptersDoc>(raw_json) else {
        return Vec::new();
    };
    let parsed: Vec<PodcastChapter> = doc
        .chapters
        .into_iter()
        .filter_map(|raw| {
            if raw.toc == Some(false) {
                return None;
            }
            let secs = raw.start_time?;
            if !secs.is_finite() || secs < 0.0 || secs > MAX_CHAPTER_START_SECS {
                return None;
            }
            #[allow(clippy::cast_possible_truncation)]
            let start_ms = (secs * 1_000.0).round() as i64;
            let title = sanitize_chapter_title(raw.title.as_deref()?)?;
            Some(PodcastChapter {
                title,
                start_ms,
                link: sanitize_public_url_opt(raw.url.as_deref()),
                image_url: sanitize_public_url_opt(raw.img.as_deref()),
            })
        })
        .collect();
    normalize_podcast_chapters(parsed)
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

/// Merges validated podcast episode metadata keys into `existing` without clobbering unrelated
/// keys. Returns `None` when the merged object would be empty.
#[must_use]
pub fn merge_podcast_metadata_json(
    existing: Option<&Value>,
    patch: &PodcastEpisodeMeta,
) -> Option<Value> {
    let mut obj = existing.and_then(Value::as_object).cloned().unwrap_or_default();
    let _ = insert_chapters_if_present(&mut obj, &patch.chapters, true);
    let _ = insert_if_some_str(
        &mut obj,
        "podcastindex_chapter_url",
        sanitize_public_url_opt(patch.podcastindex_chapter_url.as_deref()),
        true,
    );
    let _ = insert_if_some_str(
        &mut obj,
        "podcastindex_transcript_url",
        sanitize_public_url_opt(patch.podcastindex_transcript_url.as_deref()),
        true,
    );
    let _ = insert_if_some_str(
        &mut obj,
        "podcastindex_transcript_type",
        sanitize_mime_opt(patch.podcastindex_transcript_type.as_deref()),
        true,
    );
    let _ = insert_if_some_str(
        &mut obj,
        "enclosure_mime_type",
        sanitize_mime_opt(patch.enclosure_mime_type.as_deref()),
        true,
    );
    let _ = insert_if_some_i64(&mut obj, "enclosure_file_size", patch.enclosure_file_size, true);
    let _ = insert_if_some_str(
        &mut obj,
        "video_url",
        sanitize_public_url_opt(patch.video_url.as_deref()),
        true,
    );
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
    if patch.is_empty() && rotated_video_url.is_none() {
        return None;
    }
    let mut obj = serde_json::from_str::<Value>(existing_json)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let mut changed = false;
    changed |= insert_chapters_if_present(&mut obj, &patch.chapters, false);
    changed |= insert_if_some_str(
        &mut obj,
        "podcastindex_chapter_url",
        sanitize_public_url_opt(patch.podcastindex_chapter_url.as_deref()),
        false,
    );
    changed |= insert_if_some_str(
        &mut obj,
        "podcastindex_transcript_url",
        sanitize_public_url_opt(patch.podcastindex_transcript_url.as_deref()),
        false,
    );
    changed |= insert_if_some_str(
        &mut obj,
        "podcastindex_transcript_type",
        sanitize_mime_opt(patch.podcastindex_transcript_type.as_deref()),
        false,
    );
    changed |= insert_if_some_str(
        &mut obj,
        "enclosure_mime_type",
        sanitize_mime_opt(patch.enclosure_mime_type.as_deref()),
        false,
    );
    changed |=
        insert_if_some_i64(&mut obj, "enclosure_file_size", patch.enclosure_file_size, false);
    if let Some(rotated) = rotated_video_url {
        changed |=
            insert_if_some_str(&mut obj, "video_url", sanitize_public_url_opt(Some(rotated)), true);
    } else {
        changed |= insert_if_some_str(
            &mut obj,
            "video_url",
            sanitize_public_url_opt(patch.video_url.as_deref()),
            false,
        );
    }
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

fn sanitize_url_key(obj: &mut Map<String, Value>, key: &str) {
    if !obj.contains_key(key) {
        return;
    }
    let clean = obj.get(key).and_then(Value::as_str).and_then(|s| sanitize_public_url_opt(Some(s)));
    match clean {
        Some(url) => {
            obj.insert(key.to_owned(), Value::String(url));
        }
        None => {
            obj.remove(key);
        }
    }
}

fn sanitize_mime_key(obj: &mut Map<String, Value>, key: &str) {
    if !obj.contains_key(key) {
        return;
    }
    let clean = obj.get(key).and_then(Value::as_str).and_then(|s| sanitize_mime_opt(Some(s)));
    match clean {
        Some(mime) => {
            obj.insert(key.to_owned(), Value::String(mime));
        }
        None => {
            obj.remove(key);
        }
    }
}

fn sanitize_non_negative_i64_key(obj: &mut Map<String, Value>, key: &str) {
    if !obj.contains_key(key) {
        return;
    }
    let clean = obj.get(key).and_then(Value::as_i64).filter(|&n| n >= 0);
    match clean {
        Some(n) => {
            obj.insert(key.to_owned(), Value::Number(n.into()));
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
    sanitize_url_key(obj, "video_url");
    sanitize_url_key(obj, "podcastindex_chapter_url");
    sanitize_url_key(obj, "podcastindex_transcript_url");
    sanitize_mime_key(obj, "podcastindex_transcript_type");
    sanitize_mime_key(obj, "enclosure_mime_type");
    sanitize_non_negative_i64_key(obj, "enclosure_file_size");
    sanitize_non_negative_i64_key(obj, "played_duration_ms");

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

#[cfg(test)]
#[allow(clippy::unwrap_used)]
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
}
