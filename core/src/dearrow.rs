//! Pure `DeArrow` branding parser, privacy-preserving hash-prefix helpers,
//! thumbnail URL builder, and fallback clickbait title formatter.
//!
//! Shared across `roche-server` and Android (`roche-core-ffi`) so title
//! cleanup, vote/lock selection, and thumbnail URL construction behave
//! identically everywhere.

use std::collections::HashMap;

use serde::{Deserialize, Deserializer, Serialize};
use sha2::{Digest, Sha256};
use url::Url;

use crate::media_urls::{
    is_youtu_be_host, is_youtube_nocookie_host, is_youtube_web_host, youtube_thumbnail_url,
};

/// Canonical `YouTube` video ID length accepted by `DeArrow` APIs.
pub const DEARROW_VIDEO_ID_LEN: usize = 11;

/// Number of lowercase SHA-256 hex characters sent to `/api/branding/{prefix}`.
pub const DEARROW_HASH_PREFIX_LEN: usize = 4;

/// Maximum number of video IDs accepted in one server batch request.
pub const MAX_DEARROW_BATCH_VIDEO_IDS: usize = 100;

/// Public `DeArrow` / `SponsorBlock` hash-prefix branding endpoint base URL.
pub const DEARROW_BRANDING_API_BASE: &str = "https://sponsor.ajay.app/api/branding";

/// Public `DeArrow` thumbnail frame service endpoint URL.
pub const DEARROW_THUMBNAIL_API_BASE: &str = "https://dearrow-thumb.ajay.app/api/v1/getThumbnail";

const MAX_TITLE_CHARS: usize = 512;
const MAX_VIDEO_DURATION_SECS: f64 = 7.0 * 86_400.0;

/// Origin of the display title produced by [`resolve_dearrow_presentation`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
pub enum DeArrowTitleSource {
    Crowdsourced,
    Formatted,
    Original,
}

/// Origin of the primary thumbnail URL produced by [`resolve_dearrow_presentation`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
pub enum DeArrowThumbnailSource {
    Crowdsourced,
    FallbackFrame,
    Original,
}

/// Parsed, selected `DeArrow` branding record for a single `YouTube` video.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct DeArrowBranding {
    pub video_id: String,
    pub title: Option<String>,
    pub title_is_original: bool,
    pub thumbnail_timestamp: Option<f64>,
    pub thumbnail_is_original: bool,
    pub thumbnail_is_crowdsourced: bool,
    pub thumbnail_url: Option<String>,
}

/// Effective display title and thumbnail chain resolved for a `YouTube` item.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct DeArrowPresentation {
    pub video_id: String,
    pub display_title: String,
    pub title_source: DeArrowTitleSource,
    pub primary_thumbnail_url: Option<String>,
    pub fallback_thumbnail_url: Option<String>,
    pub thumbnail_source: DeArrowThumbnailSource,
    pub has_override: bool,
}

/// Returns `true` when `candidate` is a canonical 11-character `YouTube` video ID
/// (`[A-Za-z0-9_-]{11}`).
#[must_use]
pub fn is_valid_dearrow_video_id(candidate: &str) -> bool {
    candidate.len() == DEARROW_VIDEO_ID_LEN
        && candidate.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}

fn parse_youtube_url_lenient(raw_url: &str) -> Option<Url> {
    let trimmed = raw_url.trim();
    if trimmed.is_empty() {
        return None;
    }
    let has_scheme = trimmed.find(':').is_some_and(|idx| {
        idx > 0
            && trimmed.as_bytes()[0].is_ascii_alphabetic()
            && trimmed.as_bytes()[1..idx]
                .iter()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'-' | b'.'))
    });
    let parsed = if has_scheme {
        Url::parse(trimmed).ok()?
    } else {
        Url::parse(&format!("https://{trimmed}")).ok()?
    };
    if !matches!(parsed.scheme(), "http" | "https") {
        return None;
    }
    Some(parsed)
}

/// Extracts a canonical 11-character `YouTube` video ID suitable for `DeArrow` queries.
///
/// Supports `watch`, `youtu.be`, `shorts`, `live`, `embed`, and `v` URLs with optional omitted
/// scheme, case-insensitive paths, and scanning all `v=` query parameters for a canonical ID.
#[must_use]
pub fn extract_dearrow_video_id(raw_url: &str) -> Option<String> {
    let parsed = parse_youtube_url_lenient(raw_url)?;
    let host = parsed.host_str()?;
    if is_youtu_be_host(Some(host)) {
        let first = parsed.path_segments()?.next()?;
        return is_valid_dearrow_video_id(first).then(|| first.to_owned());
    }
    if !(is_youtube_web_host(Some(host)) || is_youtube_nocookie_host(Some(host))) {
        return None;
    }
    if parsed.path().eq_ignore_ascii_case("/watch") {
        for (key, value) in parsed.query_pairs() {
            if key == "v" && is_valid_dearrow_video_id(&value) {
                return Some(value.into_owned());
            }
        }
        return None;
    }
    let mut segments = parsed.path_segments()?;
    let prefix = segments.next()?;
    if prefix.eq_ignore_ascii_case("shorts")
        || prefix.eq_ignore_ascii_case("embed")
        || prefix.eq_ignore_ascii_case("v")
        || prefix.eq_ignore_ascii_case("live")
    {
        let candidate = segments.next()?;
        if is_valid_dearrow_video_id(candidate) {
            return Some(candidate.to_owned());
        }
    }
    None
}

/// Computes the 4-character lowercase SHA-256 hex prefix used by `DeArrow`'s
/// privacy-preserving `/api/branding/{prefix}` endpoint.
#[must_use]
pub fn dearrow_hash_prefix(video_id: &str) -> Option<String> {
    let trimmed = video_id.trim();
    if !is_valid_dearrow_video_id(trimmed) {
        return None;
    }
    let digest = Sha256::digest(trimmed.as_bytes());
    Some(format!("{:02x}{:02x}", digest[0], digest[1]))
}

