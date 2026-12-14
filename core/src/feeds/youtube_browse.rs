use std::collections::HashSet;

use anyhow::{Context, Result};
use chrono::{DateTime, SubsecRound, TimeDelta, Utc};
use serde_json::Value;
use url::Url;

use super::{MAX_PARSED_FEED_ENTRIES, parse_clock_duration_parts};
use crate::{
    media_urls,
    url_guard::{parse_public_url, resolve_and_validate_thumbnail_url},
};

const MAX_RELATIVE_TIME_UNITS: i64 = 100_000;
const MAX_YT_API_KEY_LEN: usize = 256;
const MAX_YT_CLIENT_VERSION_LEN: usize = 64;
const MAX_YT_CONTINUATION_LEN: usize = 4_096;
const MAX_JSON_SCAN_ATTEMPTS: usize = 32;
const MAX_JSON_STRING_WINDOW_BYTES: usize = 4 * 1024;
pub const DEFAULT_YOUTUBE_CLIENT_VERSION: &str = "2.20260101.00.00";

/// Validates a `YouTube` `InnerTube` API key (`^[A-Za-z0-9_-]{1,256}$`).
#[must_use]
pub fn is_valid_youtube_api_key(value: &str) -> bool {
    let trimmed = value.trim();
    !trimmed.is_empty()
        && trimmed.len() <= MAX_YT_API_KEY_LEN
        && trimmed.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
}

/// Validates a `YouTube` `InnerTube` client version (`^[A-Za-z0-9._-]{1,64}$`).
#[must_use]
pub fn is_valid_youtube_client_version(value: &str) -> bool {
    let trimmed = value.trim();
    !trimmed.is_empty()
        && trimmed.len() <= MAX_YT_CLIENT_VERSION_LEN
        && trimmed.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

/// Validates a `YouTube` browse continuation token (non-empty, `<= 4096` chars after trimming).
#[must_use]
pub fn is_valid_youtube_continuation_token(value: &str) -> bool {
    let trimmed = value.trim();
    !trimmed.is_empty() && trimmed.chars().count() <= MAX_YT_CONTINUATION_LEN
}

/// Builds the `POST /youtubei/v1/browse?key=...` endpoint URL for a validated `InnerTube` API key.
#[must_use]
pub fn build_youtube_browse_continuation_url(api_key: &str) -> Option<String> {
    let trimmed = api_key.trim();
    is_valid_youtube_api_key(trimmed)
        .then(|| format!("https://www.youtube.com/youtubei/v1/browse?key={trimmed}"))
}

/// Builds the JSON POST body for a `YouTube` `/youtubei/v1/browse` continuation request.
#[must_use]
pub fn build_youtube_browse_post_body(
    continuation: &str,
    client_version: Option<&str>,
) -> Option<String> {
    let clean_token = continuation.trim();
    if !is_valid_youtube_continuation_token(clean_token) {
        return None;
    }
    let clean_version = client_version
        .map(str::trim)
        .filter(|v| is_valid_youtube_client_version(v))
        .unwrap_or(DEFAULT_YOUTUBE_CLIENT_VERSION);
    let body = serde_json::json!({
        "context": {
            "client": {
                "clientName": "WEB",
                "clientVersion": clean_version,
                "hl": "en",
                "gl": "US",
            }
        },
        "continuation": clean_token,
    });
    Some(body.to_string())
}

/// Extracts the first valid `INNERTUBE_API_KEY` string from `YouTube` HTML.
#[must_use]
pub fn extract_innertube_api_key(html: &str) -> Option<String> {
    extract_validated_json_string_for_key(html, "INNERTUBE_API_KEY", is_valid_youtube_api_key)
}

/// Extracts the first valid `INNERTUBE_CLIENT_VERSION` string from `YouTube` HTML.
#[must_use]
pub fn extract_innertube_client_version(html: &str) -> Option<String> {
    extract_validated_json_string_for_key(
        html,
        "INNERTUBE_CLIENT_VERSION",
        is_valid_youtube_client_version,
    )
}

/// Extracts the raw balanced `ytInitialData` JSON object string from `YouTube` browse HTML.
#[must_use]
pub fn extract_yt_initial_data_json(html: &str) -> Option<String> {
    let mut budget = html.len().saturating_mul(2).max(65_536);
    for value_start in find_yt_initial_data_slices(html) {
        if budget == 0 {
            break;
        }
        let (maybe_obj, consumed) = scan_balanced_json_object_budgeted(value_start, budget);
        budget = budget.saturating_sub(consumed);
        if let Some(obj) = maybe_obj {
            return Some(obj.to_owned());
        }
    }
    None
}

/// Single video entry extracted from a `YouTube` channel `/videos` or `/playlist` browse payload.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct YouTubeBrowseItem {
    pub video_id: String,
    pub watch_url: Url,
    pub title: String,
    pub author: Option<String>,
    pub thumbnail_url: Option<String>,
    pub duration_secs: Option<i64>,
    pub published_at: Option<DateTime<Utc>>,
    pub is_short: bool,
}

/// Parsed page of videos plus optional pagination cursor and `InnerTube` client parameters.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct YouTubeBrowsePage {
    pub items: Vec<YouTubeBrowseItem>,
    pub continuation: Option<String>,
    pub api_key: Option<String>,
    pub client_version: Option<String>,
    pub channel_title: Option<String>,
}

/// Parses an initial `YouTube` channel `/videos` or `/playlist?list=...` HTML page.
///
/// Extracts `ytInitialData`, `INNERTUBE_API_KEY`, `INNERTUBE_CLIENT_VERSION`, video items, and
/// the continuation token (if more pages exist).
pub fn parse_youtube_browse_html(html: &str, now: DateTime<Utc>) -> Result<YouTubeBrowsePage> {
    parse_youtube_browse_html_with_options(html, now, false, None)
}

/// Parses an initial `YouTube` channel `/videos` or `/playlist?list=...` HTML page with explicit
/// playlist mode and optional default author fallback (applied only when `!is_playlist`).
pub fn parse_youtube_browse_html_with_options(
    html: &str,
    now: DateTime<Utc>,
    is_playlist: bool,
    default_author: Option<&str>,
) -> Result<YouTubeBrowsePage> {
    let initial_data = extract_yt_initial_data(html)
        .context("Could not find valid ytInitialData JSON in YouTube browse HTML")?;
    let api_key = extract_innertube_api_key(html);
    let client_version = extract_innertube_client_version(html);
    let channel_title = extract_browse_page_title(&initial_data, is_playlist);

    let effective_default =
        if is_playlist { None } else { default_author.map(str::trim).filter(|s| !s.is_empty()) };
    let mut collector = BrowseCollector::new(now, is_playlist, effective_default);
    collect_initial_browse_contents(&initial_data, &mut collector);

    Ok(YouTubeBrowsePage {
        items: collector.items,
        continuation: collector.continuation,
        api_key,
        client_version,
        channel_title,
    })
}

/// Like [`parse_youtube_browse_html_with_options`], accepting `now` as UTC Unix epoch seconds.
pub fn parse_youtube_browse_html_at_epoch(
    html: &str,
    now_epoch_secs: i64,
    is_playlist: bool,
    default_author: Option<&str>,
) -> Result<YouTubeBrowsePage> {
    let now = DateTime::from_timestamp(now_epoch_secs, 0)
        .context("Invalid UTC epoch timestamp for YouTube browse HTML parse")?;
    parse_youtube_browse_html_with_options(html, now, is_playlist, default_author)
}

/// Parses a `POST /youtubei/v1/browse` continuation JSON response, extracting appended video items
/// and the next continuation token (if more pages exist).
pub fn parse_youtube_browse_continuation(
    json_body: &str,
    now: DateTime<Utc>,
) -> Result<YouTubeBrowsePage> {
    parse_youtube_browse_continuation_with_options(json_body, now, false, None)
}

/// Like [`parse_youtube_browse_continuation_with_options`], accepting `now` as UTC Unix epoch
/// seconds.
pub fn parse_youtube_browse_continuation_at_epoch(
    json_body: &str,
    now_epoch_secs: i64,
    is_playlist: bool,
    default_author: Option<&str>,
) -> Result<YouTubeBrowsePage> {
    let now = DateTime::from_timestamp(now_epoch_secs, 0)
        .context("Invalid UTC epoch timestamp for YouTube browse continuation parse")?;
    parse_youtube_browse_continuation_with_options(json_body, now, is_playlist, default_author)
}

