use std::{cmp::Ordering, collections::HashSet};

use chrono::{DateTime, SubsecRound, Utc};

use crate::{
    boards::merge_discussions_json_arrays,
    document_meta::is_placeholder_entry_title,
    domain::{EntryKind, InboxState},
    hlc::{
        clamp_incoming_timestamp, clamp_incoming_timestamp_iso, clamp_incoming_timestamp_opt,
        compare_hlc, epoch_millis_to_utc,
    },
    identity_norm::strip_album_edition_suffix,
};

/// Standard strict Last-Write-Wins (LWW) HLC comparison.
///
/// Returns `true` iff `incoming_hlc` strictly supersedes `existing_hlc`
/// (`incoming_hlc > existing_hlc`). Because HLCs embed a unique peer tie-breaker
/// (`<ms>-<counter>-<peer_id>`), equal HLCs represent the same logical event and are treated as
/// idempotent no-ops unless an entity defines an explicit equal-HLC join.
#[must_use]
pub fn lww_incoming_wins(incoming_hlc: &str, existing_hlc: &str) -> bool {
    compare_hlc(incoming_hlc, existing_hlc).is_gt()
}

/// Delete-biased tombstone dominance check: returns `true` when `tombstone_hlc` suppresses or
/// deletes a record carrying `record_hlc` (`record_hlc <= tombstone_hlc`).
///
/// Ties resolve in favor of deletion so concurrent or same-HLC replays never resurrect a deleted
/// entity.
#[must_use]
pub fn tombstone_beats_record(tombstone_hlc: &str, record_hlc: &str) -> bool {
    !lww_incoming_wins(record_hlc, tombstone_hlc)
}

/// Returns `true` when an incoming sync record carrying `incoming_hlc` should overwrite a local
/// row carrying `local_hlc` and dirty flag `local_dirty`.
///
/// Blank/absent `local_hlc` always yields `true`; dirty local rows require strict LWW superiority
/// (`incoming > local`), whereas clean local rows accept same-HLC server echoes (`incoming >= local`).
#[must_use]
pub fn should_incoming_win_hlc(
    incoming_hlc: &str,
    local_hlc: Option<&str>,
    local_dirty: bool,
) -> bool {
    let Some(local) = local_hlc.map(str::trim).filter(|s| !s.is_empty()) else {
        return true;
    };
    let cmp = compare_hlc(incoming_hlc, local);
    if local_dirty { cmp.is_gt() } else { cmp.is_ge() }
}

/// Pure value representation of an entry's reader/inbox state for CRDT merging.
#[derive(Debug, Clone, PartialEq)]
pub struct EntryStateSnapshot {
    pub inbox_state: InboxState,
    pub read_at: Option<DateTime<Utc>>,
    pub progress: f64,
    pub interaction_updated_at: Option<DateTime<Utc>>,
    pub hlc: String,
}

/// Clamps an incoming progress ratio into `[0.0, 1.0]`, replacing non-finite values with `0.0`.
#[must_use]
pub const fn clamp_progress(raw: f64) -> f64 {
    if raw.is_finite() { raw.clamp(0.0, 1.0) } else { 0.0 }
}

/// Pure CRDT LWW + equal-HLC join-semilattice merge for `entry_state`.
///
/// - When `incoming.hlc > existing.hlc`: incoming wins.
/// - When `incoming.hlc == existing.hlc`: monotonic join (`Dismissed > Unread > None`,
///   `max(read_at)`, `max(progress)`, `max(interaction_updated_at)`).
/// - When `incoming.hlc < existing.hlc`: existing wins.
/// - Guarantees `read_at` is populated whenever the resulting `inbox_state` is `Dismissed`.
#[must_use]
pub fn resolve_merged_entry_state(
    existing: &EntryStateSnapshot,
    incoming: &EntryStateSnapshot,
    now: DateTime<Utc>,
) -> EntryStateSnapshot {
    let ex_progress = clamp_progress(existing.progress);
    let inc_progress = clamp_progress(incoming.progress);
    let ex_inter = existing.interaction_updated_at.map(|ts| ts.trunc_subsecs(3));
    let inc_inter = clamp_incoming_timestamp_opt(incoming.interaction_updated_at, now)
        .map(|ts| ts.trunc_subsecs(3));
    let inc_read_at = clamp_incoming_timestamp_opt(incoming.read_at, now);

    let (inbox_state, raw_read_at, progress, interaction_updated_at, hlc) =
        match compare_hlc(incoming.hlc.as_str(), existing.hlc.as_str()) {
            Ordering::Greater => {
                (incoming.inbox_state, inc_read_at, inc_progress, inc_inter, incoming.hlc.clone())
            }
            Ordering::Equal => (
                join_inbox_state(existing.inbox_state, incoming.inbox_state),
                existing.read_at.max(inc_read_at),
                ex_progress.max(inc_progress),
                ex_inter.max(inc_inter),
                existing.hlc.clone(),
            ),
            Ordering::Less => (
                existing.inbox_state,
                existing.read_at,
                ex_progress,
                existing.interaction_updated_at,
                existing.hlc.clone(),
            ),
        };

    let read_at = if inbox_state == InboxState::Dismissed {
        raw_read_at.or(existing.read_at).or(inc_read_at).or(interaction_updated_at).or(Some(now))
    } else {
        raw_read_at
    };
    EntryStateSnapshot { inbox_state, read_at, progress, interaction_updated_at, hlc }
}

/// Monotonic join over `InboxState` (`Dismissed > Unread > None`).
#[must_use]
pub const fn join_inbox_state(a: InboxState, b: InboxState) -> InboxState {
    if matches!(a, InboxState::Dismissed) || matches!(b, InboxState::Dismissed) {
        InboxState::Dismissed
    } else if matches!(a, InboxState::Unread) || matches!(b, InboxState::Unread) {
        InboxState::Unread
    } else {
        InboxState::None
    }
}

