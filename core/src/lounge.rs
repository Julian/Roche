use std::fmt;

use serde_json::Value;

use crate::{
    domain::{IN_PROGRESS_MIN_PROGRESS, READER_AUTO_READ_THRESHOLD},
    media_urls::is_valid_youtube_video_id,
};

pub const LOUNGE_BASE_URL: &str = "https://www.youtube.com/api/lounge";
pub const LOUNGE_ORIGIN: &str = "https://www.youtube.com";
const DEFAULT_TV_NAME: &str = "Linked TV";
const DEFAULT_TOKEN_TTL_MS: i64 = 12 * 60 * 60 * 1_000;
const MAX_TV_NAME_CHARS: usize = 120;
const MAX_OEMBED_TITLE_CHARS: usize = 300;
const MAX_OEMBED_AUTHOR_CHARS: usize = 160;
pub const MAX_LOUNGE_FIELD_LEN: usize = 2048;
pub const MAX_PLAYBACK_SECONDS: f64 = 1_000_000.0;
const MIN_PAIRING_CODE_DIGITS: usize = 9;
const MAX_PAIRING_CODE_DIGITS: usize = 16;
const MIN_VOLUME: u8 = 0;
const MAX_VOLUME: u8 = 100;

/// Structured parse failure reasons for `YouTube` Lounge pairing and availability responses.
///
/// Server callers use these variants to distinguish invalid codes from malformed upstream JSON.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum LoungeParseError {
    #[error("Invalid JSON in TV response")]
    InvalidJson,
    #[error("Invalid or expired TV code")]
    MissingScreen,
    #[error("TV response missing valid screenId")]
    InvalidScreenId,
    #[error("TV response missing valid loungeToken")]
    InvalidLoungeToken,
    #[error("TV response missing screens array")]
    MissingScreensArray,
}

/// Paired TV screen metadata returned by `/pairing/get_screen`.
#[derive(Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedLoungeScreen {
    pub screen_id: String,
    pub lounge_token: String,
    pub name: String,
    pub expiration_ms: i64,
}

impl fmt::Debug for ParsedLoungeScreen {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ParsedLoungeScreen")
            .field("screen_id", &self.screen_id)
            .field("lounge_token", &"[REDACTED]")
            .field("name", &self.name)
            .field("expiration_ms", &self.expiration_ms)
            .finish()
    }
}

/// Refreshed Lounge token entry returned by `/pairing/get_lounge_token_batch`.
#[derive(Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedLoungeTokenRefresh {
    pub screen_id: String,
    pub lounge_token: String,
    pub expiration_ms: i64,
}

impl fmt::Debug for ParsedLoungeTokenRefresh {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ParsedLoungeTokenRefresh")
            .field("screen_id", &self.screen_id)
            .field("lounge_token", &"[REDACTED]")
            .field("expiration_ms", &self.expiration_ms)
            .finish()
    }
}

/// Lightweight `YouTube` oEmbed metadata returned by `/oembed?url=...&format=json`.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedYouTubeOembed {
    pub title: String,
    pub author_name: Option<String>,
}

/// Playback transport state reported by `YouTube` Lounge `nowPlaying` / `onStateChange` events.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum LoungePlayerStatus {
    Playing,
    Paused,
    Buffering,
    Idle,
}

/// Reduced state accumulated across one `YouTube` Lounge `BrowserChannel` chunk stream.
#[derive(Default, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ParsedLoungeBindState {
    pub sid: Option<String>,
    pub gsessionid: Option<String>,
    pub video_id: Option<String>,
    pub current_time_sec: Option<f64>,
    pub duration_sec: Option<f64>,
    pub player_status: Option<LoungePlayerStatus>,
    pub volume: Option<u8>,
    pub screen_disconnected: bool,
    pub playback_cleared: bool,
}

impl ParsedLoungeBindState {
    /// Returns `true` when the parsed chunk stream carried at least one playback state event.
    #[must_use]
    pub const fn has_playback_update(&self) -> bool {
        self.playback_cleared
            || self.player_status.is_some()
            || self.video_id.is_some()
            || self.current_time_sec.is_some()
            || self.duration_sec.is_some()
    }
}

impl fmt::Debug for ParsedLoungeBindState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ParsedLoungeBindState")
            .field("sid", &"[REDACTED]")
            .field("gsessionid", &"[REDACTED]")
            .field("video_id", &self.video_id)
            .field("current_time_sec", &self.current_time_sec)
            .field("duration_sec", &self.duration_sec)
            .field("player_status", &self.player_status)
            .field("volume", &self.volume)
            .field("screen_disconnected", &self.screen_disconnected)
            .field("playback_cleared", &self.playback_cleared)
            .finish()
    }
}

/// Strips Unicode whitespace (including NBSP) and hyphens from a raw pairing code string.
#[must_use]
fn normalize_pairing_code(raw: &str) -> String {
    raw.chars().filter(|ch| !ch.is_whitespace() && *ch != '-').collect()
}

/// Normalizes and validates a `SmartTube` / `YouTube` Lounge pairing code (9..=16 ASCII digits).
#[must_use]
pub fn parse_pairing_code(raw: &str) -> Option<String> {
    let cleaned = normalize_pairing_code(raw);
    let valid_len = (MIN_PAIRING_CODE_DIGITS..=MAX_PAIRING_CODE_DIGITS).contains(&cleaned.len());
    (valid_len && cleaned.bytes().all(|b| b.is_ascii_digit())).then_some(cleaned)
}