/// Returns `true` when `prefix` is a valid 4-character lowercase hexadecimal hash prefix.
#[must_use]
pub fn is_valid_dearrow_hash_prefix(prefix: &str) -> bool {
    prefix.len() == DEARROW_HASH_PREFIX_LEN
        && prefix.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// Builds the `https://sponsor.ajay.app/api/branding/{prefix}` lookup URL for a validated
/// 4-character hexadecimal SHA-256 prefix.
#[must_use]
pub fn dearrow_branding_prefix_url(prefix: &str) -> Option<Url> {
    let lower = prefix.trim().to_ascii_lowercase();
    if !is_valid_dearrow_hash_prefix(&lower) {
        return None;
    }
    Url::parse(&format!("{DEARROW_BRANDING_API_BASE}/{lower}")).ok()
}

/// Validates and normalizes a non-negative finite timestamp in seconds (eliminating `-0.0`).
#[must_use]
fn normalize_valid_timestamp(timestamp: f64) -> Option<f64> {
    if !timestamp.is_finite() || !(0.0..=MAX_VIDEO_DURATION_SECS).contains(&timestamp) {
        return None;
    }
    Some(if timestamp == 0.0 { 0.0 } else { timestamp })
}

/// Formats a non-negative finite timestamp in seconds for `dearrow-thumb.ajay.app` query strings,
/// rounding to milliseconds and trimming redundant trailing zeros.
#[must_use]
fn format_thumbnail_timestamp(timestamp: f64) -> Option<String> {
    let valid = normalize_valid_timestamp(timestamp)?;
    let rounded = (valid * 1000.0).round() / 1000.0;
    let normalized = if rounded == 0.0 { 0.0 } else { rounded };
    let mut formatted = format!("{normalized:.3}");
    while formatted.ends_with('0') {
        formatted.pop();
    }
    if formatted.ends_with('.') {
        formatted.pop();
    }
    Some(formatted)
}

/// Builds a `https://dearrow-thumb.ajay.app/api/v1/getThumbnail` URL for `video_id`,
/// optionally targeting a specific frame `timestamp` (in seconds).
#[must_use]
pub fn dearrow_thumbnail_url(video_id: &str, timestamp: Option<f64>) -> Option<String> {
    let trimmed = video_id.trim();
    if !is_valid_dearrow_video_id(trimmed) {
        return None;
    }
    timestamp.and_then(format_thumbnail_timestamp).map_or_else(
        || Some(format!("{DEARROW_THUMBNAIL_API_BASE}?videoID={trimmed}")),
        |ts| Some(format!("{DEARROW_THUMBNAIL_API_BASE}?videoID={trimmed}&time={ts}")),
    )
}

fn deserialize_bool_or_int<'de, D>(deserializer: D) -> Result<bool, D::Error>
where
    D: Deserializer<'de>,
{
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum BoolOrInt {
        Bool(bool),
        Int(i64),
    }
    match Option::<BoolOrInt>::deserialize(deserializer)? {
        Some(BoolOrInt::Bool(b)) => Ok(b),
        Some(BoolOrInt::Int(n)) => Ok(n != 0),
        None => Ok(false),
    }
}

fn deserialize_null_default<'de, D, T>(deserializer: D) -> Result<T, D::Error>
where
    T: Default + Deserialize<'de>,
    D: Deserializer<'de>,
{
    Ok(Option::<T>::deserialize(deserializer)?.unwrap_or_default())
}

#[derive(Debug, Deserialize)]
struct RawDeArrowTitle {
    #[serde(default, deserialize_with = "deserialize_null_default")]
    title: String,
    #[serde(default, deserialize_with = "deserialize_bool_or_int")]
    original: bool,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    votes: i64,
    #[serde(default, deserialize_with = "deserialize_bool_or_int")]
    locked: bool,
    #[serde(default, rename = "casualMode", deserialize_with = "deserialize_bool_or_int")]
    casual_mode: bool,
}

#[derive(Debug, Deserialize)]
struct RawDeArrowThumbnail {
    #[serde(default)]
    timestamp: Option<f64>,
    #[serde(default, deserialize_with = "deserialize_bool_or_int")]
    original: bool,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    votes: i64,
    #[serde(default, deserialize_with = "deserialize_bool_or_int")]
    locked: bool,
}

#[derive(Debug, Deserialize)]
struct RawDeArrowVideoPayload {
    #[serde(default, deserialize_with = "deserialize_null_default")]
    titles: Vec<serde_json::Value>,
    #[serde(default, deserialize_with = "deserialize_null_default")]
    thumbnails: Vec<serde_json::Value>,
    #[serde(default, rename = "randomTime")]
    random_time: Option<f64>,
    #[serde(default, rename = "videoDuration")]
    video_duration: Option<f64>,
}

const fn is_bidi_or_bom_control(ch: char) -> bool {
    matches!(
        ch,
        '\u{FEFF}'
            | '\u{061C}'
            | '\u{200E}'
            | '\u{200F}'
            | '\u{202A}'..='\u{202E}'
            | '\u{2066}'..='\u{2069}'
    )
}

/// Strips `DeArrow`'s literal-casing `>` escape prefix and control/BiDi override characters.
///
/// Handles word-start escapes such as `>iPhone`, `(>macOS)`, and `>iOS/>iPadOS` while preserving
/// comparison and math operators (`>=`, `>$1000`, `>10`).
#[must_use]
pub fn clean_dearrow_crowdsourced_title(raw: &str) -> String {
    let mut cleaned = String::with_capacity(raw.len());
    let mut prev_space = true;
    for ch in raw.chars() {
        if is_bidi_or_bom_control(ch) {
            continue;
        }
        if ch.is_control() {
            if matches!(ch, '\t' | '\n' | '\r') && !prev_space {
                cleaned.push(' ');
                prev_space = true;
            }
            continue;
        }
        if ch.is_whitespace() {
            if !prev_space {
                cleaned.push(' ');
                prev_space = true;
            }
        } else {
            cleaned.push(ch);
            prev_space = false;
        }
    }
    let trimmed = cleaned.trim();
    if trimmed.is_empty() {
        return String::new();
    }

    let mut out = String::with_capacity(trimmed.len());
    for (idx, token) in trimmed.split(' ').enumerate() {
        if idx > 0 {
            out.push(' ');
        }
        strip_casing_escapes_into(token, &mut out);
    }

    out.chars().take(MAX_TITLE_CHARS).collect::<String>().trim().to_owned()
}

fn strip_casing_escapes_into(token: &str, out: &mut String) {
    let chars: Vec<char> = token.chars().collect();
    for (idx, &ch) in chars.iter().enumerate() {
        if ch == '>' {
            let at_word_start = idx == 0
                || matches!(
                    chars[idx - 1],
                    '(' | '[' | '{' | '"' | '\'' | '“' | '‘' | '/' | '-' | '—' | '–'
                );
            let before_alpha = chars.get(idx + 1).is_some_and(|next| next.is_alphabetic());
            if at_word_start && before_alpha {
                continue;
            }
        }
        out.push(ch);
    }
}

fn select_branding_from_raw(video_id: &str, raw: RawDeArrowVideoPayload) -> DeArrowBranding {
    let mut best_title: Option<(bool, i64, bool, String)> = None;
    for candidate_val in raw.titles {
        let Ok(candidate) = serde_json::from_value::<RawDeArrowTitle>(candidate_val) else {
            continue;
        };
        if candidate.casual_mode {
            continue;
        }
        if !candidate.locked && candidate.votes < 0 {
            continue;
        }
        let cleaned = if candidate.original {
            String::new()
        } else {
            let text = clean_dearrow_crowdsourced_title(&candidate.title);
            if text.is_empty() {
                continue;
            }
            text
        };
        let replace = match &best_title {
            None => true,
            Some((best_locked, best_votes, _, _)) => {
                (candidate.locked, candidate.votes) > (*best_locked, *best_votes)
            }
        };
        if replace {
            best_title = Some((candidate.locked, candidate.votes, candidate.original, cleaned));
        }
    }

    let (title, title_is_original) = match best_title {
        Some((_, _, true, _)) => (None, true),
        Some((_, _, false, text)) => (Some(text), false),
        None => (None, false),
    };

    let mut best_thumb: Option<(bool, i64, bool, Option<f64>)> = None;
    for candidate_val in raw.thumbnails {
        let Ok(candidate) = serde_json::from_value::<RawDeArrowThumbnail>(candidate_val) else {
            continue;
        };
        if !candidate.locked && candidate.votes < 0 {
            continue;
        }
        let valid_ts = if candidate.original {
            None
        } else {
            let Some(ts) = candidate.timestamp.and_then(normalize_valid_timestamp) else {
                continue;
            };
            Some(ts)
        };
        let replace = match &best_thumb {
            None => true,
            Some((best_locked, best_votes, _, _)) => {
                (candidate.locked, candidate.votes) > (*best_locked, *best_votes)
            }
        };
        if replace {
            best_thumb = Some((candidate.locked, candidate.votes, candidate.original, valid_ts));
        }
    }

    let (thumbnail_timestamp, thumbnail_is_original, thumbnail_is_crowdsourced, thumbnail_url) =
        match best_thumb {
            Some((_, _, true, _)) => (None, true, false, None),
            Some((_, _, false, Some(ts))) => {
                (Some(ts), false, true, dearrow_thumbnail_url(video_id, Some(ts)))
            }
            _ => {
                let fallback_ts = match (raw.random_time, raw.video_duration) {
                    (Some(r), Some(d))
                        if r.is_finite()
                            && d.is_finite()
                            && (0.0..=1.0).contains(&r)
                            && d > 0.0
                            && d <= MAX_VIDEO_DURATION_SECS =>
                    {
                        normalize_valid_timestamp(r * d)
                    }
                    _ => None,
                };
                (fallback_ts, false, false, dearrow_thumbnail_url(video_id, fallback_ts))
            }
        };

    DeArrowBranding {
        video_id: video_id.to_owned(),
        title,
        title_is_original,
        thumbnail_timestamp,
        thumbnail_is_original,
        thumbnail_is_crowdsourced,
        thumbnail_url,
    }
}

/// Parses a `DeArrow` `/api/branding/{prefix}` JSON response body into a map of
/// `video_id -> DeArrowBranding`.
///
/// Returns `None` when the body is not a valid JSON object (e.g. truncated payload or captive
/// portal HTML) or when `expected_prefix` is `Some` with an invalid 4-hex prefix (failing closed
/// so callers treat the failure as transient rather than poisoning positive caches).
///
/// Malformed individual entries inside a valid JSON object are skipped rather than failing the
/// whole prefix response.
#[must_use]
pub fn parse_dearrow_branding_prefix_response(
    json_body: &str,
    expected_prefix: Option<&str>,
) -> Option<HashMap<String, DeArrowBranding>> {
    let normalized_prefix = match expected_prefix {
        Some(raw) => {
            let lower = raw.trim().to_ascii_lowercase();
            if !is_valid_dearrow_hash_prefix(&lower) {
                return None;
            }
            Some(lower)
        }
        None => None,
    };

    let serde_json::Value::Object(root) =
        serde_json::from_str::<serde_json::Value>(json_body).ok()?
    else {
        return None;
    };

    let mut out = HashMap::new();
    for (video_id, value) in root {
        if !is_valid_dearrow_video_id(&video_id) {
            continue;
        }
        if let Some(ref prefix) = normalized_prefix
            && dearrow_hash_prefix(&video_id).as_deref() != Some(prefix.as_str())
        {
            continue;
        }
        let Ok(raw) = serde_json::from_value::<RawDeArrowVideoPayload>(value) else {
            continue;
        };
        let selected = select_branding_from_raw(&video_id, raw);
        out.insert(video_id, selected);
    }
    Some(out)
}

const TITLE_CASE_MINOR_WORDS: &[&str] = &[
    "a", "an", "and", "as", "at", "but", "by", "for", "from", "in", "into", "nor", "of", "on",
    "onto", "or", "over", "per", "so", "the", "to", "up", "v", "via", "vs", "with", "yet",
];

const ROMAN_NUMERALS: &[&str] = &["II", "III", "IV", "IX", "VI", "VII", "VIII", "XI", "XII"];

const PRESERVED_UPPERCASE_WORDS: &[&str] = &[
    "AC", "AI", "AMD", "API", "AR", "ARM", "AV1", "AWS", "BIOS", "BMW", "BSD", "CAD", "CD", "CEO",
    "CI", "CIA", "CLI", "CNC", "CPU", "CRT", "CSS", "CTO", "CSV", "DIY", "DNS", "DRAM", "DSP",
    "DVD", "EU", "EV", "FAQ", "FBI", "FM", "FPGA", "FPS", "GCC", "GDP", "GIF", "GNU", "GPS", "GPT",
    "GPU", "GUI", "HD", "HDD", "HDMI", "HDR", "HTML", "HTTP", "HTTPS", "IBM", "IC", "IDE", "IEEE",
    "II", "III", "IP", "IRC", "ISO", "ISP", "IV", "IX", "JPEG", "JPG", "JSON", "LAN", "LCD", "LED",
    "LLM", "LLVM", "LTE", "MIDI", "MIT", "ML", "MP3", "MP4", "NAS", "NASA", "NES", "NFC", "NFL",
    "NBA", "NVME", "OLED", "OS", "PC", "PCB", "PDF", "PHP", "PNG", "PR", "PS1", "PS2", "PS3",
    "PS4", "PS5", "PWM", "QR", "RAM", "RF", "RGB", "RPG", "RSS", "RTX", "SDK", "SEO", "SIMD",
    "SNES", "SQL", "SSD", "SSH", "SVG", "TCP", "TLS", "TOML", "TUI", "TV", "UDP", "UEFI", "UI",
    "UK", "UN", "URL", "USA", "USB", "UX", "VHS", "VI", "VII", "VIII", "VM", "VPN", "VR", "VRAM",
    "WASM", "WAV", "WIFI", "WSL", "XI", "XII", "XML", "XR", "YAML", "YTDLP",
];

const DIGIT_UNIT_SUFFIXES: &[&str] = &[
    "ST", "ND", "RD", "TH", "S", "HR", "HRS", "HOUR", "HOURS", "MIN", "MINS", "SEC", "SECS", "DAY",
    "DAYS", "WK", "WKS", "MO", "MOS", "YR", "YRS", "AM", "PM",
];

fn is_minor_word(lower: &str) -> bool {
    TITLE_CASE_MINOR_WORDS.contains(&lower)
}

fn is_digit_ordinal_decade_or_unit(upper_core: &str) -> bool {
    let digit_end = upper_core.bytes().take_while(u8::is_ascii_digit).count();
    if digit_end == 0 || digit_end == upper_core.len() {
        return false;
    }
    let suffix = &upper_core[digit_end..];
    DIGIT_UNIT_SUFFIXES.contains(&suffix)
}

fn is_preserved_acronym(upper_core: &str) -> bool {
    if PRESERVED_UPPERCASE_WORDS.contains(&upper_core) {
        return true;
    }
    // Preserve compact alphanumeric model/resolution tags like 4K, 8K, 3D, M4, F1, GTX1080,
    // excluding ordinals (1ST/2ND), decades (90S), and digit-prefixed time units (24HRS/30DAYS).
    if is_digit_ordinal_decade_or_unit(upper_core) {
        return false;
    }
    let has_digit = upper_core.bytes().any(|b| b.is_ascii_digit());
    let has_upper = upper_core.bytes().any(|b| b.is_ascii_uppercase());
    let all_upper_or_digit =
        upper_core.bytes().all(|b| b.is_ascii_uppercase() || b.is_ascii_digit());
    has_digit && has_upper && all_upper_or_digit && upper_core.len() <= 8
}

fn is_dotted_acronym(upper_core: &str) -> bool {
    if upper_core == "PH.D" {
        return true;
    }
    if !upper_core.contains('.') {
        return false;
    }
    let mut count = 0usize;
    for part in upper_core.split('.') {
        let mut chars = part.chars();
        let Some(first) = chars.next() else {
            return false;
        };
        if chars.next().is_some() || !first.is_alphabetic() || !first.is_uppercase() {
            return false;
        }
        count += 1;
    }
    count >= 2
}

fn format_preserved_acronym_or_inflected(upper_core: &str) -> Option<String> {
    if upper_core == "PH.D" {
        return Some("Ph.D".to_owned());
    }
    if is_preserved_acronym(upper_core) || is_dotted_acronym(upper_core) {
        return Some(upper_core.to_owned());
    }
    for (suffix, apos) in [("'S", '\''), ("’S", '’')] {
        if let Some(base) = upper_core.strip_suffix(suffix) {
            let (base_no_dot, trailing_dot) =
                base.strip_suffix('.').map_or((base, ""), |stripped| (stripped, "."));
            if base_no_dot == "PH.D" {
                return Some(format!("Ph.D{trailing_dot}{apos}s"));
            }
            if is_preserved_acronym(base) || is_dotted_acronym(base_no_dot) {
                return Some(format!("{base}{apos}s"));
            }
        }
    }
    if let Some(base) = upper_core.strip_suffix('S')
        && base.len() >= 2
        && PRESERVED_UPPERCASE_WORDS.contains(&base)
        && !ROMAN_NUMERALS.contains(&base)
    {
        return Some(format!("{base}s"));
    }
    None
}

fn is_preserved_acronym_or_inflected(upper_core: &str) -> bool {
    format_preserved_acronym_or_inflected(upper_core).is_some()
}

fn is_all_caps_word(core: &str) -> bool {
    let mut letter_count = 0usize;
    for ch in core.chars() {
        if ch.is_alphabetic() {
            if !ch.is_uppercase() {
                return false;
            }
            letter_count += 1;
        }
    }
    letter_count >= 2
}

fn is_single_uppercase_letter_word(core: &str) -> bool {
    let mut chars = core.chars();
    let Some(ch) = chars.next() else {
        return false;
    };
    chars.next().is_none() && ch.is_alphabetic() && ch.is_uppercase()
}

fn is_letter_bearing(core: &str) -> bool {
    core.chars().filter(|c| c.is_alphabetic()).count() >= 2
}

fn is_alnum_char(ch: char) -> bool {
    ch.is_alphabetic() || ch.is_numeric()
}

fn split_token_affixes(token: &str) -> (&str, &str, &str) {
    let start = token.find(is_alnum_char).unwrap_or(token.len());
    if start == token.len() {
        return (token, "", "");
    }
    let rest = &token[start..];
    let end_rel = rest
        .rfind(is_alnum_char)
        .map_or(0, |idx| idx + rest[idx..].chars().next().map_or(0, char::len_utf8));
    (&token[..start], &rest[..end_rel], &rest[end_rel..])
}

const fn is_subsegment_delimiter(ch: char) -> bool {
    matches!(ch, '-' | '/' | '—' | '–')
}

/// Splits `core` on `-`, `/`, `—`, `–`, yielding `(segment, following_delimiter)` pairs.
fn split_core_subsegments(core: &str) -> Vec<(&str, Option<char>)> {
    let mut parts = Vec::new();
    let mut start = 0usize;
    for (idx, ch) in core.char_indices() {
        if is_subsegment_delimiter(ch) {
            parts.push((&core[start..idx], Some(ch)));
            start = idx + ch.len_utf8();
        }
    }
    parts.push((&core[start..], None));
    parts
}

fn collapse_whitespace_and_bom(input: &str) -> String {
    let cleaned = input.replace('\u{FEFF}', " ");
    cleaned.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn collapse_clickbait_punctuation(input: &str) -> String {
    let chars: Vec<char> = input.chars().collect();
    let mut out = String::with_capacity(input.len());
    let mut idx = 0usize;
    while idx < chars.len() {
        let ch = chars[idx];
        if ch == '!' || ch == '?' {
            let start = idx;
            let mut has_q = false;
            while idx < chars.len() && (chars[idx] == '!' || chars[idx] == '?') {
                if chars[idx] == '?' {
                    has_q = true;
                }
                idx += 1;
            }
            let run_len = idx - start;
            let prev_char = start.checked_sub(1).and_then(|i| chars.get(i).copied());
            let next_char = chars.get(idx).copied();
            let in_empty_parens =
                matches!(prev_char, Some('(' | '[')) && matches!(next_char, Some(')' | ']'));
            if in_empty_parens {
                for &c in &chars[start..idx] {
                    out.push(c);
                }
            } else if has_q {
                out.push('?');
            } else if run_len == 1 {
                out.push('!');
            } else if prev_char.is_some_and(is_alnum_char) && next_char.is_some_and(is_alnum_char) {
                // Prevent word fusion when stripping mid-word runs like `WAIT!!THE`.
                out.push(' ');
            }
            // Runs of 2+ exclamation marks (`!!`, `!!!`) are stripped as clickbait noise.
        } else {
            out.push(ch);
            idx += 1;
        }
    }
    collapse_whitespace_and_bom(&out)
}

fn capitalize_word(word: &str) -> String {
    let mut chars = word.chars();
    let Some(first) = chars.next() else {
        return String::new();
    };
    let mut out = String::with_capacity(word.len());
    for upper in first.to_uppercase() {
        out.push(upper);
    }
    for ch in chars {
        for lower in ch.to_lowercase() {
            out.push(lower);
        }
    }
    out
}

fn format_core_segment(segment: &str, force_capitalize: bool) -> String {
    if segment.is_empty() {
        return String::new();
    }
    let upper = segment.to_uppercase();
    if let Some(preserved) = format_preserved_acronym_or_inflected(&upper) {
        return preserved;
    }
    let lower = segment.to_lowercase();
    if !force_capitalize && is_minor_word(&lower) {
        return lower;
    }
    capitalize_word(&lower)
}

fn recase_token(token: &str, force_first: bool, recase_all_parts: bool) -> String {
    let (prefix, core, suffix) = split_token_affixes(token);
    if core.is_empty() {
        return token.to_owned();
    }
    let starts_group =
        prefix.chars().any(|c| matches!(c, '(' | '[' | '{' | '"' | '\'' | '“' | '‘'));
    let force_cap = force_first || starts_group;

    let mut formatted_core = String::with_capacity(core.len());
    let parts = split_core_subsegments(core);
    let mut prev_delim: Option<char> = None;

    for (part_idx, (part, delim)) in parts.into_iter().enumerate() {
        let part_should_recase = recase_all_parts
            || (is_letter_bearing(part)
                && is_all_caps_word(part)
                && !is_preserved_acronym_or_inflected(&part.to_uppercase()));
        if part_should_recase {
            let after_sub_break = matches!(prev_delim, Some('-' | '/' | '—' | '–'));
            let part_force_cap = force_cap || part_idx > 0 || after_sub_break;
            formatted_core.push_str(&format_core_segment(part, part_force_cap));
        } else {
            formatted_core.push_str(part);
        }
        if let Some(d) = delim {
            formatted_core.push(d);
        }
        prev_delim = delim;
    }

    let mut out = String::with_capacity(token.len());
    out.push_str(prefix);
    out.push_str(&formatted_core);
    out.push_str(suffix);
    out
}

fn token_ends_clause_break(token: &str) -> bool {
    let trimmed = token.trim();
    if matches!(trimmed, "-" | "—" | "–" | "|" | "/") {
        return true;
    }
    trimmed.chars().last().is_some_and(|c| matches!(c, ':' | '?' | '!' | '.' | '|' | '—' | '–'))
}

/// Applies `DeArrow`-style fallback formatting to a raw `YouTube` title when no crowdsourced
/// title is available.
///
/// - Collapses whitespace/BOM and clickbait punctuation (`!!!`, `???`, `?!`).
/// - Leaves already mixed-case non-clickbait titles untouched (preserving brands like `iPhone`,
///   `macOS`, and technical compounds like `AI/ML`, `HTTP/2`, `TCP/IP`, `UI/UX`, `CI/CD`).
/// - Converts ALL-CAPS titles and shouting ALL-CAPS sub-segments (>= 4 letters, excluding known
///   acronyms, dotted acronyms, possessives/plurals, Roman numerals, and model codes) into clean
///   Title Case without corrupting mixed-case siblings.
#[must_use]
pub fn format_dearrow_fallback_title(raw_title: &str) -> String {
    let collapsed = collapse_whitespace_and_bom(raw_title);
    if collapsed.is_empty() {
        return String::new();
    }
    let punct_cleaned = collapse_clickbait_punctuation(&collapsed);
    if punct_cleaned.is_empty() {
        return collapsed;
    }

    let tokens: Vec<&str> = punct_cleaned.split(' ').collect();
    let mut letter_word_count = 0usize;
    let mut all_caps_word_count = 0usize;
    let mut single_upper_word_count = 0usize;
    let mut non_acronym_all_caps_count = 0usize;
    let mut has_shouting_word = false;

    for &tok in &tokens {
        let (_, core, _) = split_token_affixes(tok);
        if core.is_empty() {
            continue;
        }
        for (part, _) in split_core_subsegments(core) {
            if !is_letter_bearing(part) {
                if is_single_uppercase_letter_word(part) {
                    single_upper_word_count += 1;
                }
                continue;
            }
            letter_word_count += 1;
            if is_all_caps_word(part) {
                all_caps_word_count += 1;
                let upper = part.to_uppercase();
                let preserved = is_preserved_acronym_or_inflected(&upper);
                if !preserved {
                    non_acronym_all_caps_count += 1;
                    let letter_len = part.chars().filter(|c| c.is_alphabetic()).count();
                    if letter_len >= 4 {
                        has_shouting_word = true;
                    }
                }
            }
        }
    }

    let is_all_caps_title = (letter_word_count >= 2 && all_caps_word_count == letter_word_count)
        || (letter_word_count == 1
            && all_caps_word_count == 1
            && single_upper_word_count >= 1
            && non_acronym_all_caps_count >= 1);
    if !is_all_caps_title && !has_shouting_word {
        return punct_cleaned;
    }

    let mut out = String::with_capacity(punct_cleaned.len());
    let mut after_break = false;
    let last_idx = tokens.len().saturating_sub(1);

    for (idx, &tok) in tokens.iter().enumerate() {
        if idx > 0 {
            out.push(' ');
        }
        let (_, core, _) = split_token_affixes(tok);
        let should_recase = if is_all_caps_title {
            true
        } else {
            !core.is_empty()
                && split_core_subsegments(core).into_iter().any(|(part, _)| {
                    is_letter_bearing(part)
                        && is_all_caps_word(part)
                        && !is_preserved_acronym_or_inflected(&part.to_uppercase())
                })
        };

        if should_recase {
            out.push_str(&recase_token(
                tok,
                idx == 0 || idx == last_idx || after_break,
                is_all_caps_title,
            ));
        } else {
            out.push_str(tok);
        }
        after_break = token_ends_clause_break(tok);
    }

    out
}

fn default_youtube_fallback_thumb(
    video_id: &str,
    original_thumbnail_url: Option<&str>,
) -> Option<String> {
    original_thumbnail_url.map(str::trim).filter(|s| !s.is_empty()).map(ToOwned::to_owned).or_else(
        || {
            Url::parse(&format!("https://www.youtube.com/watch?v={video_id}"))
                .ok()
                .and_then(|u| youtube_thumbnail_url(&u))
        },
    )
}

/// Resolves the final display title and primary/fallback thumbnail URLs for a `YouTube` video.
///
/// - When `branding_loaded` is `false` (lookup still in flight), returns the original title and
///   thumbnail unchanged to avoid double-flicker and wasted frame fetches.
/// - When `show_original` is `true`, returns original title and thumbnail while still setting
///   `has_override` accurately so callers can render a "Show `DeArrow`" toggle button.
#[must_use]
pub fn resolve_dearrow_presentation(
    video_id: &str,
    original_title: &str,
    original_thumbnail_url: Option<&str>,
    branding_loaded: bool,
    branding: Option<&DeArrowBranding>,
    show_original: bool,
) -> DeArrowPresentation {
    let trimmed_id = video_id.trim();
    let fallback_thumb = if is_valid_dearrow_video_id(trimmed_id) {
        default_youtube_fallback_thumb(trimmed_id, original_thumbnail_url)
    } else {
        original_thumbnail_url.map(str::trim).filter(|s| !s.is_empty()).map(ToOwned::to_owned)
    };

    if !is_valid_dearrow_video_id(trimmed_id) || !branding_loaded {
        return DeArrowPresentation {
            video_id: trimmed_id.to_owned(),
            display_title: original_title.to_owned(),
            title_source: DeArrowTitleSource::Original,
            primary_thumbnail_url: fallback_thumb,
            fallback_thumbnail_url: None,
            thumbnail_source: DeArrowThumbnailSource::Original,
            has_override: false,
        };
    }

    let branding = branding.filter(|b| b.video_id == trimmed_id);

    let (effective_title, effective_title_source) = match branding {
        Some(b) if b.title.as_deref().map(str::trim).is_some_and(|t| !t.is_empty()) => (
            b.title.as_deref().map_or(original_title, str::trim).to_owned(),
            DeArrowTitleSource::Crowdsourced,
        ),
        Some(b) if b.title_is_original => (original_title.to_owned(), DeArrowTitleSource::Original),
        _ => {
            let collapsed_original = collapse_whitespace_and_bom(original_title);
            let formatted = format_dearrow_fallback_title(original_title);
            if !formatted.is_empty() && formatted != collapsed_original {
                (formatted, DeArrowTitleSource::Formatted)
            } else {
                (original_title.to_owned(), DeArrowTitleSource::Original)
            }
        }
    };

    let branding_thumb_url = branding
        .and_then(|b| b.thumbnail_url.as_deref())
        .map(str::trim)
        .filter(|u| !u.is_empty())
        .map(ToOwned::to_owned);

    let (effective_primary_thumb, effective_fallback_thumb, effective_thumb_source) = match branding
    {
        Some(b) if b.thumbnail_is_original => {
            (fallback_thumb.clone(), None, DeArrowThumbnailSource::Original)
        }
        Some(b) if branding_thumb_url.is_some() => (
            branding_thumb_url,
            fallback_thumb.clone(),
            if b.thumbnail_is_crowdsourced {
                DeArrowThumbnailSource::Crowdsourced
            } else {
                DeArrowThumbnailSource::FallbackFrame
            },
        ),
        _ => (
            dearrow_thumbnail_url(trimmed_id, None),
            fallback_thumb.clone(),
            DeArrowThumbnailSource::FallbackFrame,
        ),
    };

    let title_changed =
        effective_title_source != DeArrowTitleSource::Original && effective_title != original_title;
    let thumb_changed = effective_thumb_source != DeArrowThumbnailSource::Original
        && effective_primary_thumb.is_some();
    let has_override = title_changed || thumb_changed;

    if show_original {
        return DeArrowPresentation {
            video_id: trimmed_id.to_owned(),
            display_title: original_title.to_owned(),
            title_source: DeArrowTitleSource::Original,
            primary_thumbnail_url: fallback_thumb,
            fallback_thumbnail_url: None,
            thumbnail_source: DeArrowThumbnailSource::Original,
            has_override,
        };
    }

    DeArrowPresentation {
        video_id: trimmed_id.to_owned(),
        display_title: effective_title,
        title_source: effective_title_source,
        primary_thumbnail_url: effective_primary_thumb,
        fallback_thumbnail_url: effective_fallback_thumb,
        thumbnail_source: effective_thumb_source,
        has_override,
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn hash_prefix_and_url_builders_validate_video_ids() {
        assert!(is_valid_dearrow_video_id("dQw4w9WgXcQ"));
        assert!(!is_valid_dearrow_video_id("short"));
        assert!(!is_valid_dearrow_video_id("dQw4w9WgXcQ!"));
        assert!(!is_valid_dearrow_video_id("dQw4w9WgXcQ12"));

        // SHA-256("dQw4w9WgXcQ") starts with "5f6b".
        let prefix = dearrow_hash_prefix("dQw4w9WgXcQ").unwrap();
        assert_eq!(prefix, "5f6b");
        assert!(is_valid_dearrow_hash_prefix(&prefix));
        assert_eq!(
            dearrow_branding_prefix_url(&prefix).unwrap().as_str(),
            "https://sponsor.ajay.app/api/branding/5f6b"
        );
        assert!(dearrow_branding_prefix_url("zzzz").is_none());
        assert!(dearrow_branding_prefix_url("abc").is_none());

        // URL extraction parity with Web (scheme-less, case-insensitive, multi-`v` query).
        assert_eq!(
            extract_dearrow_video_id("youtu.be/dQw4w9WgXcQ").as_deref(),
            Some("dQw4w9WgXcQ")
        );
        assert_eq!(
            extract_dearrow_video_id("https://www.youtube.com/WATCH?v=bad&v=dQw4w9WgXcQ")
                .as_deref(),
            Some("dQw4w9WgXcQ")
        );
        assert_eq!(
            extract_dearrow_video_id("https://www.youtube.com/Shorts/dQw4w9WgXcQ").as_deref(),
            Some("dQw4w9WgXcQ")
        );

        assert_eq!(
            dearrow_thumbnail_url("dQw4w9WgXcQ", None).as_deref(),
            Some("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ")
        );
        assert_eq!(
            dearrow_thumbnail_url("dQw4w9WgXcQ", Some(145.5)).as_deref(),
            Some(
                "https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=145.5"
            )
        );
        assert_eq!(
            dearrow_thumbnail_url("dQw4w9WgXcQ", Some(12.0)).as_deref(),
            Some("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=12")
        );
        assert_eq!(
            dearrow_thumbnail_url("dQw4w9WgXcQ", Some(-0.0)).as_deref(),
            Some("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=0")
        );
        assert_eq!(
            dearrow_thumbnail_url("dQw4w9WgXcQ", Some(f64::NAN)).as_deref(),
            Some("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ")
        );
        assert_eq!(
            dearrow_thumbnail_url("dQw4w9WgXcQ", Some(-1.0)).as_deref(),
            Some("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ")
        );
        assert!(dearrow_thumbnail_url("bad", Some(5.0)).is_none());
    }

    #[test]
    fn clean_crowdsourced_title_handles_escapes_math_punctuation_and_bidi() {
        assert_eq!(clean_dearrow_crowdsourced_title("Reviewing >iPhone 17"), "Reviewing iPhone 17");
        assert_eq!(clean_dearrow_crowdsourced_title("(>iPhone 17) Review"), "(iPhone 17) Review");
        assert_eq!(clean_dearrow_crowdsourced_title("\">macOS\" Tips"), "\"macOS\" Tips");
        assert_eq!(clean_dearrow_crowdsourced_title("[>yt-dlp] Guide"), "[yt-dlp] Guide");
        assert_eq!(
            clean_dearrow_crowdsourced_title("Comparing >iOS/>iPadOS"),
            "Comparing iOS/iPadOS"
        );
        assert_eq!(clean_dearrow_crowdsourced_title("Why x >= 5 Matters"), "Why x >= 5 Matters");
        assert_eq!(
            clean_dearrow_crowdsourced_title("Laptops >$1000 Reviewed"),
            "Laptops >$1000 Reviewed"
        );
        assert_eq!(
            clean_dearrow_crowdsourced_title("Battery Life >10 Hours"),
            "Battery Life >10 Hours"
        );
        assert_eq!(clean_dearrow_crowdsourced_title("Scores >99%"), "Scores >99%");
        assert_eq!(
            clean_dearrow_crowdsourced_title("Safe \u{202E}Title\u{202C}\u{FEFF}"),
            "Safe Title"
        );
    }

    #[test]
    fn parse_branding_fails_closed_on_invalid_json_or_prefix_and_handles_nulls_and_neg_zero() {
        let vid_a = "dQw4w9WgXcQ";
        let prefix_a = dearrow_hash_prefix(vid_a).unwrap();

        // Corrupt/HTML bodies & non-objects must return None (never empty positive map).
        assert!(
            parse_dearrow_branding_prefix_response("<html>502</html>", Some(&prefix_a)).is_none()
        );
        assert!(parse_dearrow_branding_prefix_response("[]", Some(&prefix_a)).is_none());
        assert!(parse_dearrow_branding_prefix_response("null", Some(&prefix_a)).is_none());
        assert!(parse_dearrow_branding_prefix_response("", Some(&prefix_a)).is_none());

        // Invalid expected_prefix must fail closed instead of disabling prefix filtering.
        let valid_json = format!(
            r#"{{"{vid_a}": {{"titles": [{{"title": "Clean", "original": false, "votes": 1, "locked": false}}], "thumbnails": []}}}}"#
        );
        assert!(parse_dearrow_branding_prefix_response(&valid_json, Some("zzzz")).is_none());
        assert!(parse_dearrow_branding_prefix_response(&valid_json, Some("")).is_none());
        assert!(parse_dearrow_branding_prefix_response(&valid_json, Some("abc")).is_none());

        // Null fields, int-encoded `original`, malformed sibling candidate, and `-0.0` timestamp.
        let tolerant_json = format!(
            r#"{{
                "{vid_a}": {{
                    "titles": [
                        "malformed-entry",
                        {{"title": null, "original": 1, "votes": null, "locked": 0}},
                        {{"title": "(>iPhone) Review", "original": 0, "votes": 3, "locked": 1}}
                    ],
                    "thumbnails": [
                        123,
                        {{"timestamp": -0.0, "original": 0, "votes": 2, "locked": 0}}
                    ],
                    "randomTime": -0.0,
                    "videoDuration": 120.0
                }}
            }}"#
        );
        let parsed =
            parse_dearrow_branding_prefix_response(&tolerant_json, Some(&prefix_a)).unwrap();
        let branding = parsed.get(vid_a).unwrap();
        assert_eq!(branding.title.as_deref(), Some("(iPhone) Review"));
        assert_eq!(branding.thumbnail_timestamp, Some(0.0));
        assert!(!branding.thumbnail_timestamp.unwrap().is_sign_negative());
        assert_eq!(
            branding.thumbnail_url.as_deref(),
            Some("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=0")
        );
    }

    #[test]
    fn parse_branding_respects_locks_votes_original_casual_and_random_time() {
        let vid_a = "dQw4w9WgXcQ";
        let prefix_a = dearrow_hash_prefix(vid_a).unwrap();
        let json = format!(
            r#"{{
                "{vid_a}": {{
                    "titles": [
                        {{"title": "Casual Joke Title", "original": false, "votes": 99, "locked": true, "casualMode": true}},
                        {{"title": "Downvoted Title", "original": false, "votes": -3, "locked": false}},
                        {{"title": "Higher Voted Unlocked", "original": false, "votes": 12, "locked": false}},
                        {{"title": "Reviewing >iPhone 17 Pro", "original": false, "votes": 1, "locked": 1}}
                    ],
                    "thumbnails": [
                        {{"timestamp": 90.0, "original": false, "votes": 20, "locked": false}},
                        {{"timestamp": 14.25, "original": false, "votes": 0, "locked": true}}
                    ],
                    "randomTime": 0.4,
                    "videoDuration": 200.0
                }},
                "9bZkp7q19f0": {{
                    "titles": [{{"title": "Wrong Prefix Entry", "original": false, "votes": 5, "locked": false}}],
                    "thumbnails": []
                }}
            }}"#
        );
        let parsed = parse_dearrow_branding_prefix_response(&json, Some(&prefix_a)).unwrap();
        assert_eq!(parsed.len(), 1);
        let b = parsed.get(vid_a).unwrap();
        assert_eq!(b.title.as_deref(), Some("Reviewing iPhone 17 Pro"));
        assert!(!b.title_is_original);
        assert_eq!(b.thumbnail_timestamp, Some(14.25));
        assert!(b.thumbnail_is_crowdsourced);
        assert!(!b.thumbnail_is_original);
        assert_eq!(
            b.thumbnail_url.as_deref(),
            Some(
                "https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=14.25"
            )
        );

        let fallback_json = format!(
            r#"{{
                "{vid_a}": {{
                    "titles": [{{"title": "", "original": true, "votes": 3, "locked": false}}],
                    "thumbnails": [],
                    "randomTime": 0.25,
                    "videoDuration": 120.0
                }}
            }}"#
        );
        let fb = parse_dearrow_branding_prefix_response(&fallback_json, Some(&prefix_a)).unwrap();
        let entry = fb.get(vid_a).unwrap();
        assert_eq!(entry.title, None);
        assert!(entry.title_is_original);
        assert_eq!(entry.thumbnail_timestamp, Some(30.0));
        assert!(!entry.thumbnail_is_crowdsourced);
        assert_eq!(
            entry.thumbnail_url.as_deref(),
            Some("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=30")
        );
    }

    #[test]
    fn resolve_presentation_handles_empty_thumb_and_double_space_originals() {
        let orig_thumb = Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg");

        // Internal double spaces alone must not create a spurious Formatted override.
        let orig_branding = DeArrowBranding {
            video_id: "dQw4w9WgXcQ".to_owned(),
            title: None,
            title_is_original: false,
            thumbnail_timestamp: None,
            thumbnail_is_original: true,
            thumbnail_is_crowdsourced: false,
            thumbnail_url: None,
        };
        let double_space = resolve_dearrow_presentation(
            "dQw4w9WgXcQ",
            "Normal  Title",
            orig_thumb,
            true,
            Some(&orig_branding),
            false,
        );
        assert_eq!(double_space.display_title, "Normal  Title");
        assert_eq!(double_space.title_source, DeArrowTitleSource::Original);
        assert!(!double_space.has_override);

        // Empty/whitespace branding.thumbnail_url must fall back to DeArrow frame URL, not Some("").
        let blank_thumb_branding = DeArrowBranding {
            video_id: "dQw4w9WgXcQ".to_owned(),
            title: None,
            title_is_original: true,
            thumbnail_timestamp: None,
            thumbnail_is_original: false,
            thumbnail_is_crowdsourced: false,
            thumbnail_url: Some("   ".to_owned()),
        };
        let blank_thumb = resolve_dearrow_presentation(
            "dQw4w9WgXcQ",
            "Clean Title",
            orig_thumb,
            true,
            Some(&blank_thumb_branding),
            false,
        );
        assert_eq!(
            blank_thumb.primary_thumbnail_url.as_deref(),
            Some("https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ")
        );
        assert_eq!(blank_thumb.thumbnail_source, DeArrowThumbnailSource::FallbackFrame);
    }
}