/// Merges a duplicate entry's reader state into a canonical entry's reader state during duplicate
/// folding (`merged_into_id`).
#[must_use]
pub fn merge_entry_state_for_duplicate_fold(
    canonical: Option<&EntryStateSnapshot>,
    duplicate: &EntryStateSnapshot,
) -> (InboxState, Option<DateTime<Utc>>, f64, Option<DateTime<Utc>>) {
    let dup_progress = clamp_progress(duplicate.progress);
    let Some(canon) = canonical else {
        return (
            duplicate.inbox_state,
            duplicate.read_at,
            dup_progress,
            duplicate.interaction_updated_at,
        );
    };
    let inbox = join_inbox_state(canon.inbox_state, duplicate.inbox_state);
    let read_at = match (canon.read_at, duplicate.read_at) {
        (Some(a), Some(b)) => Some(a.min(b)),
        (Some(a), None) => Some(a),
        (None, Some(b)) => Some(b),
        (None, None) => None,
    };
    let progress = clamp_progress(canon.progress).max(dup_progress);
    let inter_ts = canon.interaction_updated_at.max(duplicate.interaction_updated_at);
    (inbox, read_at, progress, inter_ts)
}

/// Chooses the merged title between an existing entry row and an incoming sync record, replacing
/// URL-placeholder titles and preferring base album titles over edition-suffixed variants.
#[must_use]
pub fn compute_merged_entry_title(
    existing_title: &str,
    existing_url: Option<&str>,
    inc_url: Option<&str>,
    target_kind: EntryKind,
    final_title: &str,
    inc_newer: bool,
) -> String {
    let ex_is_url_placeholder = is_placeholder_entry_title(existing_title, existing_url)
        || is_placeholder_entry_title(existing_title, inc_url);
    let inc_is_url_placeholder = is_placeholder_entry_title(final_title, inc_url)
        || is_placeholder_entry_title(final_title, existing_url);
    if (ex_is_url_placeholder || (inc_newer && !inc_is_url_placeholder)) && !final_title.is_empty()
    {
        final_title.to_owned()
    } else if target_kind == EntryKind::Album {
        let cur_stripped = strip_album_edition_suffix(existing_title);
        let inc_stripped = strip_album_edition_suffix(final_title);
        if existing_title.len() > cur_stripped.len() && final_title.len() == inc_stripped.len() {
            final_title.to_owned()
        } else {
            existing_title.to_owned()
        }
    } else {
        existing_title.to_owned()
    }
}

/// Pure value representation of a board item's user interaction state for CRDT merging.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BoardItemStateSnapshot {
    pub seen_at: Option<DateTime<Utc>>,
    pub dismissed_at: Option<DateTime<Utc>>,
    pub last_seen_in_snapshot_at: DateTime<Utc>,
    pub updated_at: DateTime<Utc>,
    pub hlc: String,
}

/// Pure CRDT LWW + equal-HLC commutative join for `board_item_states`.
///
/// - `last_seen_in_snapshot_at` is always monotonic `max(existing, clamped_incoming)`.
/// - When `incoming.hlc > existing.hlc`: incoming wins (`seen_at`, `dismissed_at`, `updated_at`,
///   `hlc`).
/// - When `incoming.hlc == existing.hlc`: commutative join (`max(seen_at)`, `max(dismissed_at)`,
///   `max(updated_at)`).
/// - When `incoming.hlc < existing.hlc`: existing wins (`seen_at`, `dismissed_at`, `updated_at`,
///   `hlc`).
#[must_use]
pub fn resolve_merged_board_item_state(
    existing: &BoardItemStateSnapshot,
    incoming: &BoardItemStateSnapshot,
    now: DateTime<Utc>,
) -> BoardItemStateSnapshot {
    let inc_seen = clamp_incoming_timestamp_opt(incoming.seen_at, now);
    let inc_dismissed = clamp_incoming_timestamp_opt(incoming.dismissed_at, now);
    let inc_last_seen = clamp_incoming_timestamp(incoming.last_seen_in_snapshot_at, now);
    let inc_updated = clamp_incoming_timestamp(incoming.updated_at, now);
    let last_seen_in_snapshot_at = existing.last_seen_in_snapshot_at.max(inc_last_seen);

    match compare_hlc(incoming.hlc.as_str(), existing.hlc.as_str()) {
        Ordering::Greater => BoardItemStateSnapshot {
            seen_at: inc_seen,
            dismissed_at: inc_dismissed,
            last_seen_in_snapshot_at,
            updated_at: inc_updated,
            hlc: incoming.hlc.clone(),
        },
        Ordering::Equal => BoardItemStateSnapshot {
            seen_at: existing.seen_at.max(inc_seen),
            dismissed_at: existing.dismissed_at.max(inc_dismissed),
            last_seen_in_snapshot_at,
            updated_at: existing.updated_at.max(inc_updated),
            hlc: existing.hlc.clone(),
        },
        Ordering::Less => BoardItemStateSnapshot {
            seen_at: existing.seen_at,
            dismissed_at: existing.dismissed_at,
            last_seen_in_snapshot_at,
            updated_at: existing.updated_at,
            hlc: existing.hlc.clone(),
        },
    }
}

/// Metadata key storing the HLC of the latest explicit user metadata edit on an entry.
///
/// Entries carrying a strictly newer `edited_hlc` exercise full LWW authority over editable
/// bibliographic fields (`kind`, `title`, `creators`, `url`, `published_at`, `release_year`,
/// `summary`, `thumbnail_url`, and document identifiers) during peer sync—allowing explicit
/// user edits to shorten or clear fields while preventing stale feed repolls or unedited peers
/// from clobbering user corrections.
const ENTRY_EDITED_HLC_META_KEY: &str = "edited_hlc";