/// Like [`parse_youtube_browse_continuation`], accepting explicit playlist mode and optional
/// default author fallback (applied only when `!is_playlist`).
pub fn parse_youtube_browse_continuation_with_options(
    json_body: &str,
    now: DateTime<Utc>,
    is_playlist: bool,
    default_author: Option<&str>,
) -> Result<YouTubeBrowsePage> {
    let root: Value = serde_json::from_str(json_body)
        .context("Invalid JSON in YouTube browse continuation response")?;

    let effective_default =
        if is_playlist { None } else { default_author.map(str::trim).filter(|s| !s.is_empty()) };
    let mut collector = BrowseCollector::new(now, is_playlist, effective_default);
    collect_continuation_actions(&root, &mut collector);

    Ok(YouTubeBrowsePage {
        items: collector.items,
        continuation: collector.continuation,
        api_key: None,
        client_version: None,
        channel_title: None,
    })
}

/// Parses a `YouTube` badge clock duration such as `"13:39"`, `"1:02:05"`, or `"45"` into whole
/// seconds, ignoring non-numeric labels like `"SHORTS"`, `"LIVE"`, or `"UPCOMING"`.
#[must_use]
pub fn parse_clock_duration_secs(raw: &str) -> Option<i64> {
    parse_clock_duration_parts(raw, false).map(|(secs, _)| secs).filter(|&total| total > 0)
}

/// Parses relative `YouTube` timestamps into an approximate UTC timestamp relative to `now`.
///
/// Handles formats such as `"2 weeks ago"`, `"2w ago"`, `"3 months ago"`, `"1 year ago"`,
/// `"Streamed 4 days ago"`, and `"Premiered 3 hours ago"` (truncated to whole seconds).
#[must_use]
pub fn parse_relative_published_at(raw: &str, now: DateTime<Utc>) -> Option<DateTime<Utc>> {
    let base = now.trunc_subsecs(0);
    for segment in raw.split(['•', '·']) {
        if let Some(delta_secs) = parse_relative_segment_secs(segment)
            && let Some(delta) = TimeDelta::try_seconds(delta_secs)
            && let Some(ts) = base.checked_sub_signed(delta)
        {
            return Some(ts);
        }
    }
    None
}

/// Epoch-second wrapper over [`parse_relative_published_at`] safe for FFI callers.
#[must_use]
pub fn parse_relative_published_at_epoch_secs(raw: &str, now_epoch_secs: i64) -> Option<i64> {
    let now = DateTime::from_timestamp(now_epoch_secs, 0)?;
    parse_relative_published_at(raw, now).map(|dt| dt.timestamp())
}

fn parse_relative_segment_secs(raw: &str) -> Option<i64> {
    let lower = raw.trim().trim_end_matches('.').to_ascii_lowercase();
    let before_ago = lower.strip_suffix(" ago")?.trim();
    if before_ago.is_empty() {
        return None;
    }

    let tokens: Vec<&str> = before_ago.split_whitespace().collect();
    let last = *tokens.last()?;

    // Compact form like "2w", "3d", "5mo", "1y", "12h"
    let digit_len = last.bytes().take_while(u8::is_ascii_digit).count();
    if digit_len > 0 && digit_len < last.len() {
        let count: i64 = last[..digit_len].parse().ok()?;
        let unit = &last[digit_len..];
        return relative_unit_seconds(count, unit);
    }

    // Two-token form like "2 weeks", "Streamed 4 days", "Premiered 3 hours"
    if tokens.len() >= 2 {
        let prev = tokens[tokens.len() - 2];
        if !prev.is_empty() && prev.bytes().all(|b| b.is_ascii_digit()) {
            let count: i64 = prev.parse().ok()?;
            return relative_unit_seconds(count, last);
        }
    }

    None
}

fn relative_unit_seconds(count: i64, unit: &str) -> Option<i64> {
    if count <= 0 || count > MAX_RELATIVE_TIME_UNITS {
        return None;
    }
    let multiplier: i64 = match unit {
        "s" | "sec" | "secs" | "second" | "seconds" => 1,
        "m" | "min" | "mins" | "minute" | "minutes" => 60,
        "h" | "hr" | "hrs" | "hour" | "hours" => 3_600,
        "d" | "day" | "days" => 86_400,
        "w" | "wk" | "wks" | "week" | "weeks" => 7 * 86_400,
        "mo" | "mos" | "month" | "months" => 30 * 86_400,
        "y" | "yr" | "yrs" | "year" | "years" => 365 * 86_400,
        _ => return None,
    };
    count.checked_mul(multiplier)
}

fn find_yt_initial_data_slices(html: &str) -> Vec<&str> {
    const NEEDLE: &str = "ytInitialData";
    let mut slices = Vec::new();
    let mut cursor = 0usize;
    while slices.len() < MAX_JSON_SCAN_ATTEMPTS
        && let Some(rel) = html[cursor..].find(NEEDLE)
    {
        let name_start = cursor + rel;
        let name_end = name_start + NEEDLE.len();
        cursor = name_end;

        let prefix = html[..name_start].trim_end();
        let after_name = &html[name_end..];
        let rest_after_target = if let Some(before_var) = prefix.strip_suffix("var")
            && before_var
                .chars()
                .next_back()
                .is_none_or(|c| !c.is_ascii_alphanumeric() && c != '_' && c != '$')
            && html[prefix.len()..name_start].chars().any(char::is_whitespace)
        {
            Some(after_name)
        } else if let Some(quote) = prefix.chars().next_back().filter(|&c| c == '"' || c == '\'')
            && prefix[..prefix.len() - 1].trim_end().ends_with("window[")
            && let Some(after_q) = after_name.strip_prefix(quote)
            && let Some(after_bracket) = after_q.trim_start().strip_prefix(']')
        {
            Some(after_bracket)
        } else {
            None
        };

        if let Some(after_target) = rest_after_target
            && let Some(after_eq) = after_target.trim_start().strip_prefix('=')
        {
            let value_start = after_eq.trim_start();
            if value_start.starts_with('{') {
                slices.push(value_start);
            }
        }
    }
    slices
}

fn scan_balanced_json_object_budgeted(source: &str, max_bytes: usize) -> (Option<&str>, usize) {
    let bytes = source.as_bytes();
    if bytes.first() != Some(&b'{') || max_bytes == 0 {
        return (None, 0);
    }
    let limit = bytes.len().min(max_bytes);
    let mut depth = 0usize;
    let mut in_string = false;
    let mut escaped = false;
    for (idx, &b) in bytes.iter().enumerate().take(limit) {
        if in_string {
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                in_string = false;
            }
        } else {
            match b {
                b'"' => in_string = true,
                b'{' => depth += 1,
                b'}' => {
                    depth = depth.saturating_sub(1);
                    if depth == 0 {
                        return (Some(&source[..=idx]), idx + 1);
                    }
                }
                _ => {}
            }
        }
    }
    (None, limit)
}

fn scan_bounded_json_string(source: &str, max_bytes: usize) -> (Option<&str>, usize) {
    let bytes = source.as_bytes();
    if bytes.first() != Some(&b'"') {
        return (None, 0);
    }
    let limit = bytes.len().min(max_bytes);
    let mut escaped = false;
    for (idx, &b) in bytes.iter().enumerate().take(limit).skip(1) {
        if escaped {
            escaped = false;
        } else if b == b'\\' {
            escaped = true;
        } else if b == b'"' {
            return (Some(&source[..=idx]), idx + 1);
        }
    }
    (None, source.floor_char_boundary(limit))
}

fn extract_yt_initial_data(html: &str) -> Option<Value> {
    let mut budget = html.len().saturating_mul(2).max(65_536);
    for value_start in find_yt_initial_data_slices(html) {
        if budget == 0 {
            break;
        }
        let (maybe_obj, consumed) = scan_balanced_json_object_budgeted(value_start, budget);
        budget = budget.saturating_sub(consumed);
        if let Some(obj_slice) = maybe_obj
            && let Ok(parsed) = serde_json::from_str::<Value>(obj_slice)
            && parsed.is_object()
        {
            return Some(parsed);
        }
    }
    None
}

fn extract_validated_json_string_for_key(
    haystack: &str,
    key: &str,
    validator: fn(&str) -> bool,
) -> Option<String> {
    let needle = format!("\"{key}\"");
    let mut search_start = 0usize;
    let mut attempts = 0usize;
    while attempts < MAX_JSON_SCAN_ATTEMPTS
        && search_start < haystack.len()
        && let Some(rel) = haystack[search_start..].find(&needle)
    {
        attempts += 1;
        let after_key = search_start + rel + needle.len();
        let rest = haystack[after_key..].trim_start();
        if let Some(after_colon) = rest.strip_prefix(':') {
            let value_start = after_colon.trim_start();
            if value_start.starts_with('"') {
                let val_offset = haystack.len() - value_start.len();
                let (maybe_lit, consumed) =
                    scan_bounded_json_string(value_start, MAX_JSON_STRING_WINDOW_BYTES);
                if let Some(lit) = maybe_lit
                    && let Ok(decoded) = serde_json::from_str::<String>(lit)
                {
                    let trimmed = decoded.trim();
                    if !trimmed.is_empty() && validator(trimmed) {
                        return Some(trimmed.to_owned());
                    }
                }
                search_start = (val_offset + consumed).max(after_key);
                continue;
            }
        }
        search_start = after_key;
    }
    None
}