/// Returns `true` when `seconds` is finite and within `0.0..=MAX_PLAYBACK_SECONDS`.
#[must_use]
pub fn is_valid_playback_seconds(seconds: f64) -> bool {
    (0.0..=MAX_PLAYBACK_SECONDS).contains(&seconds)
}

/// Formats a playback position in seconds for `YouTube` Lounge form parameters.
#[must_use]
pub fn format_lounge_seconds(seconds: f64) -> String {
    let clamped =
        if seconds.is_finite() && seconds > 0.0 { seconds.min(MAX_PLAYBACK_SECONDS) } else { 0.0 };
    let rounded = clamped.round();
    if (clamped - rounded).abs() < 1e-6 {
        format!("{rounded:.0}")
    } else {
        let formatted = format!("{clamped:.2}");
        formatted.trim_end_matches('0').trim_end_matches('.').to_owned()
    }
}

/// Computes a safe mid-video resume offset in seconds (`0.0` when near start/end or invalid).
#[must_use]
pub fn compute_resume_start_seconds(read_progress: f64, duration_seconds: Option<i64>) -> f64 {
    let Some(duration) = duration_seconds.filter(|&d| d > 0) else {
        return 0.0;
    };
    if !read_progress.is_finite()
        || !(IN_PROGRESS_MIN_PROGRESS..READER_AUTO_READ_THRESHOLD).contains(&read_progress)
    {
        return 0.0;
    }
    #[expect(clippy::cast_precision_loss)]
    let seconds = (duration as f64) * read_progress;
    if seconds.is_finite() && seconds > 0.0 && seconds <= MAX_PLAYBACK_SECONDS {
        seconds
    } else {
        0.0
    }
}

/// Validates an opaque Lounge identifier/token (`screenId`, `loungeToken`, `sid`, `gsessionid`).
///
/// Rejects empty strings, ASCII control bytes, and values exceeding [`MAX_LOUNGE_FIELD_LEN`].
#[must_use]
fn validate_lounge_field(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.len() > MAX_LOUNGE_FIELD_LEN
        || trimmed.bytes().any(|b| b < 0x20 || b == 0x7f)
    {
        return None;
    }
    Some(trimmed.to_owned())
}

/// Strips control characters, trims whitespace, and truncates a TV display name to
/// [`MAX_TV_NAME_CHARS`].
#[must_use]
pub fn sanitize_tv_name(raw: &str) -> Option<String> {
    let cleaned: String = raw
        .chars()
        .filter(|ch| !ch.is_control())
        .collect::<String>()
        .trim()
        .chars()
        .take(MAX_TV_NAME_CHARS)
        .collect();
    (!cleaned.is_empty()).then_some(cleaned)
}

/// Parses `POST /api/lounge/pairing/get_screen` JSON with typed error diagnostics.
pub fn parse_get_screen_response_result(
    body: &str,
    now_ms: i64,
) -> Result<ParsedLoungeScreen, LoungeParseError> {
    let root: Value =
        serde_json::from_str(body.trim()).map_err(|_| LoungeParseError::InvalidJson)?;
    let root_obj = root.as_object().ok_or(LoungeParseError::InvalidJson)?;
    let screen_obj = match root_obj.get("screen").and_then(Value::as_object) {
        Some(obj) => obj,
        None if root_obj.contains_key("screenId") => root_obj,
        None => return Err(LoungeParseError::MissingScreen),
    };

    let screen_id = screen_obj
        .get("screenId")
        .and_then(Value::as_str)
        .and_then(validate_lounge_field)
        .ok_or(LoungeParseError::InvalidScreenId)?;
    let lounge_token = screen_obj
        .get("loungeToken")
        .or_else(|| root_obj.get("loungeToken"))
        .and_then(Value::as_str)
        .and_then(validate_lounge_field)
        .ok_or(LoungeParseError::InvalidLoungeToken)?;
    let name = screen_obj
        .get("name")
        .and_then(Value::as_str)
        .and_then(sanitize_tv_name)
        .unwrap_or_else(|| DEFAULT_TV_NAME.to_owned());
    let expiration_ms = screen_obj
        .get("expiration")
        .or_else(|| root_obj.get("expiration"))
        .and_then(parse_json_i64)
        .map_or_else(|| fallback_expiration_ms(now_ms), |v| v.max(0));

    Ok(ParsedLoungeScreen { screen_id, lounge_token, name, expiration_ms })
}

/// Parses `POST /api/lounge/pairing/get_screen` JSON, returning `None` on any invalid response.
#[must_use]
pub fn parse_get_screen_response(body: &str, now_ms: i64) -> Option<ParsedLoungeScreen> {
    parse_get_screen_response_result(body, now_ms).ok()
}

/// Parses all valid screen entries from `POST /api/lounge/pairing/get_lounge_token_batch`.
pub fn parse_lounge_token_batch_list(
    body: &str,
    now_ms: i64,
) -> Result<Vec<ParsedLoungeTokenRefresh>, LoungeParseError> {
    let root: Value =
        serde_json::from_str(body.trim()).map_err(|_| LoungeParseError::InvalidJson)?;
    let screens = root
        .get("screens")
        .and_then(Value::as_array)
        .ok_or(LoungeParseError::MissingScreensArray)?;

    let mut out = Vec::with_capacity(screens.len());
    for entry in screens {
        let Some(obj) = entry.as_object() else {
            continue;
        };
        let Some(screen_id) =
            obj.get("screenId").and_then(Value::as_str).and_then(validate_lounge_field)
        else {
            continue;
        };
        let Some(lounge_token) =
            obj.get("loungeToken").and_then(Value::as_str).and_then(validate_lounge_field)
        else {
            continue;
        };
        let expiration_ms = obj
            .get("expiration")
            .and_then(parse_json_i64)
            .map_or_else(|| fallback_expiration_ms(now_ms), |v| v.max(0));
        out.push(ParsedLoungeTokenRefresh { screen_id, lounge_token, expiration_ms });
    }
    Ok(out)
}

