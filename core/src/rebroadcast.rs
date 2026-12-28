use std::{cmp::Ordering, str::FromStr};

use anyhow::Result;
use serde::{Deserialize, Serialize};

use crate::{
    UtcDateTime,
    crdt::opt_f64_bits_eq,
    hlc::{clamp_incoming_timestamp, compare_hlc},
    rebroadcast_match::RebroadcastTier,
    simulcast::{LinkStatus, sanitize_link_confidence},
};

/// Maximum number of editions allowed in a single transitively closed rebroadcast edition chain.
/// Caps edge expansion (`N*(N-1)/2 <= 66`) while comfortably covering multi-year rerun chains.
pub const MAX_REBROADCAST_CHAIN_SIZE: usize = 12;

/// Maximum number of short audit reason strings retained per rebroadcast link or cue row.
const MAX_REASON_ITEMS: usize = 8;
/// Maximum character length of a single sanitized reason string.
const MAX_REASON_CHARS: usize = 120;
/// Maximum character length of a sanitized `original_air_hint` string.
const MAX_AIR_HINT_CHARS: usize = 32;

/// Provenance of a directed [`rebroadcast_links`](LinkStatus) edge from an older original episode
/// to a newer rebroadcast episode within the same feed.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum RebroadcastLinkOrigin {
    #[default]
    AutoMatch,
    Manual,
}

impl RebroadcastLinkOrigin {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::AutoMatch => "auto_match",
            Self::Manual => "manual",
        }
    }

    #[must_use]
    const fn tie_priority(self) -> u8 {
        match self {
            Self::Manual => 1,
            Self::AutoMatch => 0,
        }
    }
}

impl FromStr for RebroadcastLinkOrigin {
    type Err = anyhow::Error;

    fn from_str(s: &str) -> Result<Self> {
        match s.trim().to_ascii_lowercase().replace('-', "_").as_str() {
            "auto_match" | "auto" => Ok(Self::AutoMatch),
            "manual" => Ok(Self::Manual),
            other => anyhow::bail!(
                "Invalid rebroadcast link origin '{other}': expected 'auto_match' or 'manual'"
            ),
        }
    }
}

/// Lifecycle state of a standalone self-declared rebroadcast cue (`rebroadcast_cues`) on an entry
/// whose original episode is not present in the library.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum RebroadcastCueStatus {
    #[default]
    Detected,
    Rejected,
}

impl RebroadcastCueStatus {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Detected => "detected",
            Self::Rejected => "rejected",
        }
    }
}

impl FromStr for RebroadcastCueStatus {
    type Err = anyhow::Error;

    fn from_str(s: &str) -> Result<Self> {
        match s.trim().to_ascii_lowercase().as_str() {
            "detected" => Ok(Self::Detected),
            "rejected" => Ok(Self::Rejected),
            other => anyhow::bail!(
                "Invalid rebroadcast cue status '{other}': expected 'detected' or 'rejected'"
            ),
        }
    }
}

/// Validates and trims a directed `(original_entry_id, rebroadcast_entry_id)` pair.
///
/// Unlike simulcast's symmetric `canonical_link_pair`, rebroadcast edges are directed from older
/// original to newer rebroadcast, so argument order is preserved. Returns `None` if either ID is
/// blank or both IDs are equal.
#[must_use]
pub fn canonical_directed_rebroadcast_pair(
    original_id: &str,
    rebroadcast_id: &str,
) -> Option<(String, String)> {
    let orig = original_id.trim();
    let reb = rebroadcast_id.trim();
    if orig.is_empty() || reb.is_empty() || orig == reb {
        return None;
    }
    Some((orig.to_owned(), reb.to_owned()))
}

/// Orders two distinct entries into `(older_original_id, newer_rebroadcast_id)`.
///
/// Uses `(effective_timestamp, utf8_bytes(id))` so manual rebroadcast links always point
/// chronologically forward identically on Server and Android.
#[must_use]
pub fn order_directed_rebroadcast_pair(
    first_id: &str,
    first_ts: UtcDateTime,
    second_id: &str,
    second_ts: UtcDateTime,
) -> Option<(String, String)> {
    let a = first_id.trim();
    let b = second_id.trim();
    if a.is_empty() || b.is_empty() || a == b {
        return None;
    }
    match first_ts.cmp(&second_ts).then_with(|| a.as_bytes().cmp(b.as_bytes())) {
        Ordering::Less => Some((a.to_owned(), b.to_owned())),
        Ordering::Greater => Some((b.to_owned(), a.to_owned())),
        Ordering::Equal => None,
    }
}