/// Extracts a non-empty `edited_hlc` marker from a parsed JSON metadata value.
#[must_use]
pub fn extract_entry_edited_hlc_from_value(meta: Option<&serde_json::Value>) -> Option<&str> {
    meta.and_then(serde_json::Value::as_object)
        .and_then(|obj| obj.get(ENTRY_EDITED_HLC_META_KEY))
        .and_then(serde_json::Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

/// Extracts a non-empty `edited_hlc` marker from a serialized `entries.metadata_json` string.
#[must_use]
pub fn extract_entry_edited_hlc(metadata_json: &str) -> Option<String> {
    let val = serde_json::from_str::<serde_json::Value>(metadata_json).ok()?;
    extract_entry_edited_hlc_from_value(Some(&val)).map(str::to_owned)
}

/// Returns `true` when `metadata_json` carries an explicit user-edit HLC marker.
#[must_use]
pub fn is_entry_user_edited(metadata_json: &str) -> bool {
    extract_entry_edited_hlc(metadata_json).is_some()
}

/// Stamps `edited_hlc` monotonically into an `entries.metadata_json` object string
/// (preserving existing keys and never regressing a newer `edited_hlc`).
#[must_use]
pub fn stamp_entry_edited_hlc(metadata_json: &str, hlc: &str) -> String {
    let mut obj = serde_json::from_str::<serde_json::Value>(metadata_json)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    let trimmed = hlc.trim();
    if !trimmed.is_empty() {
        let prev = obj
            .get(ENTRY_EDITED_HLC_META_KEY)
            .and_then(serde_json::Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty());
        if prev.is_none_or(|p| compare_hlc(trimmed, p).is_gt()) {
            obj.insert(
                ENTRY_EDITED_HLC_META_KEY.to_owned(),
                serde_json::Value::String(trimmed.to_owned()),
            );
        }
    }
    serde_json::Value::Object(obj).to_string()
}

/// Merges incoming JSON metadata object keys into `existing_json`, overwriting existing keys only
/// when `inc_newer` is true and backfilling missing keys regardless.
///
/// The `"discussions"` array performs a grow-only deduplicated set-union by canonicalized `url`
/// regardless of `inc_newer`, preserving existing order and enriching blank fields from incoming.
/// The `"edited_hlc"` marker always takes the lexicographical maximum regardless of `inc_newer`.
#[must_use]
pub fn merge_entry_metadata_json(
    existing_json: &str,
    incoming_meta: Option<&serde_json::Value>,
    inc_newer: bool,
) -> String {
    if let Some(serde_json::Value::Object(inc_map)) = incoming_meta
        && !inc_map.is_empty()
    {
        let mut cur_obj = serde_json::from_str::<serde_json::Value>(existing_json)
            .ok()
            .and_then(|v| v.as_object().cloned())
            .unwrap_or_default();
        for (k, v) in inc_map {
            if k == ENTRY_EDITED_HLC_META_KEY {
                let inc_val = v.as_str().map(str::trim).filter(|s| !s.is_empty());
                let cur_val = cur_obj
                    .get(ENTRY_EDITED_HLC_META_KEY)
                    .and_then(serde_json::Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty());
                if let Some(inc_s) = inc_val
                    && cur_val.is_none_or(|cur_s| compare_hlc(inc_s, cur_s).is_gt())
                {
                    cur_obj.insert(k.clone(), serde_json::Value::String(inc_s.to_owned()));
                }
                continue;
            }
            if k == "discussions"
                && let serde_json::Value::Array(inc_arr) = v
            {
                let ex_arr = cur_obj
                    .get("discussions")
                    .and_then(serde_json::Value::as_array)
                    .map_or(&[][..], Vec::as_slice);
                let union = merge_discussions_json_arrays(ex_arr, inc_arr);
                if !union.is_empty() || !cur_obj.contains_key(k) {
                    cur_obj.insert(k.clone(), serde_json::Value::Array(union));
                }
                continue;
            }
            if inc_newer || !cur_obj.contains_key(k) {
                cur_obj.insert(k.clone(), v.clone());
            }
        }
        let mut merged = serde_json::Value::Object(cur_obj);
        crate::feeds::sanitize_entry_metadata_podcast_fields(&mut merged);
        merged.to_string()
    } else {
        existing_json.to_owned()
    }
}

/// String-based wrapper over [`merge_entry_metadata_json`] for FFI callers, normalizing blank
/// `existing_json` to `"{}"`.
#[must_use]
pub fn merge_entry_metadata_json_str(
    existing_json: &str,
    incoming_json: Option<&str>,
    inc_newer: bool,
) -> String {
    let fallback = match existing_json.trim() {
        "" => "{}",
        trimmed => trimmed,
    };
    let incoming_val = incoming_json
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(|s| serde_json::from_str::<serde_json::Value>(s).ok());
    merge_entry_metadata_json(fallback, incoming_val.as_ref(), inc_newer)
}

/// Picks the longer non-blank string between `existing` and `incoming`.
#[must_use]
pub fn pick_richer_text<'a>(
    existing: Option<&'a str>,
    incoming: Option<&'a str>,
) -> Option<&'a str> {
    match (
        existing.map(str::trim).filter(|s| !s.is_empty()),
        incoming.map(str::trim).filter(|s| !s.is_empty()),
    ) {
        (Some(ex), Some(inc)) => {
            if inc.len() > ex.len() {
                incoming
            } else {
                existing
            }
        }
        (Some(_), None) => existing,
        (None, Some(_)) => incoming,
        (None, None) => None,
    }
}

/// Rewrites a comparison ordering after merging `duplicate_id` into `canonical_id`, preserving the
/// first occurrence of each distinct entry ID and dropping emptied tie groups.
#[must_use]
pub fn rewrite_ordering_after_merge(
    ordering: &[Vec<String>],
    duplicate_id: &str,
    canonical_id: &str,
) -> Vec<Vec<String>> {
    let mut seen = HashSet::new();
    let mut out = Vec::with_capacity(ordering.len());
    for group in ordering {
        let mut new_group = Vec::new();
        for id in group {
            let mapped = if id == duplicate_id { canonical_id } else { id.as_str() };
            if seen.insert(mapped.to_owned()) {
                new_group.push(mapped.to_owned());
            }
        }
        if !new_group.is_empty() {
            out.push(new_group);
        }
    }
    out
}

/// ISO-8601 string representation of [`BoardItemStateSnapshot`] for FFI callers.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BoardItemStateIsoSnapshot {
    pub seen_at: Option<String>,
    pub dismissed_at: Option<String>,
    pub last_seen_in_snapshot_at: String,
    pub updated_at: String,
    pub hlc: String,
}

/// ISO-8601 string representation of [`EntryStateSnapshot`] for FFI callers.
#[derive(Debug, Clone, PartialEq)]
pub struct EntryStateIsoSnapshot {
    pub inbox_state: InboxState,
    pub read_at: Option<String>,
    pub progress: f64,
    pub interaction_updated_at: Option<String>,
    pub hlc: String,
}