/// Parses `POST /api/lounge/pairing/get_lounge_token_batch` and selects the first valid screen
/// matching `expected_screen_id` (or the first valid screen when `None`).
#[must_use]
pub fn parse_lounge_token_batch_response(
    body: &str,
    expected_screen_id: Option<&str>,
    now_ms: i64,
) -> Option<ParsedLoungeTokenRefresh> {
    let expected = expected_screen_id.map(str::trim);
    parse_lounge_token_batch_list(body, now_ms)
        .ok()?
        .into_iter()
        .find(|entry| expected.is_none_or(|id| entry.screen_id == id))
}

/// Parses `POST /api/lounge/pairing/get_screen_availability` JSON with typed error diagnostics.
pub fn parse_availability_response_result(
    body: &str,
    expected_screen_id: Option<&str>,
) -> Result<bool, LoungeParseError> {
    let root: Value =
        serde_json::from_str(body.trim()).map_err(|_| LoungeParseError::InvalidJson)?;
    let expected = expected_screen_id.map(str::trim);
    if let Some(screens) = root.get("screens").and_then(Value::as_array) {
        return Ok(screens.iter().any(|screen| {
            let Some(obj) = screen.as_object() else {
                return false;
            };
            // Real YouTube `get_screen_availability` responses queried by `lounge_token` omit
            // `screenId`; only reject when `screenId` is explicitly present and differs.
            let matches_screen = expected.is_none_or(|id| {
                obj.get("screenId")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .is_none_or(|actual| actual == id)
            });
            matches_screen
                && obj
                    .get("status")
                    .and_then(Value::as_str)
                    .is_some_and(|s| s.trim().eq_ignore_ascii_case("online"))
        }));
    }
    if let Some(id) = expected {
        let root_matches = root
            .get("screenId")
            .and_then(Value::as_str)
            .map(str::trim)
            .is_none_or(|actual| actual == id);
        if !root_matches {
            return Ok(false);
        }
    }
    Ok(root
        .get("status")
        .and_then(Value::as_str)
        .is_some_and(|s| s.trim().eq_ignore_ascii_case("online")))
}

/// Parses `POST /api/lounge/pairing/get_screen_availability` JSON, returning `false` on error.
#[must_use]
pub fn parse_availability_response(body: &str, expected_screen_id: Option<&str>) -> bool {
    parse_availability_response_result(body, expected_screen_id).unwrap_or(false)
}

/// Parses `YouTube` Lounge's `BrowserChannel` chunk stream into a [`ParsedLoungeBindState`].
///
/// Handles length-prefixed (byte or UTF-8 char count) and unprefixed JSON chunks, reducing
/// `"c"`, `"S"`, `"nowPlaying"`, `"onStateChange"`, `"onVolumeChanged"`, and
/// `"loungeScreenDisconnected"` events in linear time.
#[must_use]
pub fn parse_lounge_bind_chunks(body: &str) -> ParsedLoungeBindState {
    let mut state = ParsedLoungeBindState::default();
    let mut fallback_budget = body.len().saturating_mul(2).max(1024);
    let mut rest = body;

    while !rest.is_empty() {
        rest = rest.trim_start();
        if rest.is_empty() {
            break;
        }

        if let Some((expected_len, after_len)) = try_split_length_prefix(rest) {
            if let Some((val, consumed)) =
                parse_prefixed_chunk(after_len, expected_len, &mut fallback_budget)
            {
                apply_lounge_chunk_value(&val, &mut state);
                rest = &after_len[consumed..];
                continue;
            }
            if fallback_budget == 0 {
                break;
            }
            if let Some(next_nl) = after_len.find('\n') {
                rest = &after_len[next_nl + 1..];
                continue;
            }
            break;
        }

        if let Some((val, consumed)) = parse_next_json_value(rest, &mut fallback_budget) {
            apply_lounge_chunk_value(&val, &mut state);
            rest = &rest[consumed..];
        } else if fallback_budget == 0 {
            break;
        } else if let Some(nl) = rest.find('\n') {
            rest = &rest[nl + 1..];
        } else {
            break;
        }
    }

    state
}

const fn fallback_expiration_ms(now_ms: i64) -> i64 {
    let sum = now_ms.saturating_add(DEFAULT_TOKEN_TTL_MS);
    if sum > 0 { sum } else { 0 }
}

fn parse_json_i64(val: &Value) -> Option<i64> {
    match val {
        Value::Number(n) => n.as_i64(),
        Value::String(s) => s.trim().parse::<i64>().ok(),
        _ => None,
    }
}

fn parse_json_f64(val: &Value) -> Option<f64> {
    let parsed = match val {
        Value::Number(n) => n.as_f64(),
        Value::String(s) => s.trim().parse::<f64>().ok(),
        _ => None,
    };
    parsed.filter(|n| n.is_finite())
}