/// Parses an entry's effective chronological timestamp (`published_at` if non-blank and valid
/// RFC 3339, else `created_at`).
fn parse_effective_rebroadcast_ts(
    published_at: Option<&str>,
    created_at: &str,
) -> Option<UtcDateTime> {
    published_at
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(UtcDateTime::parse_rfc3339_trimmed)
        .or_else(|| UtcDateTime::parse_rfc3339_trimmed(created_at))
}

/// Compares two entries chronologically for rebroadcast edition ordering using parsed RFC 3339
/// UTC timestamps (`published_at` coalesced with `created_at`) and UTF-8 byte order on `id`.
#[must_use]
pub fn compare_rebroadcast_chronology(
    a_published_at: Option<&str>,
    a_created_at: &str,
    a_id: &str,
    b_published_at: Option<&str>,
    b_created_at: &str,
    b_id: &str,
) -> Ordering {
    let a_ts = parse_effective_rebroadcast_ts(a_published_at, a_created_at);
    let b_ts = parse_effective_rebroadcast_ts(b_published_at, b_created_at);
    let ts_cmp = match (a_ts, b_ts) {
        (Some(at), Some(bt)) => at.cmp(&bt),
        (Some(_), None) => Ordering::Less,
        (None, Some(_)) => Ordering::Greater,
        (None, None) => {
            let a_raw = a_published_at
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| a_created_at.trim());
            let b_raw = b_published_at
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| b_created_at.trim());
            a_raw.as_bytes().cmp(b_raw.as_bytes())
        }
    };
    ts_cmp.then_with(|| a_id.trim().as_bytes().cmp(b_id.trim().as_bytes()))
}

/// Deterministic, strictly antisymmetric 2-cycle tie-breaker shared across Server and Android.
///
/// Given two live reverse-direction edges `(fwd_orig -> fwd_reb)` at `fwd_hlc` and
/// `(rev_orig -> rev_reb)` at `rev_hlc`, returns `true` iff the forward edge strictly wins
/// `(hlc, utf8_bytes(orig), utf8_bytes(reb))`.
#[must_use]
pub fn is_forward_rebroadcast_cycle_winner(
    fwd_hlc: &str,
    fwd_orig: &str,
    fwd_reb: &str,
    rev_hlc: &str,
    rev_orig: &str,
    rev_reb: &str,
) -> bool {
    compare_hlc(fwd_hlc.trim(), rev_hlc.trim())
        .then_with(|| fwd_orig.trim().as_bytes().cmp(rev_orig.trim().as_bytes()))
        .then_with(|| fwd_reb.trim().as_bytes().cmp(rev_reb.trim().as_bytes()))
        .is_gt()
}

/// Returns the later of two RFC 3339 timestamps formatted canonically as UTC `Z`, falling back
/// deterministically to byte comparison only if neither parses.
#[must_use]
pub fn max_rfc3339_timestamp(a: &str, b: &str) -> String {
    match (UtcDateTime::parse_rfc3339_trimmed(a), UtcDateTime::parse_rfc3339_trimmed(b)) {
        (Some(at), Some(bt)) => at.max(bt).to_rfc3339_z(),
        (Some(at), None) => at.to_rfc3339_z(),
        (None, Some(bt)) => bt.to_rfc3339_z(),
        (None, None) => {
            let at = a.trim();
            let bt = b.trim();
            if at.as_bytes() >= bt.as_bytes() { at.to_owned() } else { bt.to_owned() }
        }
    }
}

/// Returns the earlier of two RFC 3339 timestamps formatted canonically as UTC `Z`, falling back
/// deterministically to byte comparison only if neither parses.
#[must_use]
pub fn min_rfc3339_timestamp(a: &str, b: &str) -> String {
    match (UtcDateTime::parse_rfc3339_trimmed(a), UtcDateTime::parse_rfc3339_trimmed(b)) {
        (Some(at), Some(bt)) => at.min(bt).to_rfc3339_z(),
        (Some(at), None) => at.to_rfc3339_z(),
        (None, Some(bt)) => bt.to_rfc3339_z(),
        (None, None) => {
            let at = a.trim();
            let bt = b.trim();
            if at.as_bytes() <= bt.as_bytes() { at.to_owned() } else { bt.to_owned() }
        }
    }
}

fn collect_clean_reason_items(raw_items: &[String]) -> Vec<String> {
    raw_items
        .iter()
        .filter_map(|item| {
            let trimmed = item.trim();
            (!trimmed.is_empty()).then(|| trimmed.chars().take(MAX_REASON_CHARS).collect())
        })
        .collect()
}