fn clean_browse_page_title(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let stripped = trimmed.strip_suffix(" - YouTube").unwrap_or(trimmed).trim();
    if stripped.is_empty()
        || stripped.eq_ignore_ascii_case("YouTube")
        || stripped.eq_ignore_ascii_case("YouTube Channel")
        || stripped.eq_ignore_ascii_case("YouTube Playlist")
    {
        return None;
    }
    Some(stripped.to_owned())
}

fn extract_browse_page_title(root: &Value, is_playlist: bool) -> Option<String> {
    let channel_meta =
        root.pointer("/metadata/channelMetadataRenderer/title").and_then(Value::as_str);
    let playlist_meta =
        root.pointer("/metadata/playlistMetadataRenderer/title").and_then(Value::as_str);
    let page_header = root.pointer("/header/pageHeaderRenderer/pageTitle").and_then(Value::as_str);
    let c4_header = root.pointer("/header/c4TabbedHeaderRenderer/title").and_then(Value::as_str);
    let playlist_header =
        root.pointer("/header/playlistHeaderRenderer/title/simpleText").and_then(Value::as_str);
    let microformat =
        root.pointer("/microformat/microformatDataRenderer/title").and_then(Value::as_str);

    let candidates = if is_playlist {
        [playlist_meta, playlist_header, page_header, channel_meta, c4_header, microformat]
    } else {
        [channel_meta, playlist_meta, page_header, c4_header, playlist_header, microformat]
    };
    candidates.into_iter().flatten().find_map(clean_browse_page_title)
}

struct BrowseCollector<'a> {
    now: DateTime<Utc>,
    is_playlist: bool,
    default_author: Option<&'a str>,
    items: Vec<YouTubeBrowseItem>,
    seen_ids: HashSet<String>,
    continuation: Option<String>,
}

impl<'a> BrowseCollector<'a> {
    fn new(now: DateTime<Utc>, is_playlist: bool, default_author: Option<&'a str>) -> Self {
        Self {
            now,
            is_playlist,
            default_author,
            items: Vec::new(),
            seen_ids: HashSet::new(),
            continuation: None,
        }
    }

    fn push_item(&mut self, mut item: YouTubeBrowseItem) {
        if self.items.len() >= MAX_PARSED_FEED_ENTRIES {
            return;
        }
        if item.author.is_none()
            && let Some(fallback) = self.default_author
        {
            item.author = Some(fallback.to_owned());
        }
        if self.seen_ids.insert(item.video_id.clone()) {
            self.items.push(item);
        }
    }

    fn record_continuation(&mut self, token: &str) {
        let trimmed = token.trim();
        if self.continuation.is_none() && is_valid_youtube_continuation_token(trimmed) {
            self.continuation = Some(trimmed.to_owned());
        }
    }
}

fn collect_initial_browse_contents(root: &Value, collector: &mut BrowseCollector<'_>) {
    let tabs = root
        .pointer("/contents/twoColumnBrowseResultsRenderer/tabs")
        .or_else(|| root.pointer("/contents/singleColumnBrowseResultsRenderer/tabs"))
        .and_then(Value::as_array);

    let Some(tabs) = tabs else {
        return;
    };

    let selected_tab = tabs
        .iter()
        .filter_map(|tab| tab.get("tabRenderer"))
        .find(|tr| tr.get("selected").and_then(Value::as_bool) == Some(true));

    if let Some(tab) = selected_tab {
        if let Some(content) = tab.get("content") {
            collect_content_node(content, collector);
        }
        return;
    }

    for tab in tabs {
        if let Some(content) = tab.pointer("/tabRenderer/content") {
            collect_content_node(content, collector);
            if !collector.items.is_empty() || collector.continuation.is_some() {
                break;
            }
        }
    }
}

fn collect_continuation_actions(root: &Value, collector: &mut BrowseCollector<'_>) {
    let mut has_append_action = false;
    for key in ["onResponseReceivedActions", "onResponseReceivedEndpoints"] {
        let Some(actions) = root.get(key).and_then(Value::as_array) else {
            continue;
        };
        for action in actions {
            if let Some(items) = action
                .pointer("/appendContinuationItemsAction/continuationItems")
                .and_then(Value::as_array)
            {
                has_append_action = true;
                collect_content_array(items, collector);
            }
        }
    }

    if has_append_action {
        return;
    }

    for key in ["onResponseReceivedActions", "onResponseReceivedEndpoints"] {
        let Some(actions) = root.get(key).and_then(Value::as_array) else {
            continue;
        };
        for action in actions {
            let Some(reload) = action.get("reloadContinuationItemsCommand") else {
                continue;
            };
            if reload
                .get("slot")
                .and_then(Value::as_str)
                .is_some_and(|s| s.eq_ignore_ascii_case("RELOAD_CONTINUATION_SLOT_HEADER"))
            {
                continue;
            }
            if let Some(items) = reload.get("continuationItems").and_then(Value::as_array) {
                collect_content_array(items, collector);
            }
        }
    }
}

fn collect_content_array(nodes: &[Value], collector: &mut BrowseCollector<'_>) {
    for node in nodes {
        collect_content_node(node, collector);
    }
}

fn collect_content_node(node: &Value, collector: &mut BrowseCollector<'_>) {
    let Some(obj) = node.as_object() else {
        return;
    };

    if let Some(lockup) = obj.get("lockupViewModel") {
        if let Some(item) = parse_lockup_view_model(lockup, collector.now, collector.is_playlist) {
            collector.push_item(item);
        }
        return;
    }

    for key in ["videoRenderer", "playlistVideoRenderer", "gridVideoRenderer"] {
        if let Some(renderer) = obj.get(key) {
            if let Some(item) = parse_legacy_video_renderer(renderer, collector.now) {
                collector.push_item(item);
            }
            return;
        }
    }

    if let Some(cont) = obj.get("continuationItemRenderer") {
        if let Some(token) = extract_continuation_token(cont) {
            collector.record_continuation(token);
        }
        return;
    }

    if let Some(content) = obj.get("richItemRenderer").and_then(|v| v.get("content")) {
        collect_content_node(content, collector);
    }
    if let Some(contents) =
        obj.get("richGridRow").and_then(|v| v.get("contents")).and_then(Value::as_array)
    {
        collect_content_array(contents, collector);
    }
    if let Some(contents) =
        obj.get("richGridRenderer").and_then(|v| v.get("contents")).and_then(Value::as_array)
    {
        collect_content_array(contents, collector);
    }
    if let Some(contents) =
        obj.get("sectionListRenderer").and_then(|v| v.get("contents")).and_then(Value::as_array)
    {
        let playlist_lists: Vec<&Value> = contents
            .iter()
            .flat_map(|section| {
                let direct = section.get("playlistVideoListRenderer");
                let nested = section
                    .get("itemSectionRenderer")
                    .and_then(|v| v.get("contents"))
                    .and_then(Value::as_array)
                    .into_iter()
                    .flatten()
                    .filter_map(|item| item.get("playlistVideoListRenderer"));
                direct.into_iter().chain(nested)
            })
            .collect();

        if playlist_lists.is_empty() {
            collect_content_array(contents, collector);
        } else {
            for list in playlist_lists {
                if let Some(list_contents) = list.get("contents").and_then(Value::as_array) {
                    collect_content_array(list_contents, collector);
                }
            }
        }
    }
    if let Some(contents) =
        obj.get("itemSectionRenderer").and_then(|v| v.get("contents")).and_then(Value::as_array)
    {
        collect_content_array(contents, collector);
    }
    if let Some(contents) = obj
        .get("playlistVideoListRenderer")
        .and_then(|v| v.get("contents"))
        .and_then(Value::as_array)
    {
        collect_content_array(contents, collector);
    }
    if let Some(items) =
        obj.get("gridRenderer").and_then(|v| v.get("items")).and_then(Value::as_array)
    {
        collect_content_array(items, collector);
    }
    if let Some(content) = obj.get("shelfRenderer").and_then(|v| v.get("content")) {
        collect_content_node(content, collector);
    }
    if let Some(items) = obj
        .get("expandedShelfContentsRenderer")
        .and_then(|v| v.get("items"))
        .and_then(Value::as_array)
    {
        collect_content_array(items, collector);
    }
}