fn try_split_length_prefix(input: &str) -> Option<(usize, &str)> {
    let nl = input.find('\n')?;
    let line = input[..nl].trim_end_matches('\r').trim();
    if line.is_empty() || !line.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let expected_len = line.parse::<usize>().ok()?;
    (expected_len > 0).then_some((expected_len, &input[nl + 1..]))
}

fn parse_prefixed_chunk(
    input: &str,
    expected_len: usize,
    fallback_budget: &mut usize,
) -> Option<(Value, usize)> {
    if expected_len == 0 {
        return None;
    }

    if expected_len <= input.len()
        && expected_len <= *fallback_budget
        && input.is_char_boundary(expected_len)
    {
        if let Ok(val) = serde_json::from_str::<Value>(input[..expected_len].trim()) {
            return Some((val, expected_len));
        }
        *fallback_budget = fallback_budget.saturating_sub(expected_len);
    }

    // Only attempt Unicode char-count framing when non-ASCII bytes appear within `expected_len`
    // (every UTF-8 char is >= 1 byte, so `chars().count() <= len()`), bounded by `fallback_budget`.
    if expected_len <= input.len()
        && expected_len <= *fallback_budget
        && !input.as_bytes()[..expected_len].is_ascii()
    {
        let char_end = input.char_indices().nth(expected_len).map_or(input.len(), |(idx, _)| idx);
        if char_end > 0 && char_end != expected_len {
            if let Ok(val) = serde_json::from_str::<Value>(input[..char_end].trim()) {
                return Some((val, char_end));
            }
            *fallback_budget = fallback_budget.saturating_sub(char_end);
        } else {
            *fallback_budget = fallback_budget.saturating_sub(expected_len);
        }
    }

    parse_next_json_value(input, fallback_budget)
}

fn parse_next_json_value(input: &str, fallback_budget: &mut usize) -> Option<(Value, usize)> {
    if *fallback_budget == 0 {
        return None;
    }
    let trimmed = input.trim_start();
    if trimmed.is_empty() {
        return None;
    }
    let offset = input.len() - trimmed.len();
    let mut stream = serde_json::Deserializer::from_str(trimmed).into_iter::<Value>();
    match stream.next() {
        Some(Ok(val)) => {
            let consumed = stream.byte_offset();
            (consumed > 0).then_some((val, offset + consumed))
        }
        Some(Err(err)) => {
            let penalty = err.column().max(err.line().saturating_mul(16)).max(16);
            *fallback_budget = fallback_budget.saturating_sub(penalty);
            None
        }
        None => None,
    }
}

fn apply_lounge_chunk_value(value: &Value, state: &mut ParsedLoungeBindState) {
    let Some(outer) = value.as_array() else {
        return;
    };
    for envelope in outer {
        let Some(envelope_arr) = envelope.as_array() else {
            continue;
        };
        let payload = if envelope_arr.first().is_some_and(Value::is_string) {
            envelope_arr
        } else if let Some(inner) = envelope_arr.get(1).and_then(Value::as_array) {
            inner
        } else {
            continue;
        };
        let Some(event_name) = payload.first().and_then(Value::as_str) else {
            continue;
        };
        apply_bind_event(event_name, payload, state);
    }
}

fn apply_bind_event(event_name: &str, payload: &[Value], state: &mut ParsedLoungeBindState) {
    match event_name {
        "c" => {
            if let Some(sid) =
                payload.get(1).and_then(Value::as_str).and_then(validate_lounge_field)
            {
                state.sid = Some(sid);
            }
        }
        "S" => {
            if let Some(gsid) =
                payload.get(1).and_then(Value::as_str).and_then(validate_lounge_field)
            {
                state.gsessionid = Some(gsid);
            }
        }
        "nowPlaying" => {
            if let Some(obj) = payload.get(1).and_then(Value::as_object) {
                apply_playback_payload(obj, true, state);
            }
        }
        "onStateChange" => {
            if let Some(obj) = payload.get(1).and_then(Value::as_object) {
                apply_playback_payload(obj, false, state);
            }
        }
        "onVolumeChanged" => {
            if let Some(obj) = payload.get(1).and_then(Value::as_object)
                && let Some(raw_vol) = obj.get("volume").and_then(parse_json_i64)
            {
                let clamped = raw_vol.clamp(i64::from(MIN_VOLUME), i64::from(MAX_VOLUME));
                if let Ok(vol) = u8::try_from(clamped) {
                    state.volume = Some(vol);
                }
            }
        }
        "loungeScreenDisconnected" => {
            state.screen_disconnected = true;
        }
        _ => {}
    }
}

