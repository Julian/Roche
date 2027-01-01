use std::{cmp::Ordering, collections::HashMap};

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::{
    UtcDateTime,
    fetch_error::clean_single_line_text,
    identity::{canonicalize_sync_url, canonicalize_url_match_key},
    url_guard::{MAX_SYNC_URL_LEN, has_ascii_control_byte, parse_public_url},
};

/// Top-level `entries.metadata_json` key storing inline-link `"Found in"` provenance sources.
pub const ENTRY_FOUND_IN_META_KEY: &str = "found_in";

/// Maximum number of provenance sources retained per entry inside `entries.metadata_json`.
pub(crate) const MAX_FOUND_IN_SOURCES: usize = 20;

const MAX_FOUND_IN_TITLE_CHARS: usize = 512;
const MAX_FOUND_IN_SOURCE_NAME_CHARS: usize = 256;
const MAX_FOUND_IN_ENTRY_ID_CHARS: usize = 256;
const MAX_FOUND_IN_SAVED_AT_BYTES: usize = 64;

/// Provenance record describing the article, board story, or podcast episode where an inline
/// link was encountered and queued. Persisted inside `entries.metadata_json["found_in"]`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct FoundInSource {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub entry_id: Option<String>,
    pub title: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub source_name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub saved_at: Option<String>,
}

impl FoundInSource {
    /// Returns a sanitized, bounded copy of this provenance record, or `None` when `title` is
    /// blank or neither a valid `entry_id` nor a valid public HTTP(S) `url` remains.
    #[must_use]
    pub fn normalized(&self) -> Option<Self> {
        let title = clean_single_line_text(&self.title, MAX_FOUND_IN_TITLE_CHARS)?;
        let entry_id = self
            .entry_id
            .as_deref()
            .map(str::trim)
            .filter(|s| {
                !s.is_empty()
                    && s.len() <= MAX_FOUND_IN_ENTRY_ID_CHARS * 4
                    && s.chars().nth(MAX_FOUND_IN_ENTRY_ID_CHARS).is_none()
                    && !s.chars().any(|c| c.is_control() || c.is_whitespace())
            })
            .map(str::to_owned);
        let url = self
            .url
            .as_deref()
            .map(str::trim)
            .filter(|raw| !raw.is_empty() && raw.len() <= MAX_SYNC_URL_LEN)
            .and_then(|raw| parse_public_url(raw).ok())
            .map(String::from)
            .filter(|u| u.len() <= MAX_SYNC_URL_LEN);
        if entry_id.is_none() && url.is_none() {
            return None;
        }
        let source_name = self
            .source_name
            .as_deref()
            .and_then(|s| clean_single_line_text(s, MAX_FOUND_IN_SOURCE_NAME_CHARS));
        let saved_at = self
            .saved_at
            .as_deref()
            .map(str::trim)
            .filter(|s| {
                !s.is_empty()
                    && s.len() <= MAX_FOUND_IN_SAVED_AT_BYTES
                    && !has_ascii_control_byte(s)
            })
            .and_then(|s| UtcDateTime::parse_rfc3339(s).ok())
            .map(UtcDateTime::to_rfc3339_secs);
        Some(Self { entry_id, title, url, source_name, saved_at })
    }
}

/// Returns `true` when `source` refers to the target entry itself.
///
/// When both `source.entry_id` and `target_entry_id` are non-empty, identity is decided strictly
/// by trimmed `entry_id` equality (distinct `entry_id`s sharing a URL, such as podcast episodes
/// sharing a show homepage URL, are never treated as self-references). Only when at least one
/// `entry_id` is absent or blank does it fall back to comparing `url` via `canonicalize_sync_url`
/// or `canonicalize_url_match_key`.
#[must_use]
pub fn is_self_reference(
    source: &FoundInSource,
    target_entry_id: Option<&str>,
    target_url: Option<&str>,
) -> bool {
    let src_id = source.entry_id.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let tgt_id = target_entry_id.map(str::trim).filter(|s| !s.is_empty());
    if let (Some(a), Some(b)) = (src_id, tgt_id) {
        return a == b;
    }

    let src_url = source.url.as_deref().map(str::trim).filter(|s| !s.is_empty());
    let tgt_url = target_url.map(str::trim).filter(|s| !s.is_empty());
    if let (Some(a), Some(b)) = (src_url, tgt_url) {
        let canon_a = canonicalize_sync_url(a);
        let canon_b = canonicalize_sync_url(b);
        if !canon_a.is_empty() && canon_a == canon_b {
            return true;
        }
        if let (Some(key_a), Some(key_b)) =
            (canonicalize_url_match_key(a), canonicalize_url_match_key(b))
            && key_a == key_b
        {
            return true;
        }
    }

    false
}

fn parse_found_in_value(value: &Value) -> Option<FoundInSource> {
    let obj = value.as_object()?;
    let title = obj.get("title").and_then(Value::as_str)?;
    let entry_id = obj.get("entry_id").and_then(Value::as_str).map(str::to_owned);
    let url = obj.get("url").and_then(Value::as_str).map(str::to_owned);
    let source_name = obj.get("source_name").and_then(Value::as_str).map(str::to_owned);
    let saved_at = obj.get("saved_at").and_then(Value::as_str).map(str::to_owned);
    FoundInSource { entry_id, title: title.to_owned(), url, source_name, saved_at }.normalized()
}