fn parse_rfc3339_utc(raw: &str) -> Option<DateTime<Utc>> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    DateTime::parse_from_rfc3339(trimmed).ok().map(|dt| dt.with_timezone(&Utc))
}

fn parse_rfc3339_utc_opt(raw: Option<&str>) -> Option<DateTime<Utc>> {
    raw.and_then(parse_rfc3339_utc)
}

fn format_preserving_iso(
    chosen: DateTime<Utc>,
    candidates: &[(Option<DateTime<Utc>>, Option<&str>)],
) -> String {
    for &(parsed, raw) in candidates {
        if parsed == Some(chosen)
            && let Some(trimmed) = raw.map(str::trim).filter(|s| !s.is_empty())
        {
            return trimmed.to_owned();
        }
    }
    chosen.to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
}

fn merge_max_iso_opt(
    ex_parsed: Option<DateTime<Utc>>,
    ex_raw: Option<&str>,
    inc_parsed: Option<DateTime<Utc>>,
    inc_raw: Option<&str>,
    merged_core: Option<DateTime<Utc>>,
    now_ms: i64,
) -> Option<String> {
    let ex_clean = ex_raw.map(str::trim).filter(|s| !s.is_empty());
    let inc_clamped = inc_raw.and_then(|s| clamp_incoming_timestamp_iso(s, now_ms));
    match (ex_parsed, inc_parsed) {
        (Some(_), Some(_)) => merged_core
            .map(|dt| format_preserving_iso(dt, &[(ex_parsed, ex_raw), (inc_parsed, inc_raw)])),
        (Some(_), None) => ex_clean.map(str::to_owned),
        (None, Some(_)) => inc_clamped,
        (None, None) => match (ex_clean, inc_clamped) {
            (Some(a), Some(b)) => Some(if a >= b.as_str() { a.to_owned() } else { b }),
            (Some(a), None) => Some(a.to_owned()),
            (None, Some(b)) => Some(b),
            (None, None) => None,
        },
    }
}

/// ISO-8601 string wrapper over [`resolve_merged_board_item_state`] for FFI callers, preserving
/// original ISO formatting when a chosen timestamp matches an input value unchanged.
#[must_use]
pub fn resolve_merged_board_item_state_iso(
    existing: Option<&BoardItemStateIsoSnapshot>,
    incoming: &BoardItemStateIsoSnapshot,
    now_ms: i64,
) -> BoardItemStateIsoSnapshot {
    let inc_seen_clamped =
        incoming.seen_at.as_deref().and_then(|s| clamp_incoming_timestamp_iso(s, now_ms));
    let inc_dismissed_clamped =
        incoming.dismissed_at.as_deref().and_then(|s| clamp_incoming_timestamp_iso(s, now_ms));
    let inc_last_seen_clamped =
        clamp_incoming_timestamp_iso(&incoming.last_seen_in_snapshot_at, now_ms)
            .unwrap_or_else(|| incoming.last_seen_in_snapshot_at.clone());
    let inc_updated_clamped = clamp_incoming_timestamp_iso(&incoming.updated_at, now_ms)
        .unwrap_or_else(|| incoming.updated_at.clone());

    let Some(ex) = existing else {
        return BoardItemStateIsoSnapshot {
            seen_at: inc_seen_clamped,
            dismissed_at: inc_dismissed_clamped,
            last_seen_in_snapshot_at: inc_last_seen_clamped,
            updated_at: inc_updated_clamped,
            hlc: incoming.hlc.clone(),
        };
    };

    let now = epoch_millis_to_utc(now_ms);
    let inc_seen_opt = parse_rfc3339_utc_opt(incoming.seen_at.as_deref());
    let inc_dismissed_opt = parse_rfc3339_utc_opt(incoming.dismissed_at.as_deref());
    let inc_last_seen_opt = parse_rfc3339_utc(&incoming.last_seen_in_snapshot_at);
    let inc_updated_opt = parse_rfc3339_utc(&incoming.updated_at);

    let ex_seen_opt = parse_rfc3339_utc_opt(ex.seen_at.as_deref());
    let ex_dismissed_opt = parse_rfc3339_utc_opt(ex.dismissed_at.as_deref());
    let ex_last_seen_opt = parse_rfc3339_utc(&ex.last_seen_in_snapshot_at);
    let ex_updated_opt = parse_rfc3339_utc(&ex.updated_at);

    let ex_snap = BoardItemStateSnapshot {
        seen_at: ex_seen_opt,
        dismissed_at: ex_dismissed_opt,
        last_seen_in_snapshot_at: ex_last_seen_opt.unwrap_or(DateTime::<Utc>::UNIX_EPOCH),
        updated_at: ex_updated_opt.unwrap_or(DateTime::<Utc>::UNIX_EPOCH),
        hlc: ex.hlc.clone(),
    };
    let inc_snap = BoardItemStateSnapshot {
        seen_at: inc_seen_opt,
        dismissed_at: inc_dismissed_opt,
        last_seen_in_snapshot_at: inc_last_seen_opt.unwrap_or(DateTime::<Utc>::UNIX_EPOCH),
        updated_at: inc_updated_opt.unwrap_or(DateTime::<Utc>::UNIX_EPOCH),
        hlc: incoming.hlc.clone(),
    };
    let merged = resolve_merged_board_item_state(&ex_snap, &inc_snap, now);

    let last_seen_in_snapshot_at = merge_max_iso_opt(
        ex_last_seen_opt,
        Some(ex.last_seen_in_snapshot_at.as_str()),
        inc_last_seen_opt,
        Some(incoming.last_seen_in_snapshot_at.as_str()),
        Some(merged.last_seen_in_snapshot_at),
        now_ms,
    )
    .unwrap_or(inc_last_seen_clamped);

    match compare_hlc(incoming.hlc.as_str(), ex.hlc.as_str()) {
        Ordering::Greater => BoardItemStateIsoSnapshot {
            seen_at: inc_seen_clamped,
            dismissed_at: inc_dismissed_clamped,
            last_seen_in_snapshot_at,
            updated_at: inc_updated_clamped,
            hlc: merged.hlc,
        },
        Ordering::Equal => BoardItemStateIsoSnapshot {
            seen_at: merge_max_iso_opt(
                ex_seen_opt,
                ex.seen_at.as_deref(),
                inc_seen_opt,
                incoming.seen_at.as_deref(),
                merged.seen_at,
                now_ms,
            ),
            dismissed_at: merge_max_iso_opt(
                ex_dismissed_opt,
                ex.dismissed_at.as_deref(),
                inc_dismissed_opt,
                incoming.dismissed_at.as_deref(),
                merged.dismissed_at,
                now_ms,
            ),
            last_seen_in_snapshot_at,
            updated_at: merge_max_iso_opt(
                ex_updated_opt,
                Some(ex.updated_at.as_str()),
                inc_updated_opt,
                Some(incoming.updated_at.as_str()),
                Some(merged.updated_at),
                now_ms,
            )
            .unwrap_or(inc_updated_clamped),
            hlc: merged.hlc,
        },
        Ordering::Less => BoardItemStateIsoSnapshot {
            seen_at: ex.seen_at.clone(),
            dismissed_at: ex.dismissed_at.clone(),
            last_seen_in_snapshot_at,
            updated_at: ex.updated_at.clone(),
            hlc: merged.hlc,
        },
    }
}