fn apply_playback_payload(
    obj: &serde_json::Map<String, Value>,
    is_now_playing: bool,
    state: &mut ParsedLoungeBindState,
) {
    let explicit_video_id = obj
        .get("videoId")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| is_valid_youtube_video_id(s))
        .map(ToOwned::to_owned);
    let incoming_status = obj.get("state").and_then(parse_lounge_player_status);
    let explicit_current_time =
        obj.get("currentTime").and_then(parse_json_f64).map(|v| v.clamp(0.0, MAX_PLAYBACK_SECONDS));
    let explicit_duration =
        obj.get("duration").and_then(parse_json_f64).map(|v| v.clamp(0.0, MAX_PLAYBACK_SECONDS));

    if is_now_playing && explicit_video_id.is_none() && incoming_status.is_none() {
        state.video_id = None;
        state.current_time_sec = Some(0.0);
        state.duration_sec = Some(0.0);
        state.player_status = Some(LoungePlayerStatus::Idle);
        state.playback_cleared = true;
        return;
    }

    if !is_now_playing
        && explicit_video_id.is_none()
        && incoming_status.is_none()
        && explicit_current_time.is_none()
        && explicit_duration.is_none()
    {
        return;
    }

    let has_active_signal = explicit_video_id.is_some()
        || incoming_status.is_some_and(|status| status != LoungePlayerStatus::Idle);
    if has_active_signal {
        state.playback_cleared = false;
    }

    if incoming_status == Some(LoungePlayerStatus::Idle) {
        state.video_id = explicit_video_id;
        state.current_time_sec = explicit_current_time.or(Some(0.0));
        state.duration_sec = explicit_duration.or(Some(0.0));
        state.player_status = Some(LoungePlayerStatus::Idle);
        return;
    }

    let same_video = explicit_video_id.is_none() || explicit_video_id == state.video_id;
    let preserve_prev = !is_now_playing || same_video;

    if let Some(vid) = explicit_video_id {
        state.video_id = Some(vid);
    }

    state.current_time_sec = if preserve_prev {
        explicit_current_time.or(state.current_time_sec)
    } else {
        explicit_current_time
    };
    state.duration_sec =
        if preserve_prev { explicit_duration.or(state.duration_sec) } else { explicit_duration };
    if let Some(status) = incoming_status {
        state.player_status = Some(status);
    }
}

fn parse_lounge_player_status(raw: &Value) -> Option<LoungePlayerStatus> {
    let code = parse_json_i64(raw)?;
    Some(match code {
        1 => LoungePlayerStatus::Playing,
        2 => LoungePlayerStatus::Paused,
        3 => LoungePlayerStatus::Buffering,
        _ => LoungePlayerStatus::Idle,
    })
}