fn extract_continuation_token(cont_renderer: &Value) -> Option<&str> {
    cont_renderer
        .pointer("/continuationEndpoint/continuationCommand/token")
        .or_else(|| {
            cont_renderer.pointer("/button/buttonRenderer/command/continuationCommand/token")
        })
        .and_then(Value::as_str)
        .or_else(|| {
            cont_renderer
                .pointer("/continuationEndpoint/commandExecutorCommand/commands")
                .and_then(Value::as_array)
                .and_then(|cmds| {
                    cmds.iter().find_map(|cmd| {
                        cmd.pointer("/continuationCommand/token").and_then(Value::as_str)
                    })
                })
        })
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

fn is_non_video_nav_url(nav_url: &str) -> bool {
    let trimmed = nav_url.trim();
    let is_http = trimmed.get(..7).is_some_and(|p| p.eq_ignore_ascii_case("http://"))
        || trimmed.get(..8).is_some_and(|p| p.eq_ignore_ascii_case("https://"));
    let lower_path = if is_http {
        Url::parse(trimmed).map_or_else(|_| String::new(), |u| u.path().to_ascii_lowercase())
    } else {
        trimmed.to_ascii_lowercase()
    };
    lower_path.starts_with("/playlist")
        || lower_path.starts_with("/channel/")
        || lower_path.starts_with("/@")
}

fn extract_video_id_from_nav_url(nav_url: &str) -> Option<String> {
    let trimmed = nav_url.trim();
    if trimmed.is_empty() {
        return None;
    }
    let parsed = if trimmed.starts_with("http://") || trimmed.starts_with("https://") {
        Url::parse(trimmed).ok()?
    } else {
        let base = Url::parse("https://www.youtube.com/").ok()?;
        base.join(trimmed).ok()?
    };
    media_urls::extract_youtube_video_id(&parsed)
}

fn parse_lockup_view_model(
    lockup: &Value,
    now: DateTime<Utc>,
    is_playlist: bool,
) -> Option<YouTubeBrowseItem> {
    let content_type = lockup.get("contentType").and_then(Value::as_str).map(str::trim);
    if let Some(ct) = content_type
        && !ct.is_empty()
    {
        let upper = ct.to_ascii_uppercase();
        if !upper.contains("VIDEO") && !upper.contains("SHORT") {
            return None;
        }
    }

    let nav_url = lockup
        .pointer("/rendererContext/commandContext/onTap/innertubeCommand/commandMetadata/webCommandMetadata/url")
        .and_then(Value::as_str);
    if nav_url.is_some_and(is_non_video_nav_url) {
        return None;
    }

    let video_id = lockup
        .get("contentId")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|id| media_urls::is_valid_youtube_video_id(id))
        .map(str::to_owned)
        .or_else(|| nav_url.and_then(extract_video_id_from_nav_url))?;
    let watch_url =
        parse_public_url(&format!("https://www.youtube.com/watch?v={video_id}")).ok()?;

    let has_short_type =
        content_type.is_some_and(|ct| ct.eq_ignore_ascii_case("LOCKUP_CONTENT_TYPE_SHORT"));
    let has_short_command = nav_url.is_some_and(is_shorts_url)
        || lockup
            .pointer("/rendererContext/commandContext/onTap/innertubeCommand/reelWatchEndpoint")
            .is_some();

    let meta = lockup.pointer("/metadata/lockupMetadataViewModel");
    let title = meta.and_then(|m| m.get("title")).and_then(extract_yt_text).unwrap_or_default();

    let avatar_author = meta
        .and_then(|m| m.pointer("/image/decoratedAvatarViewModel/a11yLabel"))
        .and_then(Value::as_str)
        .and_then(parse_channel_from_a11y_label);

    let (row_author, published_at) = meta
        .and_then(|m| m.pointer("/metadata/contentMetadataViewModel/metadataRows"))
        .and_then(Value::as_array)
        .map_or((None, None), |rows| extract_lockup_metadata_rows(rows, now, is_playlist));

    let author = avatar_author.or(row_author);

    let thumbnail_url = lockup
        .pointer("/contentImage/thumbnailViewModel/image/sources")
        .and_then(Value::as_array)
        .and_then(|sources| pick_largest_thumbnail_url(sources, &watch_url))
        .or_else(|| media_urls::youtube_thumbnail_url(&watch_url));

    let (duration_secs, overlay_is_short) = lockup
        .pointer("/contentImage/thumbnailViewModel/overlays")
        .and_then(Value::as_array)
        .map_or((None, false), |overlays| extract_lockup_duration_and_shorts(overlays));
    let is_short = has_short_type || has_short_command || overlay_is_short;

    Some(YouTubeBrowseItem {
        video_id,
        watch_url,
        title,
        author,
        thumbnail_url,
        duration_secs,
        published_at,
        is_short,
    })
}

fn parse_channel_from_a11y_label(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let lower = trimmed.to_ascii_lowercase();
    let prefix = "go to channel ";
    let rest = if lower.starts_with(prefix) { &trimmed[prefix.len()..] } else { trimmed };
    let cleaned = rest.trim();
    (!cleaned.is_empty()).then(|| cleaned.to_owned())
}

fn extract_lockup_metadata_rows(
    rows: &[Value],
    now: DateTime<Utc>,
    is_playlist: bool,
) -> (Option<String>, Option<DateTime<Utc>>) {
    let mut published_at: Option<DateTime<Utc>> = None;
    let mut author: Option<String> = None;

    for (row_idx, row) in rows.iter().enumerate() {
        let Some(parts) = row.get("metadataParts").and_then(Value::as_array) else {
            continue;
        };
        for (part_idx, part) in parts.iter().enumerate() {
            let a11y = part.get("accessibilityLabel").and_then(Value::as_str);
            let text_content = part.get("text").and_then(extract_yt_text);

            if published_at.is_none() {
                published_at =
                    a11y.and_then(|s| parse_relative_published_at(s, now)).or_else(|| {
                        text_content.as_deref().and_then(|s| parse_relative_published_at(s, now))
                    });
            }

            if author.is_none()
                && let Some(ref text) = text_content
                && is_candidate_lockup_author(
                    row_idx,
                    part_idx,
                    rows.len(),
                    parts.len(),
                    is_playlist,
                    part,
                    text,
                    now,
                )
            {
                author = Some(text.clone());
            }
        }
    }

    (author, published_at)
}

#[allow(clippy::too_many_arguments)]
fn is_candidate_lockup_author(
    row_idx: usize,
    part_idx: usize,
    total_rows: usize,
    parts_in_row: usize,
    is_playlist: bool,
    part: &Value,
    text: &str,
    now: DateTime<Utc>,
) -> bool {
    let trimmed = text.trim();
    if trimmed.is_empty()
        || looks_like_views_or_status(trimmed)
        || parse_relative_published_at(trimmed, now).is_some()
    {
        return false;
    }

    let has_command = part
        .pointer("/text/commandRuns")
        .and_then(Value::as_array)
        .is_some_and(|runs| !runs.is_empty());
    if has_command {
        return true;
    }

    // On playlists, row 0 part 0 carries the channel name even in a single 2-part row;
    // on channel pages, require >= 2 rows or >= 3 parts to avoid mistaking views/status.
    row_idx == 0 && part_idx == 0 && (is_playlist || total_rows >= 2 || parts_in_row >= 3)
}

fn looks_like_views_or_status(raw: &str) -> bool {
    let lower = raw.trim().to_ascii_lowercase();
    lower.ends_with(" views")
        || lower.ends_with(" view")
        || lower.ends_with(" watching")
        || lower == "no views"
        || lower == "live"
        || lower == "upcoming"
        || lower == "premiere"
        || lower == "premieres"
        || lower == "scheduled"
        || lower == "new"
        || lower.starts_with("members only")
        || lower.starts_with("scheduled ")
        || lower.starts_with("premieres ")
}

fn extract_lockup_duration_and_shorts(overlays: &[Value]) -> (Option<i64>, bool) {
    let mut duration_secs: Option<i64> = None;
    let mut is_short = false;

    for overlay in overlays {
        let badge_arrays = [
            overlay.pointer("/thumbnailBottomOverlayViewModel/badges").and_then(Value::as_array),
            overlay
                .pointer("/thumbnailOverlayBadgeViewModel/thumbnailBadges")
                .and_then(Value::as_array),
        ];
        for badges in badge_arrays.into_iter().flatten() {
            for badge in badges {
                let Some(vm) = badge.get("thumbnailBadgeViewModel") else {
                    continue;
                };
                if vm
                    .get("badgeStyle")
                    .and_then(Value::as_str)
                    .is_some_and(|s| s.to_ascii_uppercase().contains("SHORTS"))
                {
                    is_short = true;
                }
                if let Some(text) = vm.get("text").and_then(Value::as_str) {
                    if text.trim().eq_ignore_ascii_case("shorts") {
                        is_short = true;
                    } else if duration_secs.is_none() {
                        duration_secs = parse_clock_duration_secs(text);
                    }
                }
            }
        }
    }

    (duration_secs, is_short)
}