/// ISO-8601 string wrapper over [`resolve_merged_entry_state`] for FFI callers, handling optional
/// existing state and preserving original ISO formatting when chosen timestamps are unchanged.
#[must_use]
pub fn resolve_merged_entry_state_iso(
    existing: Option<&EntryStateIsoSnapshot>,
    incoming: &EntryStateIsoSnapshot,
    now_ms: i64,
) -> EntryStateIsoSnapshot {
    let now = epoch_millis_to_utc(now_ms);
    let inc_read = parse_rfc3339_utc_opt(incoming.read_at.as_deref());
    let inc_inter = parse_rfc3339_utc_opt(incoming.interaction_updated_at.as_deref());

    let Some(ex) = existing else {
        let clamped_prog = clamp_progress(incoming.progress);
        let clamped_inter =
            clamp_incoming_timestamp_opt(inc_inter, now).map(|ts| ts.trunc_subsecs(3));
        let clamped_read = clamp_incoming_timestamp_opt(inc_read, now);
        let final_read = if incoming.inbox_state == InboxState::Dismissed {
            clamped_read.or(clamped_inter).or(Some(now))
        } else {
            clamped_read
        };
        return EntryStateIsoSnapshot {
            inbox_state: incoming.inbox_state,
            read_at: final_read.map(|dt| {
                format_preserving_iso(
                    dt,
                    &[
                        (inc_read, incoming.read_at.as_deref()),
                        (inc_inter, incoming.interaction_updated_at.as_deref()),
                    ],
                )
            }),
            progress: clamped_prog,
            interaction_updated_at: clamped_inter.map(|dt| {
                format_preserving_iso(
                    dt,
                    &[(inc_inter, incoming.interaction_updated_at.as_deref())],
                )
            }),
            hlc: incoming.hlc.clone(),
        };
    };

    let ex_read = parse_rfc3339_utc_opt(ex.read_at.as_deref());
    let ex_inter = parse_rfc3339_utc_opt(ex.interaction_updated_at.as_deref());

    let ex_snap = EntryStateSnapshot {
        inbox_state: ex.inbox_state,
        read_at: ex_read,
        progress: ex.progress,
        interaction_updated_at: ex_inter,
        hlc: ex.hlc.clone(),
    };
    let inc_snap = EntryStateSnapshot {
        inbox_state: incoming.inbox_state,
        read_at: inc_read,
        progress: incoming.progress,
        interaction_updated_at: inc_inter,
        hlc: incoming.hlc.clone(),
    };
    let merged = resolve_merged_entry_state(&ex_snap, &inc_snap, now);

    EntryStateIsoSnapshot {
        inbox_state: merged.inbox_state,
        read_at: merged.read_at.map(|dt| {
            format_preserving_iso(
                dt,
                &[
                    (ex_read, ex.read_at.as_deref()),
                    (inc_read, incoming.read_at.as_deref()),
                    (ex_inter, ex.interaction_updated_at.as_deref()),
                    (inc_inter, incoming.interaction_updated_at.as_deref()),
                ],
            )
        }),
        progress: merged.progress,
        interaction_updated_at: merged.interaction_updated_at.map(|dt| {
            format_preserving_iso(
                dt,
                &[
                    (ex_inter, ex.interaction_updated_at.as_deref()),
                    (inc_inter, incoming.interaction_updated_at.as_deref()),
                ],
            )
        }),
        hlc: merged.hlc,
    }
}

/// ISO-8601 string wrapper over [`merge_entry_state_for_duplicate_fold`] for FFI callers.
#[must_use]
pub fn merge_entry_state_for_duplicate_fold_iso(
    canonical: Option<&EntryStateIsoSnapshot>,
    duplicate: &EntryStateIsoSnapshot,
) -> EntryStateIsoSnapshot {
    let dup_read = parse_rfc3339_utc_opt(duplicate.read_at.as_deref());
    let dup_inter = parse_rfc3339_utc_opt(duplicate.interaction_updated_at.as_deref());
    let dup_snap = EntryStateSnapshot {
        inbox_state: duplicate.inbox_state,
        read_at: dup_read,
        progress: duplicate.progress,
        interaction_updated_at: dup_inter,
        hlc: duplicate.hlc.clone(),
    };
    let canon_parsed = canonical.map(|c| {
        (
            c,
            parse_rfc3339_utc_opt(c.read_at.as_deref()),
            parse_rfc3339_utc_opt(c.interaction_updated_at.as_deref()),
        )
    });
    let canon_snap = canon_parsed.as_ref().map(|(c, r, i)| EntryStateSnapshot {
        inbox_state: c.inbox_state,
        read_at: *r,
        progress: c.progress,
        interaction_updated_at: *i,
        hlc: c.hlc.clone(),
    });
    let (inbox_state, read_at, progress, inter) =
        merge_entry_state_for_duplicate_fold(canon_snap.as_ref(), &dup_snap);

    let (canon_read_opt, canon_read_raw, canon_inter_opt, canon_inter_raw, merged_hlc) =
        canon_parsed.map_or_else(
            || (None, None, None, None, duplicate.hlc.clone()),
            |(c, r, i)| {
                (
                    r,
                    c.read_at.as_deref(),
                    i,
                    c.interaction_updated_at.as_deref(),
                    crate::hlc::max_hlc(&c.hlc, &duplicate.hlc).to_owned(),
                )
            },
        );

    EntryStateIsoSnapshot {
        inbox_state,
        read_at: read_at.map(|dt| {
            format_preserving_iso(
                dt,
                &[(canon_read_opt, canon_read_raw), (dup_read, duplicate.read_at.as_deref())],
            )
        }),
        progress,
        interaction_updated_at: inter.map(|dt| {
            format_preserving_iso(
                dt,
                &[
                    (canon_inter_opt, canon_inter_raw),
                    (dup_inter, duplicate.interaction_updated_at.as_deref()),
                ],
            )
        }),
        hlc: merged_hlc,
    }
}