/// Canonicalizes a reason or cue string list into a sorted, deduplicated top-K list.
///
/// Sorting and deduplicating prior to truncating to `MAX_REASON_ITEMS` ensures sanitization and
/// equal-HLC CRDT merging form a strictly idempotent, commutative, associative join-semilattice.
#[must_use]
pub fn sanitize_rebroadcast_reason_list(raw_items: &[String]) -> Vec<String> {
    let mut out = collect_clean_reason_items(raw_items);
    out.sort();
    out.dedup();
    out.truncate(MAX_REASON_ITEMS);
    out
}

/// Parses a serialized JSON string array and re-serializes it in canonical sanitized form.
#[must_use]
pub fn sanitize_rebroadcast_reason_json(raw_json: &str) -> String {
    let parsed: Vec<String> = serde_json::from_str(raw_json).unwrap_or_default();
    let clean = sanitize_rebroadcast_reason_list(&parsed);
    serde_json::to_string(&clean).unwrap_or_else(|_| "[]".to_owned())
}

/// Parses a sanitized JSON string array back into a canonical `Vec<String>`.
#[must_use]
pub fn parse_rebroadcast_reason_json(raw_json: &str) -> Vec<String> {
    let parsed: Vec<String> = serde_json::from_str(raw_json).unwrap_or_default();
    sanitize_rebroadcast_reason_list(&parsed)
}

/// Merges two serialized JSON reason lists into a deduplicated, sorted canonical JSON array string
/// for equal-HLC tie-breaking. Collects all cleaned items from both inputs before sorting and
/// truncating so `merge(a, b)` is strictly commutative, associative, and idempotent even when
/// raw inputs exceed [`MAX_REASON_ITEMS`].
fn merge_reason_json(a_json: &str, b_json: &str) -> String {
    let raw_a: Vec<String> = serde_json::from_str(a_json).unwrap_or_default();
    let raw_b: Vec<String> = serde_json::from_str(b_json).unwrap_or_default();
    let mut merged = collect_clean_reason_items(&raw_a);
    merged.extend(collect_clean_reason_items(&raw_b));
    merged.sort();
    merged.dedup();
    merged.truncate(MAX_REASON_ITEMS);
    serde_json::to_string(&merged).unwrap_or_else(|_| "[]".to_owned())
}

/// Sanitizes an optional short original-air-date hint string (`"2019"`, `"2020-06"`, `"2023-10-30"`).
#[must_use]
pub fn sanitize_original_air_hint(raw: Option<&str>) -> Option<String> {
    raw.map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.chars().take(MAX_AIR_HINT_CHARS).collect())
}

const fn tier_tie_priority(tier: Option<RebroadcastTier>) -> u8 {
    match tier {
        Some(RebroadcastTier::IdentityReuse) => 3,
        Some(RebroadcastTier::TitleAndStructure) => 2,
        Some(RebroadcastTier::ContentFingerprint) => 1,
        None => 0,
    }
}

/// Pure CRDT value representation of a `rebroadcast_links` row for LWW HLC merging.
#[derive(Debug, Clone)]
pub struct RebroadcastLinkMergeSnapshot {
    pub status: LinkStatus,
    pub origin: RebroadcastLinkOrigin,
    pub confidence: Option<f64>,
    pub match_tier: Option<RebroadcastTier>,
    pub reasons_json: String,
    pub has_updates: bool,
    pub update_reasons_json: String,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

impl PartialEq for RebroadcastLinkMergeSnapshot {
    fn eq(&self, other: &Self) -> bool {
        self.status == other.status
            && self.origin == other.origin
            && opt_f64_bits_eq(self.confidence, other.confidence)
            && self.match_tier == other.match_tier
            && self.reasons_json == other.reasons_json
            && self.has_updates == other.has_updates
            && self.update_reasons_json == other.update_reasons_json
            && self.updated_at == other.updated_at
            && self.hlc == other.hlc
    }
}

/// Outcome of a rebroadcast CRDT LWW merge.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RebroadcastMergeOutcome<T> {
    pub state: T,
    pub incoming_won: bool,
    pub changed: bool,
    /// `true` iff the merged state equals the sanitized incoming snapshot (with incoming HLC `>=`
    /// local HLC). Clients use this to safely clear `is_local_dirty` when the peer already holds
    /// the exact converged state (including exact equal-HLC echoes and strict HLC wins after
    /// sanitization), while keeping `is_local_dirty = true` if an equal-HLC join preserved local
    /// contributions absent from the incoming snapshot.
    pub state_matches_incoming: bool,
}