fn sanitize_bounded_text(raw: &str, max_chars: usize) -> Option<String> {
    let cleaned: String = raw
        .chars()
        .filter_map(|ch| {
            if matches!(ch, '\n' | '\r' | '\t') {
                Some(' ')
            } else if ch.is_control() {
                None
            } else {
                Some(ch)
            }
        })
        .collect();
    let collapsed = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    let truncated: String = collapsed.chars().take(max_chars).collect();
    let trimmed = truncated.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

/// Builds the unauthenticated `YouTube` oEmbed JSON URL for a validated 11-char video ID.
#[must_use]
pub fn youtube_oembed_url(video_id: &str) -> Option<String> {
    let trimmed = video_id.trim();
    if !is_valid_youtube_video_id(trimmed) {
        return None;
    }
    Some(format!(
        "https://www.youtube.com/oembed?url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D{trimmed}&format=json"
    ))
}

/// Parses a `YouTube` oEmbed JSON payload into a sanitized title and optional channel/author name.
#[must_use]
pub fn parse_youtube_oembed_response(body: &str) -> Option<ParsedYouTubeOembed> {
    let root: Value = serde_json::from_str(body.trim()).ok()?;
    let obj = root.as_object()?;
    let title = obj
        .get("title")
        .and_then(Value::as_str)
        .and_then(|s| sanitize_bounded_text(s, MAX_OEMBED_TITLE_CHARS))?;
    let author_name = obj
        .get("author_name")
        .and_then(Value::as_str)
        .and_then(|s| sanitize_bounded_text(s, MAX_OEMBED_AUTHOR_CHARS));
    Some(ParsedYouTubeOembed { title, author_name })
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn frame_chunk(json: &str) -> String {
        format!("{}\n{json}\n", json.len())
    }

    #[test]
    fn youtube_oembed_url_and_parser_validate_and_sanitize() {
        assert_eq!(
            youtube_oembed_url("dQw4w9WgXcQ").as_deref(),
            Some(
                "https://www.youtube.com/oembed?url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3DdQw4w9WgXcQ&format=json"
            )
        );
        assert_eq!(youtube_oembed_url("not-a-valid-id!"), None);
        assert_eq!(youtube_oembed_url(""), None);

        let parsed = parse_youtube_oembed_response(
            r#"{"title":"  My\u0000 Talk\nTitle  ","author_name":"  Tech\tChannel ","type":"video"}"#,
        )
        .unwrap();
        assert_eq!(parsed.title, "My Talk Title");
        assert_eq!(parsed.author_name.as_deref(), Some("Tech Channel"));

        let no_author = parse_youtube_oembed_response(r#"{"title":"Solo Video"}"#).unwrap();
        assert_eq!(no_author.title, "Solo Video");
        assert_eq!(no_author.author_name, None);

        assert!(parse_youtube_oembed_response(r#"{"title":"   "}"#).is_none());
        assert!(parse_youtube_oembed_response("not json").is_none());
    }

    #[test]
    fn pairing_code_normalization_and_validation() {
        assert_eq!(normalize_pairing_code("123-456 789\u{00A0}012"), "123456789012");
        assert_eq!(parse_pairing_code("123-456-789-012").as_deref(), Some("123456789012"));
        assert_eq!(parse_pairing_code(" 123 456\u{00A0}789 ").as_deref(), Some("123456789"));
        assert_eq!(parse_pairing_code("1234-5678-9012-3456").as_deref(), Some("1234567890123456"));

        assert_eq!(parse_pairing_code(""), None);
        assert_eq!(parse_pairing_code("12345678"), None);
        assert_eq!(parse_pairing_code("12345678901234567"), None);
        assert_eq!(parse_pairing_code("123-456-78A-012"), None);
        // Non-ASCII digits must be rejected.
        assert_eq!(parse_pairing_code("١٢٣٤٥٦٧٨٩٠١٢"), None);
    }

    #[test]
    fn resume_start_seconds_bounds_and_sanitization() {
        assert!(compute_resume_start_seconds(0.0, Some(600)).abs() < 1e-9);
        assert!(compute_resume_start_seconds(0.005, Some(600)).abs() < 1e-9);
        assert!(compute_resume_start_seconds(0.029, Some(600)).abs() < 1e-9);
        assert!((compute_resume_start_seconds(0.03, Some(600)) - 18.0).abs() < 1e-6);
        assert!((compute_resume_start_seconds(0.5, Some(600)) - 300.0).abs() < 1e-6);
        assert!((compute_resume_start_seconds(0.979, Some(600)) - 587.4).abs() < 1e-6);
        assert!(compute_resume_start_seconds(0.98, Some(600)).abs() < 1e-9);
        assert!(compute_resume_start_seconds(0.99, Some(600)).abs() < 1e-9);
        assert!(compute_resume_start_seconds(0.5, None).abs() < 1e-9);
        assert!(compute_resume_start_seconds(0.5, Some(0)).abs() < 1e-9);
        assert!(compute_resume_start_seconds(0.5, Some(-100)).abs() < 1e-9);
        assert!(compute_resume_start_seconds(f64::NAN, Some(600)).abs() < 1e-9);
        assert!(compute_resume_start_seconds(f64::INFINITY, Some(600)).abs() < 1e-9);
        assert!(compute_resume_start_seconds(0.5, Some(10_000_000)).abs() < 1e-9);
    }

    #[test]
    fn format_lounge_seconds_and_playback_validation() {
        assert!(is_valid_playback_seconds(0.0));
        assert!(is_valid_playback_seconds(MAX_PLAYBACK_SECONDS));
        assert!(!is_valid_playback_seconds(-0.1));
        assert!(!is_valid_playback_seconds(MAX_PLAYBACK_SECONDS + 1.0));
        assert!(!is_valid_playback_seconds(f64::NAN));
        assert!(!is_valid_playback_seconds(f64::INFINITY));

        assert_eq!(format_lounge_seconds(90.0), "90");
        assert_eq!(format_lounge_seconds(125.5), "125.5");
        assert_eq!(format_lounge_seconds(12.345), "12.35");
        assert_eq!(format_lounge_seconds(-5.0), "0");
        assert_eq!(format_lounge_seconds(f64::NAN), "0");
    }

    #[test]
    fn parse_get_screen_response_extracts_sanitizes_and_redacts() {
        let json = r#"{"screen":{"screenId":"scr-1","loungeToken":"tok-secret-xyz","name":"Living\u0000 Room\n","expiration":"1750000000000"}}"#;
        let screen = parse_get_screen_response(json, 1_000).unwrap();
        assert_eq!(screen.screen_id, "scr-1");
        assert_eq!(screen.lounge_token, "tok-secret-xyz");
        assert_eq!(screen.name, "Living Room");
        assert_eq!(screen.expiration_ms, 1_750_000_000_000);

        let dbg = format!("{screen:?}");
        assert!(!dbg.contains("tok-secret-xyz"));
        assert!(dbg.contains("[REDACTED]"));

        // Minimal response falls back to default TV name and now_ms + DEFAULT_TOKEN_TTL_MS.
        let minimal = r#"{"screen":{"screenId":"scr-2","loungeToken":"tok-2"}}"#;
        let fallback = parse_get_screen_response(minimal, 5_000).unwrap();
        assert_eq!(fallback.name, DEFAULT_TV_NAME);
        assert_eq!(fallback.expiration_ms, 5_000 + DEFAULT_TOKEN_TTL_MS);

        // Missing screen object -> MissingScreen error.
        assert_eq!(parse_get_screen_response_result("{}", 0), Err(LoungeParseError::MissingScreen));
        assert_eq!(
            parse_get_screen_response_result("not json", 0),
            Err(LoungeParseError::InvalidJson)
        );

        // Reject control characters and oversized fields.
        assert_eq!(
            parse_get_screen_response_result(
                r#"{"screen":{"screenId":"scr\r\n1","loungeToken":"tok-1"}}"#,
                0,
            ),
            Err(LoungeParseError::InvalidScreenId)
        );
        let oversized = "a".repeat(MAX_LOUNGE_FIELD_LEN + 1);
        assert_eq!(
            parse_get_screen_response_result(
                &format!(r#"{{"screen":{{"screenId":"scr-1","loungeToken":"{oversized}"}}}}"#),
                0,
            ),
            Err(LoungeParseError::InvalidLoungeToken)
        );
    }

    #[test]
    fn parse_token_batch_and_availability_responses() {
        let json = r#"{"screens":[{"screenId":"other","loungeToken":"other-tok","expiration":"1700000000000"},{"screenId":"bad\nid","loungeToken":"tok-bad"},{"screenId":"scr-1","loungeToken":"fresh-tok-999","expiration":1900000000000}]}"#;
        let list = parse_lounge_token_batch_list(json, 1_000).unwrap();
        assert_eq!(list.len(), 2);

        let refreshed = parse_lounge_token_batch_response(json, Some("scr-1"), 1_000).unwrap();
        assert_eq!(refreshed.screen_id, "scr-1");
        assert_eq!(refreshed.lounge_token, "fresh-tok-999");
        assert_eq!(refreshed.expiration_ms, 1_900_000_000_000);
        let dbg = format!("{refreshed:?}");
        assert!(!dbg.contains("fresh-tok-999"));
        assert!(dbg.contains("[REDACTED]"));

        assert!(parse_lounge_token_batch_response(json, Some("missing"), 1_000).is_none());

        let online_json = r#"{"screens":[{"screenId":"scr-1","status":"online"}]}"#;
        let online_no_id_json = r#"{"screens":[{"status":"online"}]}"#;
        let offline_json = r#"{"screens":[{"screenId":"scr-1","status":"offline"}]}"#;
        let offline_no_id_json = r#"{"screens":[{"status":"offline"}]}"#;
        assert!(parse_availability_response(online_json, Some("scr-1")));
        assert!(parse_availability_response(online_json, None));
        assert!(parse_availability_response(online_no_id_json, Some("scr-1")));
        assert!(parse_availability_response(online_no_id_json, None));
        assert!(!parse_availability_response(offline_json, Some("scr-1")));
        assert!(!parse_availability_response(offline_no_id_json, Some("scr-1")));
        assert!(!parse_availability_response(online_json, Some("scr-2")));
        assert!(!parse_availability_response("{}", Some("scr-1")));
        assert!(parse_availability_response(r#"{"status":"ONLINE"}"#, None));
        assert!(parse_availability_response(r#"{"status":"ONLINE"}"#, Some("scr-1")));
        assert!(!parse_availability_response(
            r#"{"screenId":"scr-2","status":"ONLINE"}"#,
            Some("scr-1")
        ));
        assert_eq!(
            parse_availability_response_result("not json", None),
            Err(LoungeParseError::InvalidJson)
        );
    }

    #[test]
    fn parse_lounge_bind_chunks_reduces_events_and_redacts_debug() {
        let stream = format!(
            "{}{}{}{}",
            frame_chunk(r#"[[0,["c","SID-ABC","",8]],[1,["S","GSID-XYZ"]]]"#),
            frame_chunk(
                r#"[[2,["nowPlaying",{"videoId":"dQw4w9WgXcQ","currentTime":"42.5","duration":"213","state":"1"}]],[3,["onVolumeChanged",{"volume":"65","muted":"false"}]]]"#
            ),
            frame_chunk(r#"[[4,["onStateChange",{"currentTime":"55","state":"2"}]]]"#),
            frame_chunk(r#"[[5,["onStateChange",{"state":"3"}]]]"#),
        );
        let parsed = parse_lounge_bind_chunks(&stream);
        assert_eq!(parsed.sid.as_deref(), Some("SID-ABC"));
        assert_eq!(parsed.gsessionid.as_deref(), Some("GSID-XYZ"));
        assert_eq!(parsed.video_id.as_deref(), Some("dQw4w9WgXcQ"));
        assert!((parsed.current_time_sec.unwrap() - 55.0).abs() < 1e-6);
        assert!((parsed.duration_sec.unwrap() - 213.0).abs() < 1e-6);
        assert_eq!(parsed.player_status, Some(LoungePlayerStatus::Buffering));
        assert_eq!(parsed.volume, Some(65));
        assert!(!parsed.screen_disconnected);
        assert!(!parsed.playback_cleared);
        assert!(parsed.has_playback_update());

        let dbg = format!("{parsed:?}");
        assert!(!dbg.contains("SID-ABC"));
        assert!(!dbg.contains("GSID-XYZ"));
        assert!(dbg.contains("[REDACTED]"));
    }

    #[test]
    fn parse_lounge_bind_chunks_handles_framing_edges_and_security_guards() {
        // 1. Multi-line pretty-printed JSON + CRLF framing.
        let pretty =
            "[\n  [0, [\"c\", \"SID-PRETTY\", \"\", 8]],\n  [1, [\"S\", \"GSID-PRETTY\"]]\n]";
        let crlf_stream = format!("{}\r\n{pretty}\r\n", pretty.len());
        let parsed_pretty = parse_lounge_bind_chunks(&crlf_stream);
        assert_eq!(parsed_pretty.sid.as_deref(), Some("SID-PRETTY"));
        assert_eq!(parsed_pretty.gsessionid.as_deref(), Some("GSID-PRETTY"));
        assert!(!parsed_pretty.has_playback_update());

        // 2. Multi-byte UTF-8 / emoji payload framed by Unicode char count instead of byte count,
        //    plus unprefixed bracketed chunk containing escaped quotes and brackets in strings.
        let emoji_json = r#"[[0,["nowPlaying",{"videoId":"dQw4w9WgXcQ","title":"🎵 [日本語] \"🎬\"","currentTime":"18","duration":"120","state":"1"}]]]"#;
        let char_framed = format!("{}\n{emoji_json}\n", emoji_json.chars().count());
        let parsed_emoji = parse_lounge_bind_chunks(&char_framed);
        assert_eq!(parsed_emoji.player_status, Some(LoungePlayerStatus::Playing));
        assert_eq!(parsed_emoji.video_id.as_deref(), Some("dQw4w9WgXcQ"));
        assert!((parsed_emoji.current_time_sec.unwrap() - 18.0).abs() < 1e-6);

        let parsed_unprefixed = parse_lounge_bind_chunks(emoji_json);
        assert_eq!(parsed_unprefixed.video_id.as_deref(), Some("dQw4w9WgXcQ"));

        // 3. Truncated trailing chunk after valid chunk preserves earlier data without panicking.
        let truncated = format!(
            "{}500\n[[2,[\"nowPlaying\",{{\"videoId\":\"cut-off",
            frame_chunk(r#"[[0,["c","SID-OK","",8]],[1,["S","GSID-OK"]]]"#)
        );
        let parsed_trunc = parse_lounge_bind_chunks(&truncated);
        assert_eq!(parsed_trunc.sid.as_deref(), Some("SID-OK"));
        assert_eq!(parsed_trunc.gsessionid.as_deref(), Some("GSID-OK"));

        // 4. Control characters in SID / GSID and invalid videoId are rejected.
        let bad_ids = parse_lounge_bind_chunks(&frame_chunk(
            r#"[[0,["c","SID\r\nBAD","",8]],[1,["S","GSID\u0000BAD"]],[2,["nowPlaying",{"videoId":"bad id!","currentTime":"-10","duration":"999999999","state":"1"}]]]"#,
        ));
        assert!(bad_ids.sid.is_none());
        assert!(bad_ids.gsessionid.is_none());
        assert!(bad_ids.video_id.is_none());
        assert!(bad_ids.current_time_sec.unwrap().abs() < 1e-6);
        assert!((bad_ids.duration_sec.unwrap() - MAX_PLAYBACK_SECONDS).abs() < 1e-6);

        // 5. Empty nowPlaying clears playback; loungeScreenDisconnected sets flag; volume clamps.
        let cleared = parse_lounge_bind_chunks(&frame_chunk(r#"[[6,["nowPlaying",{}]]]"#));
        assert!(cleared.playback_cleared);
        assert_eq!(cleared.player_status, Some(LoungePlayerStatus::Idle));
        assert!(cleared.video_id.is_none());
        assert!(cleared.current_time_sec.unwrap().abs() < 1e-6);

        let disc = parse_lounge_bind_chunks(&frame_chunk(
            r#"[[5,["loungeScreenDisconnected",{}]],[6,["onVolumeChanged",{"volume":"180"}]]]"#,
        ));
        assert!(disc.screen_disconnected);
        assert_eq!(disc.volume, Some(100));
    }

    #[test]
    fn parse_lounge_bind_chunks_handles_zero_overflow_non_finite_and_trailing_idle() {
        // 0, usize-overflow, and f64-overflow length prefixes do not stall later valid chunks.
        let huge_prefix = "9".repeat(400);
        let c1 = r#"[[0,["c","SID-ZERO","",8]]]"#;
        let c2 = r#"[[1,["S","GSID-OVERFLOW"]]]"#;
        let zero_prefixed =
            format!("0\n{c1}\n99999999999999999999999999999999\n{huge_prefix}\n{c2}\n");
        let parsed_prefixes = parse_lounge_bind_chunks(&zero_prefixed);
        assert_eq!(parsed_prefixes.sid.as_deref(), Some("SID-ZERO"));
        assert_eq!(parsed_prefixes.gsessionid.as_deref(), Some("GSID-OVERFLOW"));

        // Non-finite numeric strings ("NaN", "Infinity", "-Infinity") are ignored safely.
        let non_finite = format!(
            "{}{}",
            frame_chunk(
                r#"[[0,["nowPlaying",{"videoId":"dQw4w9WgXcQ","currentTime":"42","duration":"180","state":"1"}]]]"#
            ),
            frame_chunk(
                r#"[[1,["onStateChange",{"currentTime":"NaN","duration":"Infinity","state":"2"}]]]"#
            ),
        );
        let parsed_nf = parse_lounge_bind_chunks(&non_finite);
        assert_eq!(parsed_nf.player_status, Some(LoungePlayerStatus::Paused));
        assert!((parsed_nf.current_time_sec.unwrap() - 42.0).abs() < 1e-6);
        assert!((parsed_nf.duration_sec.unwrap() - 180.0).abs() < 1e-6);

        // Trailing empty or idle onStateChange after nowPlaying: {} preserves playback_cleared.
        let cleared_then_empty = format!(
            "{}{}{}",
            frame_chunk(r#"[[0,["nowPlaying",{}]]]"#),
            frame_chunk(r#"[[1,["onStateChange",{}]]]"#),
            frame_chunk(r#"[[2,["onStateChange",{"state":"0"}]]]"#),
        );
        let parsed_cleared = parse_lounge_bind_chunks(&cleared_then_empty);
        assert!(parsed_cleared.playback_cleared);
        assert_eq!(parsed_cleared.player_status, Some(LoungePlayerStatus::Idle));
        assert!(parsed_cleared.video_id.is_none());

        // Subsequent active playback resets playback_cleared back to false.
        let resumed = format!(
            "{cleared_then_empty}{}",
            frame_chunk(
                r#"[[3,["nowPlaying",{"videoId":"dQw4w9WgXcQ","currentTime":"5","duration":"120","state":"1"}]]]"#
            ),
        );
        let parsed_resumed = parse_lounge_bind_chunks(&resumed);
        assert!(!parsed_resumed.playback_cleared);
        assert_eq!(parsed_resumed.video_id.as_deref(), Some("dQw4w9WgXcQ"));
    }

    #[test]
    fn parse_lounge_bind_chunks_resists_quadratic_malformed_inputs() {
        let adversarial_cases = [
            "[\n".repeat(50_000),
            "[\"\n".repeat(50_000),
            "500000\n[é\n".repeat(20_000),
            "50000\n[é\n".repeat(20_000),
            "999999\na\n".repeat(110_000),
        ];
        for payload in &adversarial_cases {
            let parsed = parse_lounge_bind_chunks(payload);
            assert!(parsed.sid.is_none());
            assert!(!parsed.has_playback_update());
        }
    }
}