fn parse_legacy_video_renderer(renderer: &Value, now: DateTime<Utc>) -> Option<YouTubeBrowseItem> {
    if renderer.get("isPlayable").and_then(Value::as_bool) == Some(false) {
        return None;
    }
    let video_id = renderer.get("videoId").and_then(Value::as_str)?.trim().to_owned();
    if !media_urls::is_valid_youtube_video_id(&video_id) {
        return None;
    }
    let watch_url =
        parse_public_url(&format!("https://www.youtube.com/watch?v={video_id}")).ok()?;

    let title = renderer.get("title").and_then(extract_yt_text).unwrap_or_default();

    let mut is_short = renderer
        .pointer("/navigationEndpoint/commandMetadata/webCommandMetadata/url")
        .and_then(Value::as_str)
        .is_some_and(is_shorts_url)
        || renderer.pointer("/navigationEndpoint/reelWatchEndpoint").is_some();

    let mut duration_secs =
        parse_length_seconds_value(renderer.get("lengthSeconds")).or_else(|| {
            renderer
                .get("lengthText")
                .and_then(extract_yt_text)
                .as_deref()
                .and_then(parse_clock_duration_secs)
        });

    if let Some(overlays) = renderer.get("thumbnailOverlays").and_then(Value::as_array) {
        for overlay in overlays {
            let Some(ts) = overlay.get("thumbnailOverlayTimeStatusRenderer") else {
                continue;
            };
            if ts
                .get("style")
                .and_then(Value::as_str)
                .is_some_and(|s| s.eq_ignore_ascii_case("SHORTS"))
            {
                is_short = true;
            }
            if let Some(text) = ts.get("text").and_then(extract_yt_text) {
                if text.trim().eq_ignore_ascii_case("shorts") {
                    is_short = true;
                } else if duration_secs.is_none() {
                    duration_secs = parse_clock_duration_secs(&text);
                }
            }
        }
    }

    let published_at = renderer
        .get("publishedTimeText")
        .and_then(extract_yt_text)
        .as_deref()
        .and_then(|s| parse_relative_published_at(s, now))
        .or_else(|| {
            renderer.pointer("/videoInfo/runs").and_then(Value::as_array).and_then(|runs| {
                runs.iter()
                    .filter_map(|r| r.get("text").and_then(Value::as_str))
                    .find_map(|s| parse_relative_published_at(s, now))
            })
        });

    let author = renderer
        .get("shortBylineText")
        .and_then(extract_yt_text)
        .or_else(|| renderer.get("ownerText").and_then(extract_yt_text))
        .or_else(|| renderer.get("longBylineText").and_then(extract_yt_text));

    let thumbnail_url = renderer
        .pointer("/thumbnail/thumbnails")
        .and_then(Value::as_array)
        .and_then(|thumbs| pick_largest_thumbnail_url(thumbs, &watch_url))
        .or_else(|| media_urls::youtube_thumbnail_url(&watch_url));

    Some(YouTubeBrowseItem {
        video_id,
        watch_url,
        title,
        author,
        thumbnail_url,
        duration_secs,
        published_at,
        is_short,
    })
}

fn parse_length_seconds_value(val: Option<&Value>) -> Option<i64> {
    let val = val?;
    let parsed =
        val.as_i64().or_else(|| val.as_str().and_then(|s| s.trim().parse::<i64>().ok()))?;
    (parsed > 0).then_some(parsed)
}

fn pick_largest_thumbnail_url(sources: &[Value], watch_url: &Url) -> Option<String> {
    let mut best: Option<(i64, String)> = None;
    for src in sources {
        let Some(raw) = src.get("url").and_then(Value::as_str) else {
            continue;
        };
        let Some(resolved) = resolve_and_validate_thumbnail_url(raw, Some(watch_url)) else {
            continue;
        };
        let width = src.get("width").and_then(Value::as_i64).unwrap_or(0);
        if best.as_ref().is_none_or(|(best_w, _)| width >= *best_w) {
            best = Some((width, resolved));
        }
    }
    best.map(|(_, url)| url)
}

fn extract_yt_text(val: &Value) -> Option<String> {
    if let Some(s) = val.as_str() {
        let trimmed = s.trim();
        return (!trimmed.is_empty()).then(|| trimmed.to_owned());
    }
    if let Some(content) = val.get("content").and_then(Value::as_str) {
        let trimmed = content.trim();
        if !trimmed.is_empty() {
            return Some(trimmed.to_owned());
        }
    }
    if let Some(simple) = val.get("simpleText").and_then(Value::as_str) {
        let trimmed = simple.trim();
        if !trimmed.is_empty() {
            return Some(trimmed.to_owned());
        }
    }
    if let Some(runs) = val.get("runs").and_then(Value::as_array) {
        let mut combined = String::new();
        for run in runs {
            if let Some(t) = run.get("text").and_then(Value::as_str) {
                combined.push_str(t);
            }
        }
        let trimmed = combined.trim();
        if !trimmed.is_empty() {
            return Some(trimmed.to_owned());
        }
    }
    None
}

fn is_shorts_url(raw: &str) -> bool {
    raw.to_ascii_lowercase().contains("/shorts/")
}

#[cfg(test)]
#[allow(clippy::unwrap_used, clippy::too_many_lines)]
mod tests {
    use chrono::TimeZone as _;

    use super::*;

    fn fixed_now() -> DateTime<Utc> {
        Utc.with_ymd_and_hms(2026, 4, 15, 12, 0, 0).unwrap()
    }

    #[test]
    fn test_parse_clock_duration_secs() {
        assert_eq!(parse_clock_duration_secs("45"), Some(45));
        assert_eq!(parse_clock_duration_secs("13:39"), Some(13 * 60 + 39));
        assert_eq!(parse_clock_duration_secs("1:02:05"), Some(3_600 + 2 * 60 + 5));
        assert_eq!(parse_clock_duration_secs(" 0:30 "), Some(30));
        assert_eq!(parse_clock_duration_secs("0:00"), None);
        assert_eq!(parse_clock_duration_secs("SHORTS"), None);
        assert_eq!(parse_clock_duration_secs("LIVE"), None);
        assert_eq!(parse_clock_duration_secs("UPCOMING"), None);
        assert_eq!(parse_clock_duration_secs("1:65"), None);
        assert_eq!(parse_clock_duration_secs("1:02:03:04"), None);
        assert_eq!(parse_clock_duration_secs(""), None);
    }

    #[test]
    fn test_parse_relative_published_at() {
        let now = fixed_now();
        assert_eq!(
            parse_relative_published_at("2 hours ago", now),
            Some(now - TimeDelta::hours(2))
        );
        assert_eq!(parse_relative_published_at("3 days ago", now), Some(now - TimeDelta::days(3)));
        assert_eq!(
            parse_relative_published_at("2 weeks ago", now),
            Some(now - TimeDelta::days(14))
        );
        assert_eq!(parse_relative_published_at("2w ago", now), Some(now - TimeDelta::days(14)));
        assert_eq!(
            parse_relative_published_at("5 months ago", now),
            Some(now - TimeDelta::days(150))
        );
        assert_eq!(
            parse_relative_published_at("1 year ago", now),
            Some(now - TimeDelta::days(365))
        );
        assert_eq!(
            parse_relative_published_at("Streamed 4 days ago", now),
            Some(now - TimeDelta::days(4))
        );
        assert_eq!(
            parse_relative_published_at("Premiered 3 hours ago", now),
            Some(now - TimeDelta::hours(3))
        );
        assert_eq!(
            parse_relative_published_at("1.2M views • 3 weeks ago", now),
            Some(now - TimeDelta::days(21))
        );
        assert_eq!(parse_relative_published_at("1.2M views", now), None);
        assert_eq!(parse_relative_published_at("Scheduled for May 1, 2026", now), None);
    }