fn found_in_url_dedup_key(url: &str) -> Option<String> {
    canonicalize_url_match_key(url).or_else(|| {
        let canon = canonicalize_sync_url(url);
        (!canon.is_empty()).then_some(canon)
    })
}

fn url_scheme_rank(url: &str) -> u8 {
    if url.as_bytes().get(..8).is_some_and(|p| p.eq_ignore_ascii_case(b"https://")) {
        0
    } else if url.as_bytes().get(..7).is_some_and(|p| p.eq_ignore_ascii_case(b"http://")) {
        1
    } else {
        2
    }
}

fn pick_preferred_url(a: String, b: String) -> String {
    let ord = url_scheme_rank(&a)
        .cmp(&url_scheme_rank(&b))
        .then_with(|| a.len().cmp(&b.len()))
        .then_with(|| a.cmp(&b));
    if ord.is_le() { a } else { b }
}

fn cmp_saved_at_str(a: &str, b: &str) -> Ordering {
    match (UtcDateTime::parse_rfc3339_trimmed(a), UtcDateTime::parse_rfc3339_trimmed(b)) {
        (Some(ta), Some(tb)) => ta.cmp(&tb).then_with(|| a.cmp(b)),
        (Some(_), None) => Ordering::Less,
        (None, Some(_)) => Ordering::Greater,
        (None, None) => a.cmp(b),
    }
}

fn cmp_opt_saved_at(a: Option<&str>, b: Option<&str>) -> Ordering {
    match (a, b) {
        (Some(x), Some(y)) => cmp_saved_at_str(x, y),
        (Some(_), None) => Ordering::Less,
        (None, Some(_)) => Ordering::Greater,
        (None, None) => Ordering::Equal,
    }
}

fn cmp_opt_str_some_first(a: Option<&str>, b: Option<&str>) -> Ordering {
    match (a, b) {
        (Some(x), Some(y)) => x.cmp(y),
        (Some(_), None) => Ordering::Less,
        (None, Some(_)) => Ordering::Greater,
        (None, None) => Ordering::Equal,
    }
}

fn cmp_found_in_order(a: &FoundInSource, b: &FoundInSource) -> Ordering {
    cmp_opt_saved_at(a.saved_at.as_deref(), b.saved_at.as_deref())
        .then_with(|| cmp_opt_str_some_first(a.entry_id.as_deref(), b.entry_id.as_deref()))
        .then_with(|| cmp_opt_str_some_first(a.url.as_deref(), b.url.as_deref()))
        .then_with(|| a.title.cmp(&b.title))
        .then_with(|| cmp_opt_str_some_first(a.source_name.as_deref(), b.source_name.as_deref()))
}

fn pick_earliest_saved_at(a: Option<String>, b: Option<String>) -> Option<String> {
    match (a, b) {
        (Some(x), Some(y)) => {
            if cmp_saved_at_str(&x, &y).is_le() {
                Some(x)
            } else {
                Some(y)
            }
        }
        (x, y) => x.or(y),
    }
}

fn pick_richer_commutative(a: String, b: String) -> String {
    match a.chars().count().cmp(&b.chars().count()) {
        Ordering::Greater => a,
        Ordering::Less => b,
        Ordering::Equal => {
            if a <= b {
                a
            } else {
                b
            }
        }
    }
}

fn merge_two_sources(a: FoundInSource, b: FoundInSource) -> FoundInSource {
    let entry_id = match (a.entry_id, b.entry_id) {
        (Some(x), Some(y)) => Some(if x <= y { x } else { y }),
        (x, y) => x.or(y),
    };
    let url = match (a.url, b.url) {
        (Some(x), Some(y)) => Some(pick_preferred_url(x, y)),
        (x, y) => x.or(y),
    };
    let title = pick_richer_commutative(a.title, b.title);
    let source_name = match (a.source_name, b.source_name) {
        (Some(x), Some(y)) => Some(pick_richer_commutative(x, y)),
        (x, y) => x.or(y),
    };
    let saved_at = pick_earliest_saved_at(a.saved_at, b.saved_at);
    FoundInSource { entry_id, title, url, source_name, saved_at }
}

enum UrlOwner {
    Unique(String),
    Ambiguous,
}