/// Outcome of [`resolve_merged_rebroadcast_link`].
pub type RebroadcastLinkMergeOutcome = RebroadcastMergeOutcome<RebroadcastLinkMergeSnapshot>;

/// Pure CRDT LWW merge for a `rebroadcast_links` row shared between Server and Android.
///
/// - Clamps incoming `updated_at`, sanitizes `confidence` into `[0.0, 1.0]`, and canonicalizes
///   `reasons_json` / `update_reasons_json`.
/// - Uses strict `incoming > existing` when `local_dirty == true` (server or dirty Android row)
///   and `incoming >= existing` when `local_dirty == false` (clean Android row accepting echoes).
/// - On equal HLC with `local_dirty == true`, applies a deterministic safety-biased join:
///   `Rejected > Linked`, `Manual > AutoMatch`, `has_updates = a || b`, `max(confidence)`,
///   higher-priority `match_tier`, sorted union of reason lists, and `max(updated_at)`.
#[must_use]
pub fn resolve_merged_rebroadcast_link(
    existing: Option<&RebroadcastLinkMergeSnapshot>,
    incoming: &RebroadcastLinkMergeSnapshot,
    now: UtcDateTime,
    local_dirty: bool,
) -> RebroadcastLinkMergeOutcome {
    let norm_inc = RebroadcastLinkMergeSnapshot {
        status: incoming.status,
        origin: incoming.origin,
        confidence: sanitize_link_confidence(incoming.confidence),
        match_tier: incoming.match_tier,
        reasons_json: sanitize_rebroadcast_reason_json(&incoming.reasons_json),
        has_updates: incoming.has_updates,
        update_reasons_json: sanitize_rebroadcast_reason_json(&incoming.update_reasons_json),
        updated_at: clamp_incoming_timestamp(incoming.updated_at, now),
        hlc: incoming.hlc.trim().to_owned(),
    };

    let Some(ex) = existing else {
        return RebroadcastMergeOutcome {
            state: norm_inc,
            incoming_won: true,
            changed: true,
            state_matches_incoming: true,
        };
    };

    let ex_hlc = ex.hlc.trim();
    let cmp =
        if ex_hlc.is_empty() { Ordering::Greater } else { compare_hlc(&norm_inc.hlc, ex_hlc) };
    if cmp == Ordering::Greater || (cmp == Ordering::Equal && !local_dirty) {
        let changed = norm_inc != *ex;
        return RebroadcastMergeOutcome {
            state: norm_inc,
            incoming_won: true,
            changed,
            state_matches_incoming: true,
        };
    }
    if cmp == Ordering::Less {
        return RebroadcastMergeOutcome {
            state: ex.clone(),
            incoming_won: false,
            changed: false,
            state_matches_incoming: false,
        };
    }

    let status = if ex.status == LinkStatus::Rejected || norm_inc.status == LinkStatus::Rejected {
        LinkStatus::Rejected
    } else {
        LinkStatus::Linked
    };
    let origin = if norm_inc.origin.tie_priority() > ex.origin.tie_priority() {
        norm_inc.origin
    } else {
        ex.origin
    };
    let confidence = match (sanitize_link_confidence(ex.confidence), norm_inc.confidence) {
        (Some(a), Some(b)) => Some(a.max(b)),
        (Some(x), None) | (None, Some(x)) => Some(x),
        (None, None) => None,
    };
    let match_tier = if tier_tie_priority(norm_inc.match_tier) > tier_tie_priority(ex.match_tier) {
        norm_inc.match_tier
    } else {
        ex.match_tier
    };
    let merged = RebroadcastLinkMergeSnapshot {
        status,
        origin,
        confidence,
        match_tier,
        reasons_json: merge_reason_json(&ex.reasons_json, &norm_inc.reasons_json),
        has_updates: ex.has_updates || norm_inc.has_updates,
        update_reasons_json: merge_reason_json(
            &ex.update_reasons_json,
            &norm_inc.update_reasons_json,
        ),
        updated_at: ex.updated_at.max(norm_inc.updated_at),
        hlc: ex_hlc.to_owned(),
    };
    let changed = merged != *ex;
    let state_matches_incoming = merged == norm_inc;
    RebroadcastMergeOutcome {
        state: merged,
        incoming_won: changed && status == norm_inc.status,
        changed,
        state_matches_incoming,
    }
}

/// Pure CRDT value representation of a `rebroadcast_cues` row for LWW HLC merging.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RebroadcastCueMergeSnapshot {
    pub status: RebroadcastCueStatus,
    pub cues_json: String,
    pub has_updates: bool,
    pub update_reasons_json: String,
    pub original_air_hint: Option<String>,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