    #[test]
    fn test_parse_channel_lockup_html_with_brace_in_string_and_shorts() {
        let now = fixed_now();
        let html = r#"<!DOCTYPE html><html><head><script>
            ytcfg.set({"INNERTUBE_API_KEY":"AIzaSyTestKey_123","INNERTUBE_CLIENT_VERSION":"2.20260401.00.00"});
        </script></head><body><script>
            var ytInitialData = {
              "metadata": {
                "channelMetadataRenderer": { "title": "3Blue1Brown" }
              },
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [
                    { "tabRenderer": { "title": "Home", "selected": false, "content": {
                        "richGridRenderer": { "contents": [
                          { "continuationItemRenderer": { "continuationEndpoint": { "continuationCommand": { "token": "WRONG_UNSELECTED_TAB_TOKEN" } } } }
                        ] }
                    } } },
                    { "tabRenderer": {
                        "title": "Videos",
                        "selected": true,
                        "content": {
                          "richGridRenderer": {
                            "contents": [
                              {
                                "richItemRenderer": {
                                  "content": {
                                    "lockupViewModel": {
                                      "contentId": "zqzk43bSdDI",
                                      "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                                      "metadata": {
                                        "lockupMetadataViewModel": {
                                          "title": { "content": "Brace }; inside title still parses" },
                                          "metadata": {
                                            "contentMetadataViewModel": {
                                              "metadataRows": [
                                                {
                                                  "metadataParts": [
                                                    { "text": { "content": "1.2M views" } },
                                                    { "text": { "content": "2 weeks ago" } }
                                                  ]
                                                }
                                              ]
                                            }
                                          }
                                        }
                                      },
                                      "contentImage": {
                                        "thumbnailViewModel": {
                                          "image": {
                                            "sources": [
                                              { "url": "https://i.ytimg.com/vi/zqzk43bSdDI/default.jpg", "width": 120 },
                                              { "url": "https://i.ytimg.com/vi/zqzk43bSdDI/maxresdefault.jpg", "width": 1280 }
                                            ]
                                          },
                                          "overlays": [
                                            {
                                              "thumbnailBottomOverlayViewModel": {
                                                "badges": [
                                                  { "thumbnailBadgeViewModel": { "text": "13:39" } }
                                                ]
                                              }
                                            }
                                          ]
                                        }
                                      },
                                      "rendererContext": {
                                        "commandContext": {
                                          "onTap": {
                                            "innertubeCommand": {
                                              "commandMetadata": {
                                                "webCommandMetadata": { "url": "/watch?v=zqzk43bSdDI" }
                                              }
                                            }
                                          }
                                        }
                                      }
                                    }
                                  }
                                }
                              },
                              {
                                "richItemRenderer": {
                                  "content": {
                                    "lockupViewModel": {
                                      "contentId": "shortVid123",
                                      "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                                      "metadata": {
                                        "lockupMetadataViewModel": {
                                          "title": { "content": "Quick Short Clip" },
                                          "metadata": {
                                            "contentMetadataViewModel": {
                                              "metadataRows": [
                                                { "metadataParts": [ { "accessibilityLabel": "3 days ago", "text": { "content": "3d ago" } } ] }
                                              ]
                                            }
                                          }
                                        }
                                      },
                                      "contentImage": {
                                        "thumbnailViewModel": {
                                          "image": { "sources": [] },
                                          "overlays": [
                                            {
                                              "thumbnailBottomOverlayViewModel": {
                                                "badges": [
                                                  { "thumbnailBadgeViewModel": { "text": "SHORTS" } }
                                                ]
                                              }
                                            }
                                          ]
                                        }
                                      },
                                      "rendererContext": {
                                        "commandContext": {
                                          "onTap": {
                                            "innertubeCommand": {
                                              "commandMetadata": {
                                                "webCommandMetadata": { "url": "/shorts/shortVid123" }
                                              }
                                            }
                                          }
                                        }
                                      }
                                    }
                                  }
                                }
                              },
                              {
                                "continuationItemRenderer": {
                                  "continuationEndpoint": {
                                    "continuationCommand": { "token": "PAGE2_TOKEN_ABC" }
                                  }
                                }
                              }
                            ]
                          }
                        }
                    } }
                  ]
                }
              },
              "topbar": {
                "continuationItemRenderer": {
                  "continuationEndpoint": { "continuationCommand": { "token": "SIDEBAR_TOKEN_IGNORE" } }
                }
              }
            };</script></body></html>"#;

        let page = parse_youtube_browse_html(html, now).unwrap();
        assert_eq!(page.api_key.as_deref(), Some("AIzaSyTestKey_123"));
        assert_eq!(page.client_version.as_deref(), Some("2.20260401.00.00"));
        assert_eq!(page.channel_title.as_deref(), Some("3Blue1Brown"));
        assert_eq!(page.continuation.as_deref(), Some("PAGE2_TOKEN_ABC"));
        assert_eq!(page.items.len(), 2);

        let v1 = &page.items[0];
        assert_eq!(v1.video_id, "zqzk43bSdDI");
        assert_eq!(v1.watch_url.as_str(), "https://www.youtube.com/watch?v=zqzk43bSdDI");
        assert_eq!(v1.title, "Brace }; inside title still parses");
        assert_eq!(v1.author, None);
        assert_eq!(
            v1.thumbnail_url.as_deref(),
            Some("https://i.ytimg.com/vi/zqzk43bSdDI/maxresdefault.jpg")
        );
        assert_eq!(v1.duration_secs, Some(13 * 60 + 39));
        assert_eq!(v1.published_at, Some(now - TimeDelta::days(14)));
        assert!(!v1.is_short);

        let v2 = &page.items[1];
        assert_eq!(v2.video_id, "shortVid123");
        assert_eq!(v2.watch_url.as_str(), "https://www.youtube.com/watch?v=shortVid123");
        assert!(v2.is_short);
        assert_eq!(v2.duration_secs, None);
        assert_eq!(v2.published_at, Some(now - TimeDelta::days(3)));
        assert_eq!(
            v2.thumbnail_url.as_deref(),
            Some("https://i.ytimg.com/vi/shortVid123/hqdefault.jpg")
        );
    }

    #[test]
    fn test_parse_playlist_lockup_and_legacy_renderers_window_assignment() {
        let now = fixed_now();
        let html = r#"<html><body><script>
            window["ytInitialData"] = {
              "metadata": { "playlistMetadataRenderer": { "title": "Essence of Linear Algebra" } },
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [
                    {
                      "tabRenderer": {
                        "selected": true,
                        "content": {
                          "sectionListRenderer": {
                            "contents": [
                              {
                                "itemSectionRenderer": {
                                  "contents": [
                                    {
                                      "playlistVideoListRenderer": {
                                        "contents": [
                                          {
                                            "lockupViewModel": {
                                              "contentId": "fNk_zzaMoSs",
                                              "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                                              "metadata": {
                                                "lockupMetadataViewModel": {
                                                  "title": { "content": "Vectors, what even are they?" },
                                                  "image": {
                                                    "decoratedAvatarViewModel": {
                                                      "a11yLabel": "Go to channel 3Blue1Brown"
                                                    }
                                                  },
                                                  "metadata": {
                                                    "contentMetadataViewModel": {
                                                      "metadataRows": [
                                                        { "metadataParts": [ { "text": { "content": "3Blue1Brown" } } ] },
                                                        { "metadataParts": [ { "text": { "content": "9M views" } }, { "text": { "content": "Streamed 5 months ago" } } ] }
                                                      ]
                                                    }
                                                  }
                                                }
                                              },
                                              "contentImage": {
                                                "thumbnailViewModel": {
                                                  "image": { "sources": [ { "url": "https://i.ytimg.com/vi/fNk_zzaMoSs/hqdefault.jpg" } ] },
                                                  "overlays": [
                                                    {
                                                      "thumbnailOverlayBadgeViewModel": {
                                                        "thumbnailBadges": [
                                                          { "thumbnailBadgeViewModel": { "text": "9:52" } }
                                                        ]
                                                      }
                                                    }
                                                  ]
                                                }
                                              }
                                            }
                                          },
                                          {
                                            "playlistVideoRenderer": {
                                              "videoId": "k7RM-ot2NWY",
                                              "title": { "runs": [ { "text": "Linear combinations, span, and basis vectors" } ] },
                                              "shortBylineText": { "runs": [ { "text": "3Blue1Brown" } ] },
                                              "lengthSeconds": "599",
                                              "videoInfo": { "runs": [ { "text": "5M views" }, { "text": " • " }, { "text": "1 year ago" } ] },
                                              "thumbnail": {
                                                "thumbnails": [
                                                  { "url": "https://i.ytimg.com/vi/k7RM-ot2NWY/default.jpg" },
                                                  { "url": "https://i.ytimg.com/vi/k7RM-ot2NWY/hqdefault.jpg" }
                                                ]
                                              }
                                            }
                                          },
                                          {
                                            "continuationItemRenderer": {
                                              "continuationEndpoint": {
                                                "continuationCommand": { "token": "PL_NEXT_TOKEN" }
                                              }
                                            }
                                          }
                                        ]
                                      }
                                    }
                                  ]
                                }
                              }
                            ]
                          }
                        }
                      }
                    }
                  ]
                }
              }
            };
        </script></body></html>"#;

        let page = parse_youtube_browse_html(html, now).unwrap();
        assert_eq!(page.channel_title.as_deref(), Some("Essence of Linear Algebra"));
        assert_eq!(page.continuation.as_deref(), Some("PL_NEXT_TOKEN"));
        assert_eq!(page.items.len(), 2);

        assert_eq!(page.items[0].video_id, "fNk_zzaMoSs");
        assert_eq!(page.items[0].author.as_deref(), Some("3Blue1Brown"));
        assert_eq!(page.items[0].duration_secs, Some(9 * 60 + 52));
        assert_eq!(page.items[0].published_at, Some(now - TimeDelta::days(150)));

        assert_eq!(page.items[1].video_id, "k7RM-ot2NWY");
        assert_eq!(page.items[1].title, "Linear combinations, span, and basis vectors");
        assert_eq!(page.items[1].author.as_deref(), Some("3Blue1Brown"));
        assert_eq!(page.items[1].duration_secs, Some(599));
        assert_eq!(page.items[1].published_at, Some(now - TimeDelta::days(365)));
    }

    #[test]
    fn test_parse_continuation_json_with_legacy_video_renderer_and_short() {
        let now = fixed_now();
        let json = r#"{
          "onResponseReceivedActions": [
            {
              "appendContinuationItemsAction": {
                "continuationItems": [
                  {
                    "richItemRenderer": {
                      "content": {
                        "videoRenderer": {
                          "videoId": "dQw4w9WgXcQ",
                          "title": { "simpleText": "Classic Legacy Video" },
                          "lengthText": { "simpleText": "1:02:05" },
                          "publishedTimeText": { "simpleText": "2 years ago" },
                          "shortBylineText": { "runs": [ { "text": "Rick Astley" } ] },
                          "thumbnail": {
                            "thumbnails": [
                              { "url": "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg" }
                            ]
                          },
                          "navigationEndpoint": {
                            "commandMetadata": {
                              "webCommandMetadata": { "url": "/watch?v=dQw4w9WgXcQ" }
                            }
                          }
                        }
                      }
                    }
                  },
                  {
                    "richItemRenderer": {
                      "content": {
                        "videoRenderer": {
                          "videoId": "abcDEF12345",
                          "title": { "runs": [ { "text": "Legacy Short" } ] },
                          "navigationEndpoint": {
                            "commandMetadata": {
                              "webCommandMetadata": { "url": "/shorts/abcDEF12345" }
                            }
                          }
                        }
                      }
                    }
                  },
                  {
                    "continuationItemRenderer": {
                      "continuationEndpoint": {
                        "continuationCommand": { "token": "PAGE3_TOKEN_XYZ" }
                      }
                    }
                  }
                ]
              }
            }
          ]
        }"#;

        let page = parse_youtube_browse_continuation(json, now).unwrap();
        assert_eq!(page.continuation.as_deref(), Some("PAGE3_TOKEN_XYZ"));
        assert_eq!(page.items.len(), 2);

        assert_eq!(page.items[0].video_id, "dQw4w9WgXcQ");
        assert_eq!(page.items[0].title, "Classic Legacy Video");
        assert_eq!(page.items[0].author.as_deref(), Some("Rick Astley"));
        assert_eq!(page.items[0].duration_secs, Some(3_600 + 2 * 60 + 5));
        assert_eq!(page.items[0].published_at, Some(now - TimeDelta::days(730)));
        assert!(!page.items[0].is_short);

        assert_eq!(page.items[1].video_id, "abcDEF12345");
        assert!(page.items[1].is_short);
        assert_eq!(page.items[1].watch_url.as_str(), "https://www.youtube.com/watch?v=abcDEF12345");
    }

    #[test]
    fn test_playlist_section_list_ignores_sibling_recommendation_continuation_and_unplayable() {
        let now = fixed_now();
        let html = r#"<html><body><script>
            var ytInitialData = {
              "metadata": { "playlistMetadataRenderer": { "title": "Short Playlist" } },
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "selected": true,
                      "content": {
                        "sectionListRenderer": {
                          "contents": [
                            {
                              "itemSectionRenderer": {
                                "contents": [
                                  {
                                    "playlistVideoListRenderer": {
                                      "contents": [
                                        {
                                          "playlistVideoRenderer": {
                                            "videoId": "playable001",
                                            "isPlayable": true,
                                            "title": { "simpleText": "Playable Video" },
                                            "ownerText": { "simpleText": "SimpleText Creator" },
                                            "lengthSeconds": "120"
                                          }
                                        },
                                        {
                                          "playlistVideoRenderer": {
                                            "videoId": "deleted0001",
                                            "isPlayable": false,
                                            "title": { "runs": [ { "text": "[Deleted video]" } ] }
                                          }
                                        }
                                      ]
                                    }
                                  },
                                  {
                                    "continuationItemRenderer": {
                                      "continuationEndpoint": {
                                        "continuationCommand": { "token": "ITEM_SECTION_SIBLING_TOKEN" }
                                      }
                                    }
                                  }
                                ]
                              }
                            },
                            {
                              "continuationItemRenderer": {
                                "continuationEndpoint": {
                                  "continuationCommand": { "token": "RECOMMENDED_VIDEOS_TOKEN" }
                                }
                              }
                            },
                            {
                              "itemSectionRenderer": {
                                "contents": [
                                  {
                                    "shelfRenderer": {
                                      "content": {
                                        "expandedShelfContentsRenderer": {
                                          "items": [
                                            {
                                              "videoRenderer": {
                                                "videoId": "recVideo999",
                                                "title": { "simpleText": "Recommended Video Should Be Ignored" }
                                              }
                                            }
                                          ]
                                        }
                                      }
                                    }
                                  }
                                ]
                              }
                            }
                          ]
                        }
                      }
                    }
                  }]
                }
              }
            };
        </script></body></html>"#;

        let page = parse_youtube_browse_html(html, now).unwrap();
        assert_eq!(page.continuation, None);
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].video_id, "playable001");
        assert_eq!(page.items[0].author.as_deref(), Some("SimpleText Creator"));
    }

    #[test]
    fn test_continuation_skips_reload_header_slot_and_prefers_append_action() {
        let now = fixed_now();

        // 1. Header reload alone produces no items and no continuation token.
        let header_only = r#"{
          "onResponseReceivedActions": [
            {
              "reloadContinuationItemsCommand": {
                "slot": "RELOAD_CONTINUATION_SLOT_HEADER",
                "continuationItems": [
                  {
                    "videoRenderer": {
                      "videoId": "hdrVid00001",
                      "title": { "simpleText": "Header Promo Video" }
                    }
                  },
                  {
                    "continuationItemRenderer": {
                      "continuationEndpoint": {
                        "continuationCommand": { "token": "HEADER_RELOAD_TOKEN" }
                      }
                    }
                  }
                ]
              }
            }
          ]
        }"#;
        let page_header = parse_youtube_browse_continuation(header_only, now).unwrap();
        assert_eq!(page_header.items.len(), 0);
        assert_eq!(page_header.continuation, None);

        // 2. Header reload appearing before appendContinuationItemsAction is ignored in favor of append.
        let header_and_append = r#"{
          "onResponseReceivedActions": [
            {
              "reloadContinuationItemsCommand": {
                "slot": "RELOAD_CONTINUATION_SLOT_HEADER",
                "continuationItems": [
                  {
                    "continuationItemRenderer": {
                      "continuationEndpoint": {
                        "continuationCommand": { "token": "HEADER_TOKEN_IGNORE" }
                      }
                    }
                  }
                ]
              }
            },
            {
              "appendContinuationItemsAction": {
                "continuationItems": [
                  {
                    "videoRenderer": {
                      "videoId": "appVid00002",
                      "title": { "simpleText": "Appended Video" },
                      "longBylineText": { "simpleText": "Long Byline Author" }
                    }
                  },
                  {
                    "continuationItemRenderer": {
                      "continuationEndpoint": {
                        "continuationCommand": { "token": "APPEND_NEXT_TOKEN" }
                      }
                    }
                  }
                ]
              }
            }
          ]
        }"#;
        let page_append = parse_youtube_browse_continuation(header_and_append, now).unwrap();
        assert_eq!(page_append.items.len(), 1);
        assert_eq!(page_append.items[0].video_id, "appVid00002");
        assert_eq!(page_append.items[0].author.as_deref(), Some("Long Byline Author"));
        assert_eq!(page_append.continuation.as_deref(), Some("APPEND_NEXT_TOKEN"));

        // 3. Body reload without appendContinuationItemsAction still extracts videos and token.
        let body_reload = r#"{
          "onResponseReceivedActions": [
            {
              "reloadContinuationItemsCommand": {
                "slot": "RELOAD_CONTINUATION_SLOT_BODY",
                "continuationItems": [
                  {
                    "videoRenderer": {
                      "videoId": "bodyVid0003",
                      "title": { "simpleText": "Body Reload Video" }
                    }
                  },
                  {
                    "continuationItemRenderer": {
                      "continuationEndpoint": {
                        "continuationCommand": { "token": "BODY_NEXT_TOKEN" }
                      }
                    }
                  }
                ]
              }
            }
          ]
        }"#;
        let page_body = parse_youtube_browse_continuation(body_reload, now).unwrap();
        assert_eq!(page_body.items.len(), 1);
        assert_eq!(page_body.items[0].video_id, "bodyVid0003");
        assert_eq!(page_body.continuation.as_deref(), Some("BODY_NEXT_TOKEN"));
    }

    #[test]
    fn test_parse_rich_grid_row_wrapped_entries() {
        let now = fixed_now();
        let html = r#"<html><body><script>
            var ytInitialData = {
              "contents": {
                "twoColumnBrowseResultsRenderer": {
                  "tabs": [{
                    "tabRenderer": {
                      "selected": true,
                      "content": {
                        "richGridRenderer": {
                          "contents": [
                            {
                              "richItemRenderer": {
                                "content": {
                                  "richGridRow": {
                                    "contents": [
                                      {
                                        "richItemRenderer": {
                                          "content": {
                                            "videoRenderer": {
                                              "videoId": "rowVid00001",
                                              "title": { "simpleText": "Row Video 1" },
                                              "lengthText": { "simpleText": "5:10" }
                                            }
                                          }
                                        }
                                      },
                                      {
                                        "richItemRenderer": {
                                          "content": {
                                            "lockupViewModel": {
                                              "contentId": "rowVid00002",
                                              "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                                              "metadata": {
                                                "lockupMetadataViewModel": {
                                                  "title": { "content": "Row Video 2" }
                                                }
                                              }
                                            }
                                          }
                                        }
                                      }
                                    ]
                                  }
                                }
                              }
                            },
                            {
                              "richGridRow": {
                                "contents": [
                                  {
                                    "richItemRenderer": {
                                      "content": {
                                        "videoRenderer": {
                                          "videoId": "rowVid00003",
                                          "title": { "simpleText": "Direct Row Video 3" }
                                        }
                                      }
                                    }
                                  }
                                ]
                              }
                            },
                            {
                              "continuationItemRenderer": {
                                "continuationEndpoint": {
                                  "continuationCommand": { "token": "ROW_NEXT_TOKEN" }
                                }
                              }
                            }
                          ]
                        }
                      }
                    }
                  }]
                }
              }
            };
        </script></body></html>"#;

        let page = parse_youtube_browse_html(html, now).unwrap();
        let ids: Vec<&str> = page.items.iter().map(|i| i.video_id.as_str()).collect();
        assert_eq!(ids, vec!["rowVid00001", "rowVid00002", "rowVid00003"]);
        assert_eq!(page.continuation.as_deref(), Some("ROW_NEXT_TOKEN"));
    }

    #[test]
    fn test_extract_json_string_for_key_skips_empty_and_whitespace_matches() {
        let now = fixed_now();
        let html = r#"<!DOCTYPE html><html><head><script>
            var bootstrap = {"INNERTUBE_API_KEY":"","INNERTUBE_CLIENT_VERSION":"   "};
            ytcfg.set({"INNERTUBE_API_KEY":"  ","INNERTUBE_CLIENT_VERSION":""});
            ytcfg.set({"INNERTUBE_API_KEY":"AIzaRealKey_999","INNERTUBE_CLIENT_VERSION":"2.20260415.01.00"});
        </script></head><body><script>
            var ytInitialData = {"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[]}}};
        </script></body></html>"#;

        let page = parse_youtube_browse_html(html, now).unwrap();
        assert_eq!(page.api_key.as_deref(), Some("AIzaRealKey_999"));
        assert_eq!(page.client_version.as_deref(), Some("2.20260415.01.00"));
    }

    #[test]
    fn test_browse_page_title_strips_youtube_suffix_and_rejects_generic_titles() {
        let now = fixed_now();
        let html_suffix = r#"<!DOCTYPE html><html><body><script>
            var ytInitialData = {
                "metadata": {"channelMetadataRenderer": {"title": "3Blue1Brown - YouTube"}},
                "contents": {"twoColumnBrowseResultsRenderer": {"tabs": []}}
            };
        </script></body></html>"#;
        let page_suffix = parse_youtube_browse_html(html_suffix, now).unwrap();
        assert_eq!(page_suffix.channel_title.as_deref(), Some("3Blue1Brown"));

        let html_generic = r#"<!DOCTYPE html><html><body><script>
            var ytInitialData = {
                "metadata": {"channelMetadataRenderer": {"title": "YouTube"}},
                "header": {"pageHeaderRenderer": {"pageTitle": "YouTube Channel"}},
                "contents": {"twoColumnBrowseResultsRenderer": {"tabs": []}}
            };
        </script></body></html>"#;
        let page_generic = parse_youtube_browse_html(html_generic, now).unwrap();
        assert_eq!(page_generic.channel_title, None);
    }

    #[test]
    fn test_playlist_title_priority_non_video_lockups_and_api_key_skip() {
        let now = fixed_now();
        let html = r#"<!DOCTYPE html><html><body><script>
            ytcfg.set({"INNERTUBE_API_KEY": "bad key!", "INNERTUBE_CLIENT_VERSION": "bad ver"});
            ytcfg.set({"INNERTUBE_API_KEY": "GOOD_KEY_123", "INNERTUBE_CLIENT_VERSION": "2.20260401.00.00"});
            var ytInitialData = {
                "metadata": {
                    "channelMetadataRenderer": {"title": "Channel Title"},
                    "playlistMetadataRenderer": {"title": "Playlist Title"}
                },
                "contents": {"twoColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {
                    "selected": true,
                    "content": {"richGridRenderer": {"contents": [
                        {"richItemRenderer": {"content": {"lockupViewModel": {
                            "contentId": "dQw4w9WgXcQ",
                            "contentType": "LOCKUP_CONTENT_TYPE_GAME",
                            "metadata": {"lockupMetadataViewModel": {"title": {"content": "Not A Video"}}}
                        }}}},
                        {"richItemRenderer": {"content": {"lockupViewModel": {
                            "contentId": "aircAruvnKk",
                            "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                            "metadata": {"lockupMetadataViewModel": {
                                "title": {"content": "Real Video"},
                                "metadata": {"contentMetadataViewModel": {"metadataRows": [
                                    {"metadataParts": [
                                        {"text": {"content": "3Blue1Brown"}},
                                        {"text": {"content": "2 weeks ago"}}
                                    ]}
                                ]}}
                            }}
                        }}}}
                    ]}}
                }}]}}
            };
        </script></body></html>"#;
        let page = parse_youtube_browse_html_with_options(html, now, true, None).unwrap();
        assert_eq!(page.channel_title.as_deref(), Some("Playlist Title"));
        assert_eq!(page.api_key.as_deref(), Some("GOOD_KEY_123"));
        assert_eq!(page.client_version.as_deref(), Some("2.20260401.00.00"));
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].video_id, "aircAruvnKk");
        assert_eq!(page.items[0].author.as_deref(), Some("3Blue1Brown"));
    }

    #[test]
    fn test_adversarial_linear_time_yt_initial_data_and_innertube_key() {
        let nested_initial = "var ytInitialData={".repeat(5_000);
        assert_eq!(extract_yt_initial_data_json(&nested_initial), None);
        assert!(parse_youtube_browse_html(&nested_initial, fixed_now()).is_err());

        let escaped_keys = "\"INNERTUBE_API_KEY\":\"\\\"INNERTUBE_API_KEY\":\"\\\"".repeat(2_000);
        assert_eq!(extract_innertube_api_key(&escaped_keys), None);
        let unclosed_keys =
            format!("\"INNERTUBE_API_KEY\":\"{}", "\\\"INNERTUBE_API_KEY\\\":\\\"".repeat(2_000));
        assert_eq!(extract_innertube_api_key(&unclosed_keys), None);

        assert!(is_non_video_nav_url("HTTPS://WWW.YOUTUBE.COM/playlist?list=PL123"));
        assert!(is_non_video_nav_url("HTTP://youtube.com/@handle"));
    }
}