fn merge_normalized_sources(items: impl Iterator<Item = FoundInSource>) -> Vec<FoundInSource> {
    // Phase 1: Partition normalized records into `by_id` (keyed by `entry_id`, never merging
    // distinct `entry_id`s) and `url_only` (keyed by canonical URL match key).
    let mut by_id: HashMap<String, FoundInSource> = HashMap::new();
    let mut url_only: HashMap<String, FoundInSource> = HashMap::new();

    for item in items {
        if let Some(eid) = item.entry_id.clone() {
            match by_id.remove(&eid) {
                Some(existing) => {
                    by_id.insert(eid, merge_two_sources(existing, item));
                }
                None => {
                    by_id.insert(eid, item);
                }
            }
        } else if let Some(url_key) = item.url.as_deref().and_then(found_in_url_dedup_key) {
            match url_only.remove(&url_key) {
                Some(existing) => {
                    url_only.insert(url_key, merge_two_sources(existing, item));
                }
                None => {
                    url_only.insert(url_key, item);
                }
            }
        }
    }

    // Phase 2: Coalesce each `url_only` record into `by_id` iff its URL match key maps to a
    // unique `entry_id` in `by_id`. Shared/ambiguous URLs (e.g. podcast show homepages shared by
    // multiple episodes) keep distinct episodes and URL-only records untouched.
    let mut url_owners: HashMap<String, UrlOwner> = HashMap::with_capacity(by_id.len());
    for (eid, src) in &by_id {
        if let Some(url_key) = src.url.as_deref().and_then(found_in_url_dedup_key) {
            url_owners
                .entry(url_key)
                .and_modify(|owner| *owner = UrlOwner::Ambiguous)
                .or_insert_with(|| UrlOwner::Unique(eid.clone()));
        }
    }

    let mut unmatched_url_only: Vec<FoundInSource> = Vec::new();
    for (url_key, u) in url_only {
        if let Some(UrlOwner::Unique(eid)) = url_owners.get(&url_key)
            && let Some(existing) = by_id.remove(eid)
        {
            by_id.insert(eid.clone(), merge_two_sources(existing, u));
        } else {
            unmatched_url_only.push(u);
        }
    }

    let mut out: Vec<FoundInSource> = by_id.into_values().chain(unmatched_url_only).collect();
    out.sort_by(cmp_found_in_order);
    out.truncate(MAX_FOUND_IN_SOURCES);
    out
}

/// Extracts and sanitizes `found_in` provenance sources from a parsed `entries.metadata_json`
/// JSON value.
#[must_use]
pub fn extract_found_in_from_value(meta: Option<&Value>) -> Vec<FoundInSource> {
    let Some(arr) = meta
        .and_then(Value::as_object)
        .and_then(|map| map.get(ENTRY_FOUND_IN_META_KEY))
        .and_then(Value::as_array)
    else {
        return Vec::new();
    };
    merge_normalized_sources(arr.iter().filter_map(parse_found_in_value))
}

/// Extracts and sanitizes `found_in` provenance sources from a serialized `entries.metadata_json`
/// string.
#[must_use]
pub fn extract_found_in_from_metadata_json(metadata_json: &str) -> Vec<FoundInSource> {
    let Ok(val) = serde_json::from_str::<Value>(metadata_json) else {
        return Vec::new();
    };
    extract_found_in_from_value(Some(&val))
}

/// Performs a commutative, associative, idempotent set-union of `FoundInSource` records.
///
/// Distinct `entry_id`s never merge with one another. URL-only provenance records deduplicate by
/// canonical URL match key and coalesce into a matching `entry_id` record iff that URL match key
/// uniquely identifies a single `entry_id`. Backfills blank optional fields, prefers `https://`
/// over `http://` when consolidating URL variants, retains the earliest UTC `saved_at`, orders
/// deterministically earliest first, and bounds the result to `MAX_FOUND_IN_SOURCES`.
#[must_use]
pub fn merge_found_in_lists(
    existing: &[FoundInSource],
    incoming: &[FoundInSource],
) -> Vec<FoundInSource> {
    merge_normalized_sources(
        existing.iter().chain(incoming.iter()).filter_map(FoundInSource::normalized),
    )
}

/// Unions `incoming` provenance sources into `metadata_json["found_in"]`, preserving all
/// unrelated metadata keys. Treats empty or whitespace-only `metadata_json` as `"{}"`.
#[must_use]
pub fn merge_found_in_into_metadata_json(
    metadata_json: &str,
    incoming: &[FoundInSource],
) -> String {
    let base = {
        let trimmed = metadata_json.trim();
        if trimmed.is_empty() { "{}" } else { trimmed }
    };
    let Ok(Value::Object(mut obj)) = serde_json::from_str::<Value>(base) else {
        let merged = merge_found_in_lists(&[], incoming);
        if merged.is_empty() {
            return "{}".to_owned();
        }
        let mut obj = serde_json::Map::new();
        if let Ok(val) = serde_json::to_value(&merged) {
            obj.insert(ENTRY_FOUND_IN_META_KEY.to_owned(), val);
        }
        return Value::Object(obj).to_string();
    };
    let existing: Vec<FoundInSource> = obj
        .get(ENTRY_FOUND_IN_META_KEY)
        .and_then(Value::as_array)
        .map_or_default(|arr| arr.iter().filter_map(parse_found_in_value).collect());
    let merged = merge_normalized_sources(
        existing.into_iter().chain(incoming.iter().filter_map(FoundInSource::normalized)),
    );
    if merged.is_empty() {
        if obj.remove(ENTRY_FOUND_IN_META_KEY).is_some() {
            return Value::Object(obj).to_string();
        }
        return base.to_owned();
    }
    if let Ok(val) = serde_json::to_value(&merged) {
        obj.insert(ENTRY_FOUND_IN_META_KEY.to_owned(), val);
    }
    Value::Object(obj).to_string()
}

/// CRDT union-merge of raw JSON `"found_in"` arrays.
#[must_use]
pub(crate) fn merge_found_in_json_arrays(existing: &[Value], incoming: &[Value]) -> Vec<Value> {
    merge_normalized_sources(
        existing.iter().chain(incoming.iter()).filter_map(parse_found_in_value),
    )
    .into_iter()
    .filter_map(|source| serde_json::to_value(source).ok())
    .collect()
}