#[cfg(test)]
mod tests {
    use chrono::TimeZone;

    use super::*;

    #[test]
    #[allow(clippy::unwrap_used)]
    fn test_equal_hlc_entry_state_merge_is_commutative_and_clamped() {
        let t1 = Utc.with_ymd_and_hms(2026, 6, 1, 10, 0, 0).unwrap();
        let t2 = Utc.with_ymd_and_hms(2026, 6, 1, 11, 0, 0).unwrap();
        let now = Utc.with_ymd_and_hms(2026, 6, 1, 12, 0, 0).unwrap();
        let hlc = "001780315200000-0001-peer-a".to_owned();

        let a = EntryStateSnapshot {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.75,
            interaction_updated_at: Some(t1),
            hlc: hlc.clone(),
        };
        let b = EntryStateSnapshot {
            inbox_state: InboxState::Dismissed,
            read_at: Some(t2),
            progress: 1.8,
            interaction_updated_at: Some(t2),
            hlc,
        };

        let ab = resolve_merged_entry_state(&a, &b, now);
        let ba = resolve_merged_entry_state(&b, &a, now);
        assert_eq!(ab, ba);
        assert_eq!(ab.inbox_state, InboxState::Dismissed);
        assert_eq!(ab.read_at, Some(t2));
        assert!((ab.progress - 1.0).abs() <= f64::EPSILON);
    }

    #[test]
    fn test_rewrite_ordering_after_merge_dedups_canonical() {
        let ord = vec![
            vec!["dup".to_owned(), "other".to_owned()],
            vec!["canon".to_owned()],
            vec!["third".to_owned()],
        ];
        assert_eq!(
            rewrite_ordering_after_merge(&ord, "dup", "canon"),
            vec![vec!["canon".to_owned(), "other".to_owned()], vec!["third".to_owned()]]
        );
    }

    #[test]
    #[allow(clippy::unwrap_used)]
    fn test_merge_entry_metadata_json_unions_discussions_regardless_of_hlc_order() {
        let existing = serde_json::json!({
            "want_notes": "existing note",
            "discussions": [
                {
                    "source": "hacker_news",
                    "url": "https://news.ycombinator.com/item?id=101",
                    "external_id": "101",
                    "label": ""
                }
            ]
        })
        .to_string();
        let incoming = serde_json::json!({
            "want_notes": "older incoming note",
            "discussions": [
                {
                    "source": "hacker_news",
                    "url": "HTTPS://NEWS.YCOMBINATOR.COM:443/item?id=101",
                    "external_id": "101",
                    "label": "Hacker News"
                },
                {
                    "source": "hacker_news",
                    "url": "https://news.ycombinator.com/item?id=202",
                    "external_id": "202",
                    "label": "Hacker News"
                }
            ]
        });

        // Even with `inc_newer = false`, discussions perform a deduplicated set-union and enrich blank label
        let merged_str = merge_entry_metadata_json(&existing, Some(&incoming), false);
        let merged: serde_json::Value = serde_json::from_str(&merged_str).unwrap();
        assert_eq!(merged["want_notes"], "existing note");
        let discs = merged["discussions"].as_array().unwrap();
        assert_eq!(discs.len(), 2);
        assert_eq!(discs[0]["url"], "https://news.ycombinator.com/item?id=101");
        assert_eq!(discs[0]["label"], "Hacker News");
        assert_eq!(discs[1]["url"], "https://news.ycombinator.com/item?id=202");
    }

    #[test]
    #[allow(clippy::unwrap_used)]
    fn test_resolve_merged_board_item_state_lww_and_commutative_equal_hlc_join() {
        let t1 = Utc.with_ymd_and_hms(2026, 6, 1, 10, 0, 0).unwrap();
        let t2 = Utc.with_ymd_and_hms(2026, 6, 1, 11, 0, 0).unwrap();
        let t3 = Utc.with_ymd_and_hms(2026, 6, 1, 11, 30, 0).unwrap();
        let now = Utc.with_ymd_and_hms(2026, 6, 1, 12, 0, 0).unwrap();

        let same_hlc = "001780315200000-0001-peer-a".to_owned();
        let a = BoardItemStateSnapshot {
            seen_at: Some(t1),
            dismissed_at: None,
            last_seen_in_snapshot_at: t2,
            updated_at: t1,
            hlc: same_hlc.clone(),
        };
        let b = BoardItemStateSnapshot {
            seen_at: None,
            dismissed_at: Some(t2),
            last_seen_in_snapshot_at: t1,
            updated_at: t2,
            hlc: same_hlc,
        };
        let ab = resolve_merged_board_item_state(&a, &b, now);
        let ba = resolve_merged_board_item_state(&b, &a, now);
        assert_eq!(ab, ba);
        assert_eq!(ab.seen_at, Some(t1));
        assert_eq!(ab.dismissed_at, Some(t2));
        assert_eq!(ab.last_seen_in_snapshot_at, t2);
        assert_eq!(ab.updated_at, t2);

        // Higher HLC undismiss wins dismissed_at = None while keeping max(last_seen_in_snapshot_at)
        let undismiss = BoardItemStateSnapshot {
            seen_at: Some(t1),
            dismissed_at: None,
            last_seen_in_snapshot_at: t1,
            updated_at: t3,
            hlc: "001780317000000-0000-peer-b".to_owned(),
        };
        let res = resolve_merged_board_item_state(&ab, &undismiss, now);
        assert_eq!(res.dismissed_at, None);
        assert_eq!(res.last_seen_in_snapshot_at, t2);
        assert_eq!(res.hlc, undismiss.hlc);

        // Lower HLC still advances last_seen_in_snapshot_at without overwriting dismissed_at
        let older_with_fresh_snap = BoardItemStateSnapshot {
            seen_at: None,
            dismissed_at: Some(t1),
            last_seen_in_snapshot_at: t3,
            updated_at: t1,
            hlc: "001780310000000-0000-peer-c".to_owned(),
        };
        let res2 = resolve_merged_board_item_state(&res, &older_with_fresh_snap, now);
        assert_eq!(res2.dismissed_at, None);
        assert_eq!(res2.last_seen_in_snapshot_at, t3);
        assert_eq!(res2.hlc, res.hlc);
    }

