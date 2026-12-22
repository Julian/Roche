// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::{
    UtcDateTime,
    domain::EntryKind,
    simulcast::{
        EntryLinkMergeSnapshot, EntryLinkOrigin, FeedLinkMergeSnapshot, FeedLinkOrigin, LinkStatus,
        MAX_SIMULCAST_GROUP_SIZE, canonical_link_pair, pick_simulcast_primary_entry_id,
        resolve_merged_entry_link, resolve_merged_feed_link, resolve_merged_link_hlc,
        simulcast_primary_rank as core_simulcast_primary_rank,
    },
};

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiLinkPair {
    pub first_id: String,
    pub second_id: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiSimulcastMember {
    pub entry_id: String,
    pub kind: EntryKind,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiFeedLinkMergeSnapshot {
    pub status: LinkStatus,
    pub origin: FeedLinkOrigin,
    pub static_video_feed_id: Option<String>,
    pub updated_at: String,
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiFeedLinkMergeOutcome {
    pub state: FfiFeedLinkMergeSnapshot,
    pub incoming_won: bool,
    pub changed: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiEntryLinkMergeSnapshot {
    pub status: LinkStatus,
    pub origin: EntryLinkOrigin,
    pub confidence: Option<f64>,
    pub updated_at: String,
    pub hlc: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiEntryLinkMergeOutcome {
    pub state: FfiEntryLinkMergeSnapshot,
    pub incoming_won: bool,
    pub changed: bool,
}

fn epoch_millis_to_utc(ms: i64) -> UtcDateTime {
    let fallback = if ms < 0 { UtcDateTime::MIN } else { UtcDateTime::MAX };
    UtcDateTime::from_unix_millis(ms).unwrap_or(fallback)
}

fn to_core_feed_link(
    snap: FfiFeedLinkMergeSnapshot,
    fallback_now: UtcDateTime,
) -> FeedLinkMergeSnapshot {
    FeedLinkMergeSnapshot {
        status: snap.status,
        origin: snap.origin,
        static_video_feed_id: snap.static_video_feed_id,
        updated_at: UtcDateTime::parse_rfc3339_trimmed(&snap.updated_at).unwrap_or(fallback_now),
        hlc: snap.hlc,
    }
}

fn from_core_feed_link(snap: FeedLinkMergeSnapshot) -> FfiFeedLinkMergeSnapshot {
    FfiFeedLinkMergeSnapshot {
        status: snap.status,
        origin: snap.origin,
        static_video_feed_id: snap.static_video_feed_id,
        updated_at: snap.updated_at.to_rfc3339_z(),
        hlc: snap.hlc,
    }
}

fn to_core_entry_link(
    snap: FfiEntryLinkMergeSnapshot,
    fallback_now: UtcDateTime,
) -> EntryLinkMergeSnapshot {
    EntryLinkMergeSnapshot {
        status: snap.status,
        origin: snap.origin,
        confidence: snap.confidence,
        updated_at: UtcDateTime::parse_rfc3339_trimmed(&snap.updated_at).unwrap_or(fallback_now),
        hlc: snap.hlc,
    }
}

fn from_core_entry_link(snap: EntryLinkMergeSnapshot) -> FfiEntryLinkMergeSnapshot {
    FfiEntryLinkMergeSnapshot {
        status: snap.status,
        origin: snap.origin,
        confidence: snap.confidence,
        updated_at: snap.updated_at.to_rfc3339_z(),
        hlc: snap.hlc,
    }
}

#[uniffi::export]
#[must_use]
pub const fn simulcast_max_group_size() -> u32 {
    #[allow(clippy::cast_possible_truncation)]
    {
        MAX_SIMULCAST_GROUP_SIZE as u32
    }
}

#[uniffi::export]
#[must_use]
pub fn simulcast_canonical_link_pair(a: String, b: String) -> Option<FfiLinkPair> {
    canonical_link_pair(&a, &b).map(|(first_id, second_id)| FfiLinkPair { first_id, second_id })
}

#[uniffi::export]
#[must_use]
pub const fn simulcast_primary_rank(kind: EntryKind) -> u8 {
    core_simulcast_primary_rank(kind)
}

#[uniffi::export]
#[must_use]
pub fn simulcast_pick_primary_entry_id(members: Vec<FfiSimulcastMember>) -> Option<String> {
    let pairs: Vec<(String, EntryKind)> =
        members.into_iter().map(|m| (m.entry_id, m.kind)).collect();
    pick_simulcast_primary_entry_id(&pairs)
}

#[uniffi::export]
#[must_use]
pub fn simulcast_resolve_merged_link_hlc(
    existing_hlc: Option<String>,
    incoming_hlc: String,
    local_dirty: bool,
) -> bool {
    resolve_merged_link_hlc(existing_hlc.as_deref(), &incoming_hlc, local_dirty)
}

#[uniffi::export]
#[must_use]
pub fn simulcast_resolve_merged_feed_link(
    existing: Option<FfiFeedLinkMergeSnapshot>,
    incoming: FfiFeedLinkMergeSnapshot,
    first_feed_id: String,
    second_feed_id: String,
    now_ms: i64,
    local_dirty: bool,
) -> FfiFeedLinkMergeOutcome {
    let now = epoch_millis_to_utc(now_ms);
    let ex_core = existing.map(|e| to_core_feed_link(e, now));
    let inc_core = to_core_feed_link(incoming, now);
    let outcome = resolve_merged_feed_link(
        ex_core.as_ref(),
        &inc_core,
        &first_feed_id,
        &second_feed_id,
        now,
        local_dirty,
    );
    FfiFeedLinkMergeOutcome {
        state: from_core_feed_link(outcome.state),
        incoming_won: outcome.incoming_won,
        changed: outcome.changed,
    }
}

#[uniffi::export]
#[must_use]
pub fn simulcast_resolve_merged_entry_link(
    existing: Option<FfiEntryLinkMergeSnapshot>,
    incoming: FfiEntryLinkMergeSnapshot,
    now_ms: i64,
    local_dirty: bool,
) -> FfiEntryLinkMergeOutcome {
    let now = epoch_millis_to_utc(now_ms);
    let ex_core = existing.map(|e| to_core_entry_link(e, now));
    let inc_core = to_core_entry_link(incoming, now);
    let outcome = resolve_merged_entry_link(ex_core.as_ref(), &inc_core, now, local_dirty);
    FfiEntryLinkMergeOutcome {
        state: from_core_entry_link(outcome.state),
        incoming_won: outcome.incoming_won,
        changed: outcome.changed,
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn ffi_simulcast_helpers_roundtrip() {
        assert_eq!(simulcast_max_group_size(), 6);
        let pair = simulcast_canonical_link_pair("b".to_owned(), "a".to_owned()).unwrap();
        assert_eq!(pair, FfiLinkPair { first_id: "a".to_owned(), second_id: "b".to_owned() });
        assert_eq!(simulcast_canonical_link_pair("a".to_owned(), "a".to_owned()), None);
        assert_eq!(simulcast_primary_rank(EntryKind::PodcastEpisode), 0);
        assert_eq!(simulcast_primary_rank(EntryKind::Video), 3);

        let primary = simulcast_pick_primary_entry_id(vec![
            FfiSimulcastMember { entry_id: "vid".to_owned(), kind: EntryKind::Video },
            FfiSimulcastMember { entry_id: "art".to_owned(), kind: EntryKind::Article },
        ]);
        assert_eq!(primary.as_deref(), Some("art"));

        let now_ms = 1_780_000_000_000_i64;
        let out = simulcast_resolve_merged_entry_link(
            None,
            FfiEntryLinkMergeSnapshot {
                status: LinkStatus::Linked,
                origin: EntryLinkOrigin::Manual,
                confidence: Some(0.95),
                updated_at: "2026-05-28T00:00:00Z".to_owned(),
                hlc: "001780000000000-0001-peer-a".to_owned(),
            },
            now_ms,
            false,
        );
        assert!(out.incoming_won && out.changed);
        assert_eq!(out.state.status, LinkStatus::Linked);
    }
}