/// Sanitizes `"found_in"` in place inside a mutable `entries.metadata_json` object, dropping
/// invalid/malformed records, deduplicating, bounding to [`MAX_FOUND_IN_SOURCES`], and removing
/// the key when no valid provenance remains.
pub(crate) fn sanitize_entry_metadata_found_in(metadata: &mut Value) {
    let Some(obj) = metadata.as_object_mut() else {
        return;
    };
    let Some(raw) = obj.get(ENTRY_FOUND_IN_META_KEY) else {
        return;
    };
    let sanitized = raw.as_array().map_or_default(|arr| merge_found_in_json_arrays(arr, &[]));
    if sanitized.is_empty() {
        obj.remove(ENTRY_FOUND_IN_META_KEY);
    } else {
        obj.insert(ENTRY_FOUND_IN_META_KEY.to_owned(), Value::Array(sanitized));
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn source(
        entry_id: Option<&str>,
        title: &str,
        url: Option<&str>,
        source_name: Option<&str>,
        saved_at: Option<&str>,
    ) -> FoundInSource {
        FoundInSource {
            entry_id: entry_id.map(str::to_owned),
            title: title.to_owned(),
            url: url.map(str::to_owned),
            source_name: source_name.map(str::to_owned),
            saved_at: saved_at.map(str::to_owned),
        }
    }

    #[test]
    fn normalization_strips_unsafe_urls_control_chars_and_bounds_text() {
        // Blank, whitespace-only, NUL-only, and C1-control-only titles are rejected.
        for bad_title in ["   ", "\x00\x00", "\u{0085}\u{0007}\x1b"] {
            assert_eq!(
                source(Some("e1"), bad_title, Some("https://example.com/a"), None, None)
                    .normalized(),
                None
            );
        }

        // Neither entry_id nor valid public URL -> dropped.
        assert_eq!(
            source(None, "Local Paper", Some("localpdf://doc-1"), None, None).normalized(),
            None
        );
        assert_eq!(
            source(Some("   "), "Loopback", Some("http://127.0.0.1/post"), None, None).normalized(),
            None
        );
        assert_eq!(source(None, "XSS", Some("javascript:alert(1)"), None, None).normalized(), None);
        assert_eq!(
            source(None, "Creds", Some("https://user:pass@example.com/a"), None, None).normalized(),
            None
        );
        assert_eq!(source(None, "No Locator", None, None, None).normalized(), None);

        // Control chars stripped & newlines/tabs/whitespace collapsed in title & source_name;
        // localpdf:// stripped while retaining entry_id.
        let cleaned = source(
            Some("  entry-pdf-1  "),
            "  My\x00 Local\n\tPaper   Title\u{0085}  ",
            Some("localpdf://doc-123"),
            Some("  Feed\r\nName\x00  "),
            Some(" 2026-12-28T11:20:00.987-05:00 "),
        )
        .normalized()
        .unwrap();
        assert_eq!(cleaned.entry_id.as_deref(), Some("entry-pdf-1"));
        assert_eq!(cleaned.title, "My Local Paper Title");
        assert_eq!(cleaned.url, None);
        assert_eq!(cleaned.source_name.as_deref(), Some("Feed Name"));
        assert_eq!(cleaned.saved_at.as_deref(), Some("2026-12-28T16:20:00Z"));

        // NUL-only source_name and private/tailnet URL drop cleanly to None.
        let private_url = source(
            Some("entry-2"),
            "Internal Note",
            Some("http://100.64.0.5/note"),
            Some("\x00\x00"),
            Some("2026-12-28T16:20:00+00:00"),
        )
        .normalized()
        .unwrap();
        assert_eq!(private_url.entry_id.as_deref(), Some("entry-2"));
        assert_eq!(private_url.url, None);
        assert_eq!(private_url.source_name, None);
        assert_eq!(private_url.saved_at.as_deref(), Some("2026-12-28T16:20:00Z"));

        // Overlong multi-byte title (512 chars) and source_name (256 chars) truncate cleanly.
        let long_title = format!("{}🦀extra", "a".repeat(511));
        let long_source = format!("{}éoverflow", "s".repeat(255));
        let bounded = source(
            None,
            &long_title,
            Some("  HTTPS://Example.COM:443/article?x=1  "),
            Some(&long_source),
            None,
        )
        .normalized()
        .unwrap();
        assert_eq!(bounded.title.chars().count(), 512);
        assert!(bounded.title.ends_with('🦀'));
        assert_eq!(bounded.source_name.as_deref().unwrap().chars().count(), 256);
        assert!(bounded.source_name.as_deref().unwrap().ends_with('é'));
        assert_eq!(bounded.url.as_deref(), Some("https://example.com/article?x=1"));
    }

    #[test]
    fn normalization_validates_entry_id_saved_at_and_url_length_guards() {
        // Invalid entry_ids (embedded whitespace, C0/C1 control chars, > 256 chars) are dropped.
        for bad_id in [
            "entry 1",
            "entry\t1",
            "entry\n1",
            "entry\u{00A0}1",
            "entry\x001",
            "entry\u{0085}1",
            "entry\u{009F}1",
            &"a".repeat(MAX_FOUND_IN_ENTRY_ID_CHARS + 1),
            &"🦀".repeat(MAX_FOUND_IN_ENTRY_ID_CHARS + 1),
        ] {
            let norm = source(Some(bad_id), "Title", Some("https://example.com/ok"), None, None)
                .normalized()
                .unwrap();
            assert_eq!(norm.entry_id, None, "bad_id={bad_id:?}");
        }

        // Exact 256-char ASCII and multi-byte entry_ids are accepted.
        for good_id in
            ["a".repeat(MAX_FOUND_IN_ENTRY_ID_CHARS), "🦀".repeat(MAX_FOUND_IN_ENTRY_ID_CHARS)]
        {
            let norm = source(Some(&good_id), "Title", None, None, None).normalized().unwrap();
            assert_eq!(norm.entry_id.as_deref(), Some(good_id.as_str()));
        }

        // Invalid / non-RFC3339 / annotated / control-containing / oversized saved_at drop to None.
        let long_ts = format!("2026-12-28T16:20:00.{}Z", "0".repeat(60));
        for bad_ts in [
            "2026-12-28",
            "not-a-timestamp",
            "2026-12-28T16:20:00Z[UTC]",
            "2026-12-28T16:20:00Z\x00",
            long_ts.as_str(),
        ] {
            let norm = source(Some("e1"), "Title", None, None, Some(bad_ts)).normalized().unwrap();
            assert_eq!(norm.saved_at, None, "bad_ts={bad_ts:?}");
        }

        // Oversized raw URL (> MAX_SYNC_URL_LEN) rejected pre-parse.
        let raw_over = format!("https://example.com/{}", "a".repeat(MAX_SYNC_URL_LEN));
        assert!(raw_over.len() > MAX_SYNC_URL_LEN);
        let norm_raw_over =
            source(Some("e1"), "Title", Some(&raw_over), None, None).normalized().unwrap();
        assert_eq!(norm_raw_over.url, None);

        // Raw URL <= MAX_SYNC_URL_LEN whose percent-encoded parsed form exceeds MAX_SYNC_URL_LEN
        // is rejected post-parse.
        let encoded_over = format!("https://example.com/{}", "é".repeat(400));
        assert!(encoded_over.len() <= MAX_SYNC_URL_LEN);
        let norm_enc_over =
            source(Some("e1"), "Title", Some(&encoded_over), None, None).normalized().unwrap();
        assert_eq!(norm_enc_over.url, None);
    }

    #[test]
    fn distinct_entry_ids_sharing_url_never_merge_and_ambiguous_url_only_stays_separate() {
        let ep1 = source(
            Some("ep-1"),
            "Episode 1: Compilers",
            Some("https://podcast.example.com/"),
            Some("Systems Cast"),
            Some("2026-12-28T10:00:00Z"),
        );
        let ep2 = source(
            Some("ep-2"),
            "Episode 2: Linkers",
            Some("https://podcast.example.com/"),
            Some("Systems Cast"),
            Some("2026-12-28T11:00:00Z"),
        );
        let url_only = source(
            None,
            "Systems Cast Homepage",
            Some("http://www.podcast.example.com/?utm_source=rss#top"),
            Some("Systems Cast"),
            Some("2026-12-28T09:00:00Z"),
        );

        let merged_forward =
            merge_found_in_lists(std::slice::from_ref(&ep1), std::slice::from_ref(&ep2));
        let merged_reverse =
            merge_found_in_lists(std::slice::from_ref(&ep2), std::slice::from_ref(&ep1));
        assert_eq!(merged_forward, merged_reverse);
        assert_eq!(merged_forward.len(), 2);
        assert_eq!(merged_forward[0].entry_id.as_deref(), Some("ep-1"));
        assert_eq!(merged_forward[0].title, "Episode 1: Compilers");
        assert_eq!(merged_forward[1].entry_id.as_deref(), Some("ep-2"));
        assert_eq!(merged_forward[1].title, "Episode 2: Linkers");

        // Adding a URL-only record for the shared show homepage must NOT coalesce into either episode.
        let with_url_first = merge_found_in_lists(&merged_forward, std::slice::from_ref(&url_only));
        let with_url_second =
            merge_found_in_lists(std::slice::from_ref(&url_only), &merged_reverse);
        assert_eq!(with_url_first, with_url_second);
        assert_eq!(with_url_first.len(), 3);
        assert_eq!(with_url_first[0].entry_id, None);
        assert_eq!(with_url_first[1].entry_id.as_deref(), Some("ep-1"));
        assert_eq!(with_url_first[2].entry_id.as_deref(), Some("ep-2"));
    }

    #[test]
    fn coalesces_url_variants_and_prefers_https_over_http_in_both_orders() {
        let http_board = source(
            None,
            "Why Software Takes So Long",
            Some("http://www.Example.com/software-takes-so-long/?utm_source=hn#comments"),
            Some("Hacker News"),
            Some("2026-12-28T16:20:00+00:00"),
        );
        let https_promoted = source(
            Some("entry-123"),
            "Why Software Takes So Long",
            Some("HTTPS://EXAMPLE.COM:443/software-takes-so-long"),
            None,
            Some("2026-12-28T16:25:00Z"),
        );

        let ab = merge_found_in_lists(
            std::slice::from_ref(&http_board),
            std::slice::from_ref(&https_promoted),
        );
        let ba = merge_found_in_lists(&[https_promoted], &[http_board]);
        assert_eq!(ab, ba);
        assert_eq!(ab.len(), 1);
        assert_eq!(ab[0].entry_id.as_deref(), Some("entry-123"));
        assert_eq!(ab[0].url.as_deref(), Some("https://example.com/software-takes-so-long"));
        assert_eq!(ab[0].source_name.as_deref(), Some("Hacker News"));
        assert_eq!(ab[0].saved_at.as_deref(), Some("2026-12-28T16:20:00Z"));

        // arXiv /pdf/ vs /abs/ (http vs https)
        let arxiv_abs =
            source(None, "Paper", Some("http://arxiv.org/abs/2301.07041v1"), None, None);
        let arxiv_pdf = source(
            Some("arxiv-entry"),
            "Paper",
            Some("https://arxiv.org/pdf/2301.07041v2.pdf"),
            None,
            None,
        );
        let arxiv_merged = merge_found_in_lists(
            std::slice::from_ref(&arxiv_abs),
            std::slice::from_ref(&arxiv_pdf),
        );
        let arxiv_swapped = merge_found_in_lists(&[arxiv_pdf], &[arxiv_abs]);
        assert_eq!(arxiv_merged, arxiv_swapped);
        assert_eq!(arxiv_merged.len(), 1);
        assert_eq!(arxiv_merged[0].entry_id.as_deref(), Some("arxiv-entry"));
        assert_eq!(arxiv_merged[0].url.as_deref(), Some("https://arxiv.org/pdf/2301.07041v2.pdf"));

        // YouTube youtu.be vs watch?v=
        let yt_short =
            source(None, "Talk", Some("https://youtu.be/dQw4w9WgXcQ?t=42&si=abc"), None, None);
        let yt_watch = source(
            Some("yt-entry"),
            "Talk",
            Some("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
            None,
            None,
        );
        let yt_merged =
            merge_found_in_lists(std::slice::from_ref(&yt_short), std::slice::from_ref(&yt_watch));
        let yt_swapped = merge_found_in_lists(&[yt_watch], &[yt_short]);
        assert_eq!(yt_merged, yt_swapped);
        assert_eq!(yt_merged.len(), 1);
        assert_eq!(yt_merged[0].entry_id.as_deref(), Some("yt-entry"));

        // Fragment-only difference & trailing-dot domain coalesce cleanly
        let frag_dot =
            source(None, "Guide", Some("https://example.com./guide#section-1"), None, None);
        let frag_clean =
            source(None, "Guide", Some("https://example.com/guide#section-2"), None, None);
        let frag_merged = merge_found_in_lists(
            std::slice::from_ref(&frag_dot),
            std::slice::from_ref(&frag_clean),
        );
        let frag_swapped = merge_found_in_lists(&[frag_clean], &[frag_dot]);
        assert_eq!(frag_merged, frag_swapped);
        assert_eq!(frag_merged.len(), 1);
        assert_eq!(frag_merged[0].url.as_deref(), Some("https://example.com/guide#section-2"));
    }

    #[test]
    fn unique_id_and_url_coalescing_is_commutative_associative_and_idempotent() {
        let id_only =
            source(Some("e1"), "Paper Title", None, Some("Local"), Some("2026-12-28T10:00:00Z"));
        let url_only = source(
            None,
            "Paper Title",
            Some("http://www.example.com/paper/?utm_source=rss"),
            None,
            Some("2026-12-28T09:00:00Z"),
        );
        let bridge = source(
            Some("e1"),
            "Paper Title (Extended)",
            Some("HTTPS://EXAMPLE.COM:443/paper"),
            Some("Journal Feed"),
            Some("2026-12-28T11:00:00Z"),
        );

        let perms = [
            vec![id_only.clone(), url_only.clone(), bridge.clone()],
            vec![id_only.clone(), bridge.clone(), url_only.clone()],
            vec![url_only.clone(), id_only.clone(), bridge.clone()],
            vec![url_only.clone(), bridge.clone(), id_only.clone()],
            vec![bridge.clone(), id_only.clone(), url_only.clone()],
            vec![bridge.clone(), url_only.clone(), id_only.clone()],
        ];
        let expected = merge_found_in_lists(&perms[0], &[]);
        assert_eq!(expected.len(), 1);
        assert_eq!(expected[0].entry_id.as_deref(), Some("e1"));
        assert_eq!(expected[0].url.as_deref(), Some("https://example.com/paper"));
        assert_eq!(expected[0].title, "Paper Title (Extended)");
        assert_eq!(expected[0].source_name.as_deref(), Some("Journal Feed"));
        assert_eq!(expected[0].saved_at.as_deref(), Some("2026-12-28T09:00:00Z"));

        for perm in &perms {
            assert_eq!(merge_found_in_lists(&perm[..2], &perm[2..]), expected);
            assert_eq!(merge_found_in_lists(&perm[..1], &perm[1..]), expected);
        }

        // Associativity & idempotency
        let ab_c = merge_found_in_lists(
            &merge_found_in_lists(std::slice::from_ref(&id_only), std::slice::from_ref(&url_only)),
            std::slice::from_ref(&bridge),
        );
        let a_bc = merge_found_in_lists(&[id_only], &merge_found_in_lists(&[url_only], &[bridge]));
        assert_eq!(ab_c, expected);
        assert_eq!(a_bc, expected);
        assert_eq!(merge_found_in_lists(&expected, &expected), expected);

        // Same entry_id with genuinely different URLs still merges associatively & prefers https.
        let v1 = source(Some("e2"), "Post", Some("http://legacy.example.com/p"), None, None);
        let v2 = source(Some("e2"), "Post", Some("https://new.example.com/p"), None, None);
        let v3 = source(Some("e2"), "Post", Some("https://a.example.com/p"), None, None);
        let m1 = merge_found_in_lists(
            &merge_found_in_lists(std::slice::from_ref(&v1), std::slice::from_ref(&v2)),
            std::slice::from_ref(&v3),
        );
        let m2 = merge_found_in_lists(&[v1], &merge_found_in_lists(&[v2], &[v3]));
        assert_eq!(m1, m2);
        assert_eq!(m1[0].url.as_deref(), Some("https://a.example.com/p"));
    }

    #[test]
    fn cap_keeps_earliest_twenty_deterministically_with_ties_and_missing_timestamps() {
        let mut batch_a: Vec<FoundInSource> = (0..12)
            .map(|i| {
                source(
                    Some(&format!("entry-{i:02}")),
                    &format!("Article {i:02}"),
                    Some(&format!("https://example.com/article/{i:02}")),
                    None,
                    Some(&format!("2026-12-01T00:{i:02}:00Z")),
                )
            })
            .collect();
        // Add equal-timestamp ties (including a URL-only item) and timestamp-less items.
        batch_a.push(source(
            Some("tie-b"),
            "Tie B",
            Some("https://example.com/tie-b"),
            None,
            Some("2026-12-01T00:15:00Z"),
        ));
        batch_a.push(source(
            None,
            "Tie URL Only",
            Some("https://example.com/tie-url"),
            None,
            Some("2026-12-01T00:15:00Z"),
        ));
        batch_a.push(source(
            Some("no-ts-b"),
            "No TS B",
            Some("https://example.com/no-ts-b"),
            None,
            None,
        ));

        let mut batch_b: Vec<FoundInSource> = (8..15)
            .map(|i| {
                source(
                    Some(&format!("entry-{i:02}")),
                    &format!("Article {i:02}"),
                    Some(&format!("https://example.com/article/{i:02}")),
                    None,
                    Some(&format!("2026-12-01T00:{i:02}:00Z")),
                )
            })
            .collect();
        batch_b.push(source(
            Some("tie-a"),
            "Tie A",
            Some("https://example.com/tie-a"),
            None,
            Some("2026-12-01T00:15:00Z"),
        ));
        for i in 0..8 {
            batch_b.push(source(
                Some(&format!("no-ts-{i:02}")),
                &format!("No TS {i:02}"),
                Some(&format!("https://example.com/no-ts/{i:02}")),
                None,
                None,
            ));
        }

        let ab = merge_found_in_lists(&batch_a, &batch_b);
        let ba = merge_found_in_lists(&batch_b, &batch_a);
        assert_eq!(ab, ba);
        assert_eq!(ab.len(), MAX_FOUND_IN_SOURCES);
        // 15 timestamped (00..14), then 3 equal-timestamp ties (tie-a, tie-b, URL-only), then
        // first 2 deterministic `saved_at: None` items (`no-ts-00`, `no-ts-01`).
        assert_eq!(ab[0].entry_id.as_deref(), Some("entry-00"));
        assert_eq!(ab[14].entry_id.as_deref(), Some("entry-14"));
        assert_eq!(ab[15].entry_id.as_deref(), Some("tie-a"));
        assert_eq!(ab[16].entry_id.as_deref(), Some("tie-b"));
        assert_eq!(ab[17].entry_id, None);
        assert_eq!(ab[18].entry_id.as_deref(), Some("no-ts-00"));
        assert_eq!(ab[19].entry_id.as_deref(), Some("no-ts-01"));
    }

    #[test]
    fn self_reference_detects_entry_id_canonical_url_and_url_match_key() {
        let src = source(
            Some("  entry-42  "),
            "Current Article",
            Some("http://www.Example.com/2026/post/?utm_source=hn&ref=rss#comments"),
            None,
            None,
        );
        assert!(is_self_reference(&src, Some("entry-42"), Some("https://other.org/x")));
        assert!(is_self_reference(&src, Some(" entry-42 "), None));

        // Blank entry_id never falsely matches.
        let blank_id = source(Some("   "), "T", Some("https://a.example.com/1"), None, None);
        assert!(!is_self_reference(&blank_id, Some("   "), Some("https://b.example.com/2")));

        // Match via canonicalize_url_match_key (http vs https, www., trailing slash, utm, fragment)
        // when at least one entry_id is absent/blank.
        assert!(is_self_reference(&src, None, Some("https://example.com/2026/post")));
        assert!(is_self_reference(&src, Some("   "), Some("https://example.com/2026/post")));
        let url_only_src = source(
            None,
            "Current Article",
            Some("http://www.Example.com/2026/post/?utm_source=hn&ref=rss#comments"),
            None,
            None,
        );
        assert!(is_self_reference(
            &url_only_src,
            Some("different-entry"),
            Some("https://example.com/2026/post")
        ));

        // Distinct non-empty entry_ids do NOT fall through to URL comparison even when URLs match.
        assert!(!is_self_reference(
            &src,
            Some("different-entry"),
            Some("https://example.com/2026/post")
        ));

        // Pure fragment-only difference and trailing-dot domain match cleanly.
        let frag_src = source(None, "Guide", Some("https://example.com./guide#intro"), None, None);
        assert!(is_self_reference(&frag_src, None, Some("https://example.com/guide#conclusion")));

        // arXiv, YouTube, and localpdf:// variants.
        let arxiv_src =
            source(None, "Paper", Some("https://arxiv.org/pdf/2301.07041v2.pdf"), None, None);
        assert!(is_self_reference(&arxiv_src, None, Some("http://arxiv.org/abs/2301.07041v1")));

        let yt_src =
            source(None, "Video", Some("https://youtu.be/dQw4w9WgXcQ?t=42&si=abc"), None, None);
        assert!(is_self_reference(
            &yt_src,
            None,
            Some("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        ));

        let local_src = source(None, "PDF", Some("localpdf://abc-123"), None, None);
        assert!(is_self_reference(&local_src, None, Some("LOCALPDF://abc-123")));

        assert!(!is_self_reference(
            &src,
            Some("entry-99"),
            Some("https://example.com/2026/other-post")
        ));
    }

    #[test]
    fn self_reference_distinguishes_distinct_entry_ids_sharing_show_homepage_url() {
        let ep1 = source(
            Some("ep-1"),
            "Episode 1: Compilers",
            Some("https://podcast.example.com/"),
            Some("Systems Cast"),
            None,
        );

        // Two distinct canonical entry_ids sharing the exact same show homepage URL (or variant)
        // must NOT be treated as a self-reference.
        assert!(!is_self_reference(&ep1, Some("ep-2"), Some("https://podcast.example.com/")));
        assert!(!is_self_reference(
            &ep1,
            Some("ep-2"),
            Some("http://www.podcast.example.com/?utm_source=rss#top")
        ));

        // Same entry_id still returns true (even with a different or missing URL).
        assert!(is_self_reference(&ep1, Some("ep-1"), Some("https://podcast.example.com/")));
        assert!(is_self_reference(&ep1, Some(" ep-1 "), Some("https://other.example.com/")));

        // When either side has entry_id = None (e.g. unpromoted board story or newly saved URL),
        // URL fallback still matches.
        let url_only = source(
            None,
            "Systems Cast",
            Some("https://podcast.example.com/"),
            Some("Systems Cast"),
            None,
        );
        assert!(is_self_reference(&url_only, Some("ep-2"), Some("https://podcast.example.com/")));
        assert!(is_self_reference(&url_only, None, Some("https://podcast.example.com/")));
        assert!(is_self_reference(&ep1, None, Some("https://podcast.example.com/")));
    }

    #[test]
    fn metadata_json_helpers_preserve_unrelated_keys_and_handle_malformed_input() {
        let base = r#"{"want_notes":"read next","discussions":[{"source":"hacker_news","url":"https://news.ycombinator.com/item?id=1"}],"edited_hlc":"001780315200000-0001-peer-a"}"#;
        let s1 = source(
            Some("src-1"),
            "Origin Post",
            Some("https://example.com/origin"),
            Some("Origin Blog"),
            Some("2026-12-28T16:20:00Z"),
        );

        let updated = merge_found_in_into_metadata_json(base, std::slice::from_ref(&s1));
        let parsed: Value = serde_json::from_str(&updated).unwrap();
        assert_eq!(parsed["want_notes"], "read next");
        assert_eq!(parsed["discussions"].as_array().unwrap().len(), 1);
        assert_eq!(parsed["edited_hlc"], "001780315200000-0001-peer-a");
        assert_eq!(extract_found_in_from_metadata_json(&updated), vec![s1.clone()]);

        // Empty/whitespace/malformed/non-object JSON inputs handled safely.
        let from_blank = merge_found_in_into_metadata_json("   ", std::slice::from_ref(&s1));
        assert_eq!(extract_found_in_from_metadata_json(&from_blank), vec![s1.clone()]);
        let from_array = merge_found_in_into_metadata_json("[1,2]", std::slice::from_ref(&s1));
        assert_eq!(extract_found_in_from_metadata_json(&from_array), vec![s1]);
        assert_eq!(merge_found_in_into_metadata_json("   ", &[]), "{}");
        assert_eq!(merge_found_in_into_metadata_json("{bad json", &[]), "{}");
        assert_eq!(merge_found_in_into_metadata_json("[1,2]", &[]), "{}");
        assert_eq!(extract_found_in_from_metadata_json("{bad json"), Vec::new());

        // Sanitizer strips malformed entries and removes key if none remain.
        let mut malformed_meta = serde_json::json!({
            "want_notes": "keep",
            "found_in": [
                "not-an-object",
                {"title": "   ", "entry_id": "e1"},
                {"title": "No Valid Url", "url": "http://127.0.0.1/secret"}
            ]
        });
        sanitize_entry_metadata_found_in(&mut malformed_meta);
        assert!(malformed_meta.get(ENTRY_FOUND_IN_META_KEY).is_none());
        assert_eq!(malformed_meta["want_notes"], "keep");

        // Partial type corruption on optional field keeps valid record.
        let mixed = serde_json::json!({
            "found_in": [
                {"entry_id": "e1", "title": "Valid", "url": "https://example.com/ok", "saved_at": 12345}
            ]
        });
        let extracted = extract_found_in_from_value(Some(&mixed));
        assert_eq!(extracted.len(), 1);
        assert_eq!(extracted[0].entry_id.as_deref(), Some("e1"));
        assert_eq!(extracted[0].saved_at, None);
    }
}