/// Outcome of [`resolve_merged_rebroadcast_cue`].
pub type RebroadcastCueMergeOutcome = RebroadcastMergeOutcome<RebroadcastCueMergeSnapshot>;

/// Pure CRDT LWW merge for a `rebroadcast_cues` row shared between Server and Android.
///
/// On equal HLC with `local_dirty == true`, applies a deterministic safety-biased join:
/// `Rejected > Detected`, `has_updates = a || b`, sorted union of cue/update lists, deterministic
/// `original_air_hint` pick, and `max(updated_at)`.
#[must_use]
pub fn resolve_merged_rebroadcast_cue(
    existing: Option<&RebroadcastCueMergeSnapshot>,
    incoming: &RebroadcastCueMergeSnapshot,
    now: UtcDateTime,
    local_dirty: bool,
) -> RebroadcastCueMergeOutcome {
    let norm_inc = RebroadcastCueMergeSnapshot {
        status: incoming.status,
        cues_json: sanitize_rebroadcast_reason_json(&incoming.cues_json),
        has_updates: incoming.has_updates,
        update_reasons_json: sanitize_rebroadcast_reason_json(&incoming.update_reasons_json),
        original_air_hint: sanitize_original_air_hint(incoming.original_air_hint.as_deref()),
        updated_at: clamp_incoming_timestamp(incoming.updated_at, now),
        hlc: incoming.hlc.trim().to_owned(),
    };

    let Some(ex) = existing else {
        return RebroadcastMergeOutcome {
            state: norm_inc,
            incoming_won: true,
            changed: true,
            state_matches_incoming: true,
        };
    };

    let ex_hlc = ex.hlc.trim();
    let cmp =
        if ex_hlc.is_empty() { Ordering::Greater } else { compare_hlc(&norm_inc.hlc, ex_hlc) };
    if cmp == Ordering::Greater || (cmp == Ordering::Equal && !local_dirty) {
        let changed = norm_inc != *ex;
        return RebroadcastMergeOutcome {
            state: norm_inc,
            incoming_won: true,
            changed,
            state_matches_incoming: true,
        };
    }
    if cmp == Ordering::Less {
        return RebroadcastMergeOutcome {
            state: ex.clone(),
            incoming_won: false,
            changed: false,
            state_matches_incoming: false,
        };
    }

    let status = if ex.status == RebroadcastCueStatus::Rejected
        || norm_inc.status == RebroadcastCueStatus::Rejected
    {
        RebroadcastCueStatus::Rejected
    } else {
        RebroadcastCueStatus::Detected
    };
    let ex_hint = sanitize_original_air_hint(ex.original_air_hint.as_deref());
    let original_air_hint = match (ex_hint, norm_inc.original_air_hint.clone()) {
        (Some(a), Some(b)) => {
            Some(if (a.len(), a.as_bytes()) >= (b.len(), b.as_bytes()) { a } else { b })
        }
        (Some(x), None) | (None, Some(x)) => Some(x),
        (None, None) => None,
    };
    let merged = RebroadcastCueMergeSnapshot {
        status,
        cues_json: merge_reason_json(&ex.cues_json, &norm_inc.cues_json),
        has_updates: ex.has_updates || norm_inc.has_updates,
        update_reasons_json: merge_reason_json(
            &ex.update_reasons_json,
            &norm_inc.update_reasons_json,
        ),
        original_air_hint,
        updated_at: ex.updated_at.max(norm_inc.updated_at),
        hlc: ex_hlc.to_owned(),
    };
    let changed = merged != *ex;
    let state_matches_incoming = merged == norm_inc;
    RebroadcastMergeOutcome {
        state: merged,
        incoming_won: changed && status == norm_inc.status,
        changed,
        state_matches_incoming,
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use jiff::SignedDuration;

    use super::*;

    #[test]
    fn directed_pair_helpers_preserve_direction_and_order_chronologically() {
        assert_eq!(canonical_directed_rebroadcast_pair("", "b"), None);
        assert_eq!(canonical_directed_rebroadcast_pair("a", "a"), None);
        assert_eq!(
            canonical_directed_rebroadcast_pair(" orig ", " reb "),
            Some(("orig".to_owned(), "reb".to_owned()))
        );

        let t1 = UtcDateTime::parse_rfc3339("2022-01-01T00:00:00Z").unwrap();
        let t2 = UtcDateTime::parse_rfc3339("2025-01-01T00:00:00Z").unwrap();
        assert_eq!(
            order_directed_rebroadcast_pair("new-id", t2, "old-id", t1),
            Some(("old-id".to_owned(), "new-id".to_owned()))
        );
        assert_eq!(
            order_directed_rebroadcast_pair("b-id", t1, "a-id", t1),
            Some(("a-id".to_owned(), "b-id".to_owned()))
        );
    }

    #[test]
    fn rebroadcast_link_and_cue_lww_merge_converges_and_sanitizes() {
        let now = UtcDateTime::now();
        let t1 = now - SignedDuration::from_mins(10);
        let t2 = now - SignedDuration::from_mins(5);
        let hlc1 = "001780000001000-0000-peer-a".to_owned();
        let hlc2 = "001780000002000-0000-peer-b".to_owned();

        let inc = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: RebroadcastLinkOrigin::AutoMatch,
            confidence: Some(1.5),
            match_tier: Some(RebroadcastTier::TitleAndStructure),
            reasons_json: "not-json".to_owned(),
            has_updates: false,
            update_reasons_json: r#"["title_update_tag:update","title_update_tag:update"]"#
                .to_owned(),
            updated_at: t1,
            hlc: hlc1.clone(),
        };
        let out1 = resolve_merged_rebroadcast_link(None, &inc, now, true);
        assert!(out1.changed && out1.incoming_won);
        assert_eq!(out1.state.confidence, Some(1.0));
        assert_eq!(out1.state.reasons_json, "[]");
        assert_eq!(out1.state.update_reasons_json, r#"["title_update_tag:update"]"#);

        // Equal HLC join favors Rejected, Manual, has_updates=true, higher tier.
        let tie_inc = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Rejected,
            origin: RebroadcastLinkOrigin::Manual,
            confidence: Some(0.9),
            match_tier: Some(RebroadcastTier::IdentityReuse),
            reasons_json: r#"["same_audio_url"]"#.to_owned(),
            has_updates: true,
            update_reasons_json: r#"["notes_update:new epilogue"]"#.to_owned(),
            updated_at: t2,
            hlc: hlc1.clone(),
        };
        let out_tie = resolve_merged_rebroadcast_link(Some(&out1.state), &tie_inc, now, true);
        assert!(out_tie.changed);
        assert_eq!(out_tie.state.status, LinkStatus::Rejected);
        assert_eq!(out_tie.state.origin, RebroadcastLinkOrigin::Manual);
        assert_eq!(out_tie.state.match_tier, Some(RebroadcastTier::IdentityReuse));
        assert!(out_tie.state.has_updates);

        // Newer HLC wins outright.
        let newer = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: RebroadcastLinkOrigin::Manual,
            confidence: None,
            match_tier: None,
            reasons_json: "[]".to_owned(),
            has_updates: false,
            update_reasons_json: "[]".to_owned(),
            updated_at: t2,
            hlc: hlc2,
        };
        let out2 = resolve_merged_rebroadcast_link(Some(&out_tie.state), &newer, now, true);
        assert!(out2.changed && out2.incoming_won);
        assert_eq!(out2.state.status, LinkStatus::Linked);
        assert!(!out2.state.has_updates);

        // Cue merge sanitizes and prefers Rejected on equal-HLC tie.
        let cue1 = RebroadcastCueMergeSnapshot {
            status: RebroadcastCueStatus::Detected,
            cues_json: r#"["title_tag:classic"]"#.to_owned(),
            has_updates: false,
            update_reasons_json: "[]".to_owned(),
            original_air_hint: Some(" 2016 ".to_owned()),
            updated_at: t1,
            hlc: hlc1.clone(),
        };
        let c_out1 = resolve_merged_rebroadcast_cue(None, &cue1, now, true);
        assert_eq!(c_out1.state.original_air_hint.as_deref(), Some("2016"));
        let cue_tie = RebroadcastCueMergeSnapshot {
            status: RebroadcastCueStatus::Rejected,
            cues_json: r#"["notes:originally aired"]"#.to_owned(),
            has_updates: true,
            update_reasons_json: r#"["title_update_tag:update"]"#.to_owned(),
            original_air_hint: Some("2016-04-12".to_owned()),
            updated_at: t2,
            hlc: hlc1,
        };
        let c_out2 = resolve_merged_rebroadcast_cue(Some(&c_out1.state), &cue_tie, now, true);
        assert_eq!(c_out2.state.status, RebroadcastCueStatus::Rejected);
        assert!(c_out2.state.has_updates);
        assert_eq!(c_out2.state.original_air_hint.as_deref(), Some("2016-04-12"));
    }

    #[test]
    fn equal_hlc_reason_union_and_air_hint_are_strictly_commutative() {
        let now = UtcDateTime::from_unix_secs(1_760_000_000).unwrap();
        let hlc = crate::hlc::HlcTimestamp::new(1_760_000_000_000, 1, "peer-a").encode();

        let a_link = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: RebroadcastLinkOrigin::AutoMatch,
            confidence: Some(0.9),
            match_tier: Some(RebroadcastTier::TitleAndStructure),
            reasons_json: r#"["r05","r06","r07","r08","r09","r10"]"#.to_owned(),
            has_updates: false,
            update_reasons_json: "[]".to_owned(),
            updated_at: now,
            hlc: hlc.clone(),
        };
        let b_link = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: RebroadcastLinkOrigin::AutoMatch,
            confidence: Some(0.9),
            match_tier: Some(RebroadcastTier::TitleAndStructure),
            reasons_json: r#"["r01","r02","r03","r04","r11","r12"]"#.to_owned(),
            has_updates: false,
            update_reasons_json: "[]".to_owned(),
            updated_at: now,
            hlc: hlc.clone(),
        };
        let ab = resolve_merged_rebroadcast_link(Some(&a_link), &b_link, now, true);
        let ba = resolve_merged_rebroadcast_link(Some(&b_link), &a_link, now, true);
        assert_eq!(ab.state, ba.state);
        assert_eq!(ab.state.reasons_json, r#"["r01","r02","r03","r04","r05","r06","r07","r08"]"#);

        let a_cue = RebroadcastCueMergeSnapshot {
            status: RebroadcastCueStatus::Detected,
            cues_json: r#"["c05","c06","c07","c08","c09"]"#.to_owned(),
            has_updates: false,
            update_reasons_json: "[]".to_owned(),
            original_air_hint: Some("2020-04-10".to_owned()),
            updated_at: now,
            hlc: hlc.clone(),
        };
        let b_cue = RebroadcastCueMergeSnapshot {
            status: RebroadcastCueStatus::Detected,
            cues_json: r#"["c01","c02","c03","c04","c10"]"#.to_owned(),
            has_updates: false,
            update_reasons_json: "[]".to_owned(),
            original_air_hint: Some("2020-04-11".to_owned()),
            updated_at: now,
            hlc,
        };
        let cab = resolve_merged_rebroadcast_cue(Some(&a_cue), &b_cue, now, true);
        let cba = resolve_merged_rebroadcast_cue(Some(&b_cue), &a_cue, now, true);
        assert_eq!(cab.state, cba.state);
        assert_eq!(cab.state.original_air_hint.as_deref(), Some("2020-04-11"));
    }

    #[test]
    fn crdt_link_and_cue_merge_is_idempotent_commutative_and_associative() {
        let now = UtcDateTime::from_unix_secs(1_760_000_000).unwrap();
        let hlc = crate::hlc::HlcTimestamp::new(1_760_000_000_000, 1, "peer-a").encode();

        // Unsorted + >8-item raw reason array must canonicalize on first insert so re-merging
        // the sanitized state with itself is strictly idempotent (`changed == false`).
        let raw_unsorted = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: RebroadcastLinkOrigin::AutoMatch,
            confidence: Some(0.95),
            match_tier: Some(RebroadcastTier::IdentityReuse),
            reasons_json: r#"["z_reason","same_audio_url","air_date_match","b_reason","a_reason","m_reason","c_reason","d_reason","e_reason"]"#.to_owned(),
            has_updates: false,
            update_reasons_json: r#"["z_up","a_up"]"#.to_owned(),
            updated_at: now,
            hlc: hlc.clone(),
        };
        let inserted = resolve_merged_rebroadcast_link(None, &raw_unsorted, now, true);
        assert!(inserted.changed && inserted.state_matches_incoming);
        assert_eq!(
            inserted.state.reasons_json,
            r#"["a_reason","air_date_match","b_reason","c_reason","d_reason","e_reason","m_reason","same_audio_url"]"#
        );
        // Re-merging sanitized state with itself (or with original unsorted raw incoming) must be
        // strictly idempotent and report `state_matches_incoming == true` with `changed == false`.
        let self_merge =
            resolve_merged_rebroadcast_link(Some(&inserted.state), &inserted.state, now, true);
        assert!(!self_merge.changed);
        assert!(self_merge.state_matches_incoming);
        assert_eq!(self_merge.state, inserted.state);

        let raw_echo =
            resolve_merged_rebroadcast_link(Some(&inserted.state), &raw_unsorted, now, true);
        assert!(!raw_echo.changed);
        assert!(raw_echo.state_matches_incoming);

        // Associativity across 3 states at equal HLC.
        let s1 = inserted.state;
        let s2 = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: RebroadcastLinkOrigin::Manual,
            confidence: Some(0.85),
            match_tier: Some(RebroadcastTier::TitleAndStructure),
            reasons_json: r#"["00_first","99_last"]"#.to_owned(),
            has_updates: true,
            update_reasons_json: r#"["00_up"]"#.to_owned(),
            updated_at: now,
            hlc: hlc.clone(),
        };
        let s3 = RebroadcastLinkMergeSnapshot {
            status: LinkStatus::Rejected,
            origin: RebroadcastLinkOrigin::AutoMatch,
            confidence: Some(0.99),
            match_tier: Some(RebroadcastTier::ContentFingerprint),
            reasons_json: r#"["01_second"]"#.to_owned(),
            has_updates: false,
            update_reasons_json: r#"["01_up"]"#.to_owned(),
            updated_at: now,
            hlc: hlc.clone(),
        };
        let ab_c = resolve_merged_rebroadcast_link(
            Some(&resolve_merged_rebroadcast_link(Some(&s1), &s2, now, true).state),
            &s3,
            now,
            true,
        )
        .state;
        let a_bc = resolve_merged_rebroadcast_link(
            Some(&s1),
            &resolve_merged_rebroadcast_link(Some(&s2), &s3, now, true).state,
            now,
            true,
        )
        .state;
        assert_eq!(ab_c, a_bc);

        // Equal-HLC local contribution preserved => `state_matches_incoming == false` so Android
        // keeps `is_local_dirty = true` to push its contribution back.
        let local_rejected =
            RebroadcastLinkMergeSnapshot { status: LinkStatus::Rejected, ..s1.clone() };
        let peer_linked = resolve_merged_rebroadcast_link(Some(&local_rejected), &s1, now, true);
        assert!(!peer_linked.changed);
        assert!(!peer_linked.state_matches_incoming);

        // Cue idempotency + state_matches_incoming.
        let raw_cue = RebroadcastCueMergeSnapshot {
            status: RebroadcastCueStatus::Detected,
            cues_json: r#"["z_cue","a_cue"]"#.to_owned(),
            has_updates: false,
            update_reasons_json: r#"["z_u","a_u"]"#.to_owned(),
            original_air_hint: Some("2020".to_owned()),
            updated_at: now,
            hlc,
        };
        let c_ins = resolve_merged_rebroadcast_cue(None, &raw_cue, now, true);
        let c_echo = resolve_merged_rebroadcast_cue(Some(&c_ins.state), &raw_cue, now, true);
        assert!(!c_echo.changed);
        assert!(c_echo.state_matches_incoming);
    }

    #[test]
    fn shared_chronology_timestamp_and_cycle_helpers_handle_offsets_subseconds_and_unicode() {
        // Subsecond `.500Z` is LATER than whole-second `Z`, even though '.' < 'Z' in ASCII.
        assert_eq!(
            max_rfc3339_timestamp("2026-05-28T10:00:00.500Z", "2026-05-28T10:00:00Z"),
            "2026-05-28T10:00:00.500Z"
        );
        assert_eq!(
            min_rfc3339_timestamp("2026-05-28T10:00:00.500Z", "2026-05-28T10:00:00Z"),
            "2026-05-28T10:00:00Z"
        );
        // Timezone offset `-05:00` at 09:00 is 14:00Z, strictly AFTER 12:00Z.
        assert_eq!(
            compare_rebroadcast_chronology(
                Some("2025-01-01T09:00:00-05:00"),
                "2025-01-01T00:00:00Z",
                "a",
                Some("2025-01-01T12:00:00Z"),
                "2025-01-01T00:00:00Z",
                "b",
            ),
            Ordering::Greater
        );
        // Blank published_at coalesces to created_at.
        assert_eq!(
            compare_rebroadcast_chronology(
                Some("   "),
                "2024-01-01T00:00:00Z",
                "a",
                Some("2025-01-01T00:00:00Z"),
                "2025-01-01T00:00:00Z",
                "b",
            ),
            Ordering::Less
        );
        // 2-cycle winner is strictly antisymmetric even with supplementary Unicode vs BMP U+FF00.
        let hlc = "001780000000000-0001-peer-a";
        let supp = "\u{1F399}"; // UTF-8 F0 9F 8E 99; UTF-16 D83C DF99
        let bmp = "\u{FF01}"; // UTF-8 EF BC 81; UTF-16 FF01
        let fwd = is_forward_rebroadcast_cycle_winner(hlc, supp, bmp, hlc, bmp, supp);
        let rev = is_forward_rebroadcast_cycle_winner(hlc, bmp, supp, hlc, supp, bmp);
        assert!(fwd && !rev);
    }
}
