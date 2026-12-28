// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use std::cmp::Ordering;

use roche_core::{
    UtcDateTime,
    rebroadcast::{
        MAX_REBROADCAST_CHAIN_SIZE, RebroadcastCueMergeSnapshot, RebroadcastCueStatus,
        RebroadcastLinkMergeSnapshot, RebroadcastLinkOrigin, compare_rebroadcast_chronology,
        is_forward_rebroadcast_cycle_winner, max_rfc3339_timestamp, min_rfc3339_timestamp,
        resolve_merged_rebroadcast_cue, resolve_merged_rebroadcast_link,
    },
    rebroadcast_match::RebroadcastTier,
    simulcast::LinkStatus,
};

use crate::epoch_millis_to_utc;

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiRebroadcastLinkMergeSnapshot {
    pub status: LinkStatus,
    pub origin: RebroadcastLinkOrigin,
    pub confidence: Option<f64>,
    pub match_tier: Option<RebroadcastTier>,
    pub reasons_json: String,
    pub has_updates: bool,
    pub update_reasons_json: String,
    pub updated_at: String,
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiRebroadcastLinkMergeOutcome {
    pub state: FfiRebroadcastLinkMergeSnapshot,
    pub incoming_won: bool,
    pub changed: bool,
    pub state_matches_incoming: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiRebroadcastCueMergeSnapshot {
    pub status: RebroadcastCueStatus,
    pub cues_json: String,
    pub has_updates: bool,
    pub update_reasons_json: String,
    pub original_air_hint: Option<String>,
    pub updated_at: String,
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiRebroadcastCueMergeOutcome {
    pub state: FfiRebroadcastCueMergeSnapshot,
    pub incoming_won: bool,
    pub changed: bool,
    pub state_matches_incoming: bool,
}

fn to_core_link(
    snap: FfiRebroadcastLinkMergeSnapshot,
    fallback_now: UtcDateTime,
) -> RebroadcastLinkMergeSnapshot {
    RebroadcastLinkMergeSnapshot {
        status: snap.status,
        origin: snap.origin,
        confidence: snap.confidence,
        match_tier: snap.match_tier,
        reasons_json: snap.reasons_json,
        has_updates: snap.has_updates,
        update_reasons_json: snap.update_reasons_json,
        updated_at: UtcDateTime::parse_rfc3339_trimmed(&snap.updated_at).unwrap_or(fallback_now),
        hlc: snap.hlc,
    }
}

fn from_core_link(snap: RebroadcastLinkMergeSnapshot) -> FfiRebroadcastLinkMergeSnapshot {
    FfiRebroadcastLinkMergeSnapshot {
        status: snap.status,
        origin: snap.origin,
        confidence: snap.confidence,
        match_tier: snap.match_tier,
        reasons_json: snap.reasons_json,
        has_updates: snap.has_updates,
        update_reasons_json: snap.update_reasons_json,
        updated_at: snap.updated_at.to_rfc3339_z(),
        hlc: snap.hlc,
    }
}

fn to_core_cue(
    snap: FfiRebroadcastCueMergeSnapshot,
    fallback_now: UtcDateTime,
) -> RebroadcastCueMergeSnapshot {
    RebroadcastCueMergeSnapshot {
        status: snap.status,
        cues_json: snap.cues_json,
        has_updates: snap.has_updates,
        update_reasons_json: snap.update_reasons_json,
        original_air_hint: snap.original_air_hint,
        updated_at: UtcDateTime::parse_rfc3339_trimmed(&snap.updated_at).unwrap_or(fallback_now),
        hlc: snap.hlc,
    }
}

fn from_core_cue(snap: RebroadcastCueMergeSnapshot) -> FfiRebroadcastCueMergeSnapshot {
    FfiRebroadcastCueMergeSnapshot {
        status: snap.status,
        cues_json: snap.cues_json,
        has_updates: snap.has_updates,
        update_reasons_json: snap.update_reasons_json,
        original_air_hint: snap.original_air_hint,
        updated_at: snap.updated_at.to_rfc3339_z(),
        hlc: snap.hlc,
    }
}

#[uniffi::export]
#[must_use]
pub const fn rebroadcast_max_chain_size() -> u32 {
    #[allow(clippy::cast_possible_truncation)]
    {
        MAX_REBROADCAST_CHAIN_SIZE as u32
    }
}

#[uniffi::export]
#[must_use]
pub fn rebroadcast_resolve_merged_link(
    existing: Option<FfiRebroadcastLinkMergeSnapshot>,
    incoming: FfiRebroadcastLinkMergeSnapshot,
    now_ms: i64,
    local_dirty: bool,
) -> FfiRebroadcastLinkMergeOutcome {
    let now = epoch_millis_to_utc(now_ms);
    let ex_core = existing.map(|e| to_core_link(e, now));
    let inc_core = to_core_link(incoming, now);
    let outcome = resolve_merged_rebroadcast_link(ex_core.as_ref(), &inc_core, now, local_dirty);
    FfiRebroadcastLinkMergeOutcome {
        state: from_core_link(outcome.state),
        incoming_won: outcome.incoming_won,
        changed: outcome.changed,
        state_matches_incoming: outcome.state_matches_incoming,
    }
}

#[uniffi::export]
#[must_use]
pub fn rebroadcast_resolve_merged_cue(
    existing: Option<FfiRebroadcastCueMergeSnapshot>,
    incoming: FfiRebroadcastCueMergeSnapshot,
    now_ms: i64,
    local_dirty: bool,
) -> FfiRebroadcastCueMergeOutcome {
    let now = epoch_millis_to_utc(now_ms);
    let ex_core = existing.map(|e| to_core_cue(e, now));
    let inc_core = to_core_cue(incoming, now);
    let outcome = resolve_merged_rebroadcast_cue(ex_core.as_ref(), &inc_core, now, local_dirty);
    FfiRebroadcastCueMergeOutcome {
        state: from_core_cue(outcome.state),
        incoming_won: outcome.incoming_won,
        changed: outcome.changed,
        state_matches_incoming: outcome.state_matches_incoming,
    }
}

#[uniffi::export]
#[must_use]
pub fn rebroadcast_is_forward_cycle_winner(
    fwd_hlc: String,
    fwd_orig: String,
    fwd_reb: String,
    rev_hlc: String,
    rev_orig: String,
    rev_reb: String,
) -> bool {
    is_forward_rebroadcast_cycle_winner(
        &fwd_hlc, &fwd_orig, &fwd_reb, &rev_hlc, &rev_orig, &rev_reb,
    )
}

#[uniffi::export]
#[must_use]
pub fn rebroadcast_max_timestamp(a: String, b: String) -> String {
    max_rfc3339_timestamp(&a, &b)
}

#[uniffi::export]
#[must_use]
pub fn rebroadcast_min_timestamp(a: String, b: String) -> String {
    min_rfc3339_timestamp(&a, &b)
}

#[uniffi::export]
#[must_use]
pub fn rebroadcast_compare_chronology(
    a_published_at: Option<String>,
    a_created_at: String,
    a_id: String,
    b_published_at: Option<String>,
    b_created_at: String,
    b_id: String,
) -> i32 {
    match compare_rebroadcast_chronology(
        a_published_at.as_deref(),
        &a_created_at,
        &a_id,
        b_published_at.as_deref(),
        &b_created_at,
        &b_id,
    ) {
        Ordering::Less => -1,
        Ordering::Equal => 0,
        Ordering::Greater => 1,
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn ffi_rebroadcast_helpers_roundtrip() {
        assert_eq!(rebroadcast_max_chain_size(), 12);
        let now_ms = 1_780_000_000_000_i64;
        let out = rebroadcast_resolve_merged_link(
            None,
            FfiRebroadcastLinkMergeSnapshot {
                status: LinkStatus::Linked,
                origin: RebroadcastLinkOrigin::AutoMatch,
                confidence: Some(0.95),
                match_tier: Some(RebroadcastTier::IdentityReuse),
                reasons_json: r#"["same_audio_url"]"#.to_owned(),
                has_updates: true,
                update_reasons_json: r#"["title_update_tag:update"]"#.to_owned(),
                updated_at: "2026-05-28T00:00:00Z".to_owned(),
                hlc: "001780000000000-0001-peer-a".to_owned(),
            },
            now_ms,
            false,
        );
        assert!(out.incoming_won && out.changed);
        assert_eq!(out.state.status, LinkStatus::Linked);
        assert!(out.state.has_updates);

        let cue_out = rebroadcast_resolve_merged_cue(
            None,
            FfiRebroadcastCueMergeSnapshot {
                status: RebroadcastCueStatus::Detected,
                cues_json: r#"["title_tag:classic"]"#.to_owned(),
                has_updates: false,
                update_reasons_json: "[]".to_owned(),
                original_air_hint: Some("2018".to_owned()),
                updated_at: "2026-05-28T00:00:00Z".to_owned(),
                hlc: "001780000000000-0001-peer-a".to_owned(),
            },
            now_ms,
            false,
        );
        assert!(cue_out.incoming_won && cue_out.changed && cue_out.state_matches_incoming);
        assert_eq!(cue_out.state.status, RebroadcastCueStatus::Detected);

        assert_eq!(
            rebroadcast_max_timestamp(
                "2026-05-28T10:00:00.500Z".to_owned(),
                "2026-05-28T10:00:00Z".to_owned(),
            ),
            "2026-05-28T10:00:00.500Z"
        );
        assert_eq!(
            rebroadcast_min_timestamp(
                "2026-05-28T10:00:00.500Z".to_owned(),
                "2026-05-28T10:00:00Z".to_owned(),
            ),
            "2026-05-28T10:00:00Z"
        );
        assert_eq!(
            rebroadcast_compare_chronology(
                Some("2025-01-01T09:00:00-05:00".to_owned()),
                "2025-01-01T00:00:00Z".to_owned(),
                "a".to_owned(),
                Some("2025-01-01T12:00:00Z".to_owned()),
                "2025-01-01T00:00:00Z".to_owned(),
                "b".to_owned(),
            ),
            1
        );
        assert!(rebroadcast_is_forward_cycle_winner(
            "001780000000000-0001-p".to_owned(),
            "b".to_owned(),
            "a".to_owned(),
            "001780000000000-0001-p".to_owned(),
            "a".to_owned(),
            "b".to_owned(),
        ));
    }
}