    #[test]
    #[allow(clippy::unwrap_used)]
    fn test_edited_hlc_stamp_and_commutative_max_merge() {
        let h1 = "001780315200000-0001-peer-a";
        let h2 = "001780316000000-0000-peer-b";
        let stamped_a = stamp_entry_edited_hlc(r#"{"want_notes":"note"}"#, h1);
        assert_eq!(extract_entry_edited_hlc(&stamped_a).as_deref(), Some(h1));
        assert!(is_entry_user_edited(&stamped_a));

        let stamped_b = stamp_entry_edited_hlc("{}", h2);
        let inc_b: serde_json::Value = serde_json::from_str(&stamped_b).unwrap();
        let inc_a: serde_json::Value = serde_json::from_str(&stamped_a).unwrap();

        // Even with inc_newer = false, higher edited_hlc wins
        let merged_ab = merge_entry_metadata_json(&stamped_a, Some(&inc_b), false);
        assert_eq!(extract_entry_edited_hlc(&merged_ab).as_deref(), Some(h2));

        // Even with inc_newer = true, lower edited_hlc does NOT overwrite higher edited_hlc
        let merged_ba = merge_entry_metadata_json(&stamped_b, Some(&inc_a), true);
        assert_eq!(extract_entry_edited_hlc(&merged_ba).as_deref(), Some(h2));
    }

    #[test]
    fn test_lww_incoming_wins_and_tombstone_beats_record() {
        let older = "001780315200000-0000-peer-a";
        let newer = "001780315200000-0001-peer-a";
        assert!(lww_incoming_wins(newer, older));
        assert!(!lww_incoming_wins(older, newer));
        assert!(!lww_incoming_wins(older, older));

        // Tombstones win on ties (delete-biased) and strictly higher HLCs, losing only to strictly
        // newer records.
        assert!(tombstone_beats_record(newer, older));
        assert!(tombstone_beats_record(older, older));
        assert!(!tombstone_beats_record(older, newer));

        assert!(should_incoming_win_hlc(older, None, true));
        assert!(should_incoming_win_hlc(older, Some(""), true));
        assert!(should_incoming_win_hlc(newer, Some(older), true));
        assert!(!should_incoming_win_hlc(older, Some(older), true));
        assert!(should_incoming_win_hlc(older, Some(older), false));
        assert!(!should_incoming_win_hlc(older, Some(newer), false));
    }

    #[test]
    fn test_iso_crdt_wrappers_preserve_original_formatting_and_fold() {
        let now_ms = 1_781_524_800_000_i64; // 2026-06-15T12:00:00Z
        let shared = "001780000001000-0000-server".to_owned();
        let ex_board = BoardItemStateIsoSnapshot {
            seen_at: Some("2026-06-15T11:05:00Z".to_owned()),
            dismissed_at: None,
            last_seen_in_snapshot_at: "2026-06-15T11:00:00Z".to_owned(),
            updated_at: "2026-06-15T11:05:00Z".to_owned(),
            hlc: shared.clone(),
        };
        let inc_board = BoardItemStateIsoSnapshot {
            seen_at: None,
            dismissed_at: Some("2026-06-15T11:08:00Z".to_owned()),
            last_seen_in_snapshot_at: "2026-06-15T11:00:00Z".to_owned(),
            updated_at: "2026-06-15T11:08:00Z".to_owned(),
            hlc: shared.clone(),
        };
        let merged_board = resolve_merged_board_item_state_iso(Some(&ex_board), &inc_board, now_ms);
        assert_eq!(merged_board.seen_at.as_deref(), Some("2026-06-15T11:05:00Z"));
        assert_eq!(merged_board.dismissed_at.as_deref(), Some("2026-06-15T11:08:00Z"));

        let ex_entry = EntryStateIsoSnapshot {
            inbox_state: InboxState::Dismissed,
            read_at: Some("2026-06-15T11:50:00.000Z".to_owned()),
            progress: 0.8,
            interaction_updated_at: Some("2026-06-15T11:50:00.000Z".to_owned()),
            hlc: shared.clone(),
        };
        let inc_entry = EntryStateIsoSnapshot {
            inbox_state: InboxState::Unread,
            read_at: Some("2026-06-15T11:55:00.000Z".to_owned()),
            progress: 0.2,
            interaction_updated_at: Some("2026-06-15T11:55:00.000Z".to_owned()),
            hlc: shared,
        };
        let merged_entry = resolve_merged_entry_state_iso(Some(&ex_entry), &inc_entry, now_ms);
        assert_eq!(merged_entry.inbox_state, InboxState::Dismissed);
        assert!((merged_entry.progress - 0.8).abs() <= f64::EPSILON);
        assert_eq!(merged_entry.read_at.as_deref(), Some("2026-06-15T11:55:00.000Z"));

        let folded = merge_entry_state_for_duplicate_fold_iso(Some(&ex_entry), &inc_entry);
        assert_eq!(folded.inbox_state, InboxState::Dismissed);
        assert_eq!(folded.read_at.as_deref(), Some("2026-06-15T11:50:00.000Z"));
        assert_eq!(folded.interaction_updated_at.as_deref(), Some("2026-06-15T11:55:00.000Z"));
    }

    #[test]
    fn test_resolve_merged_board_item_state_iso_malformed_and_blank_timestamps() {
        let now_ms = 1_781_524_800_000_i64; // 2026-06-15T12:00:00Z
        let newer_hlc = "001780000002000-0000-peer-a".to_owned();
        let stale_hlc = "001780000001000-0000-peer-b".to_owned();

        let existing = BoardItemStateIsoSnapshot {
            seen_at: Some("2026-06-15T11:05:00Z".to_owned()),
            dismissed_at: None,
            last_seen_in_snapshot_at: "2026-06-15T11:00:00Z".to_owned(),
            updated_at: "2026-06-15T11:05:00Z".to_owned(),
            hlc: newer_hlc.clone(),
        };

        // Stale HLC with malformed `last_seen_in_snapshot_at` must NEVER outrank valid existing
        // timestamp or write `"not-a-date"` into storage.
        let stale_malformed = BoardItemStateIsoSnapshot {
            seen_at: None,
            dismissed_at: Some("not-a-date".to_owned()),
            last_seen_in_snapshot_at: "not-a-date".to_owned(),
            updated_at: "not-a-date".to_owned(),
            hlc: stale_hlc.clone(),
        };
        let merged_stale_bad =
            resolve_merged_board_item_state_iso(Some(&existing), &stale_malformed, now_ms);
        assert_eq!(merged_stale_bad, existing);

        // Stale HLC with blank `last_seen_in_snapshot_at` must also preserve valid existing.
        let stale_blank = BoardItemStateIsoSnapshot {
            seen_at: None,
            dismissed_at: None,
            last_seen_in_snapshot_at: String::new(),
            updated_at: String::new(),
            hlc: stale_hlc,
        };
        let merged_stale_blank =
            resolve_merged_board_item_state_iso(Some(&existing), &stale_blank, now_ms);
        assert_eq!(merged_stale_blank, existing);

        // Equal HLC with malformed `updated_at` must resolve commutatively to the valid timestamp.
        let equal_malformed_updated = BoardItemStateIsoSnapshot {
            seen_at: None,
            dismissed_at: None,
            last_seen_in_snapshot_at: "2026-06-15T11:00:00Z".to_owned(),
            updated_at: "not-a-date".to_owned(),
            hlc: newer_hlc.clone(),
        };
        let ab =
            resolve_merged_board_item_state_iso(Some(&existing), &equal_malformed_updated, now_ms);
        let ba =
            resolve_merged_board_item_state_iso(Some(&equal_malformed_updated), &existing, now_ms);
        assert_eq!(ab.updated_at, "2026-06-15T11:05:00Z");
        assert_eq!(ab, ba);

        // Equal HLC with unparseable `seen_at`/`dismissed_at` preserves raw strings consistently
        // with `clamp_incoming_timestamp_iso` so equal-HLC echo checks do not get stuck dirty.
        let bad_optional = BoardItemStateIsoSnapshot {
            seen_at: Some("not-a-date".to_owned()),
            dismissed_at: Some("also-bad".to_owned()),
            last_seen_in_snapshot_at: "2026-06-15T11:00:00Z".to_owned(),
            updated_at: "2026-06-15T11:05:00Z".to_owned(),
            hlc: newer_hlc,
        };
        let fresh_bad = resolve_merged_board_item_state_iso(None, &bad_optional, now_ms);
        assert_eq!(fresh_bad.seen_at.as_deref(), Some("not-a-date"));
        assert_eq!(fresh_bad.dismissed_at.as_deref(), Some("also-bad"));
        let echo_bad = resolve_merged_board_item_state_iso(Some(&fresh_bad), &bad_optional, now_ms);
        assert_eq!(echo_bad, fresh_bad);

        // Extreme `now_ms` values near chrono MAX_UTC, i64::MAX, and i64::MIN must never panic.
        for extreme_ms in [8_210_298_412_799_000_i64, i64::MAX, i64::MIN] {
            let res = resolve_merged_board_item_state_iso(Some(&existing), &existing, extreme_ms);
            assert_eq!(res.hlc, existing.hlc);
        }
    }

    #[test]
    #[allow(clippy::unwrap_used)]
    fn test_equal_hlc_entry_state_submillisecond_commutativity_and_idempotency() {
        let base = Utc.with_ymd_and_hms(2026, 6, 15, 11, 50, 0).unwrap();
        let t_micros_a = base + chrono::Duration::microseconds(123_456);
        let t_micros_b = base + chrono::Duration::microseconds(123_789);
        let t_millis = base + chrono::Duration::milliseconds(123);
        let now = Utc.with_ymd_and_hms(2026, 6, 15, 12, 0, 0).unwrap();
        let hlc = "001781524200000-0001-peer-a".to_owned();

        let a = EntryStateSnapshot {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.4,
            interaction_updated_at: Some(t_micros_a),
            hlc: hlc.clone(),
        };
        let b = EntryStateSnapshot {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.4,
            interaction_updated_at: Some(t_micros_b),
            hlc: hlc.clone(),
        };

        let ab = resolve_merged_entry_state(&a, &b, now);
        let ba = resolve_merged_entry_state(&b, &a, now);
        assert_eq!(ab, ba);
        assert_eq!(ab.interaction_updated_at, Some(t_millis));
        assert_eq!(resolve_merged_entry_state(&ab, &a, now), ab);
        assert_eq!(resolve_merged_entry_state(&ab, &b, now), ab);

        let now_ms = now.timestamp_millis();
        let iso_a = EntryStateIsoSnapshot {
            inbox_state: InboxState::Unread,
            read_at: None,
            progress: 0.4,
            interaction_updated_at: Some("2026-06-15T11:50:00.123456Z".to_owned()),
            hlc,
        };
        let iso_fresh = resolve_merged_entry_state_iso(None, &iso_a, now_ms);
        let iso_echo = resolve_merged_entry_state_iso(Some(&iso_a), &iso_a, now_ms);
        assert_eq!(iso_echo.interaction_updated_at.as_deref(), Some("2026-06-15T11:50:00.123Z"));
        assert_eq!(iso_echo, iso_fresh);
    }
}
