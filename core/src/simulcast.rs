use std::{cmp::Ordering, str::FromStr};

use anyhow::Result;
use serde::{Deserialize, Serialize};

use crate::{
    UtcDateTime,
    crdt::should_incoming_win_hlc,
    domain::EntryKind,
    hlc::{clamp_incoming_timestamp, compare_hlc},
};

/// Maximum number of entries allowed in a single linked simulcast group (prevents runaway
/// transitive cliques during manual or automatic linking).
pub const MAX_SIMULCAST_GROUP_SIZE: usize = 6;

/// Lifecycle state of a non-destructive simulcast link edge (`feed_links` or `entry_links`).
///
/// Unlinking / splitting flips an edge from [`Self::Linked`] to [`Self::Rejected`] with a newer
/// HLC instead of deleting rows, guaranteeing lossless undo and permanent suppression of future
/// automatic re-linking for that pair.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum LinkStatus {
    #[default]
    Linked,
    Rejected,
}

impl LinkStatus {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Linked => "linked",
            Self::Rejected => "rejected",
        }
    }
}

impl FromStr for LinkStatus {
    type Err = anyhow::Error;

    fn from_str(s: &str) -> Result<Self> {
        match s.trim().to_ascii_lowercase().as_str() {
            "linked" => Ok(Self::Linked),
            "rejected" => Ok(Self::Rejected),
            other => {
                anyhow::bail!("Invalid link status '{other}': expected 'linked' or 'rejected'")
            }
        }
    }
}

/// Provenance of a [`feed_links`](LinkStatus) pairing between two subscribed feeds.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum FeedLinkOrigin {
    Auto,
    #[default]
    Manual,
}

impl FeedLinkOrigin {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Auto => "auto",
            Self::Manual => "manual",
        }
    }

    #[must_use]
    const fn tie_priority(self) -> u8 {
        match self {
            Self::Manual => 1,
            Self::Auto => 0,
        }
    }
}

impl FromStr for FeedLinkOrigin {
    type Err = anyhow::Error;

    fn from_str(s: &str) -> Result<Self> {
        match s.trim().to_ascii_lowercase().as_str() {
            "auto" => Ok(Self::Auto),
            "manual" => Ok(Self::Manual),
            other => {
                anyhow::bail!("Invalid feed link origin '{other}': expected 'auto' or 'manual'")
            }
        }
    }
}

/// Provenance of an [`entry_links`](LinkStatus) pairing between two reader-openable entries.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "snake_case"))]
pub enum EntryLinkOrigin {
    AutoUrl,
    AutoMatch,
    #[default]
    Manual,
}

impl EntryLinkOrigin {
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::AutoUrl => "auto_url",
            Self::AutoMatch => "auto_match",
            Self::Manual => "manual",
        }
    }

    #[must_use]
    const fn tie_priority(self) -> u8 {
        match self {
            Self::Manual => 2,
            Self::AutoUrl => 1,
            Self::AutoMatch => 0,
        }
    }
}

impl FromStr for EntryLinkOrigin {
    type Err = anyhow::Error;

    fn from_str(s: &str) -> Result<Self> {
        match s.trim().to_ascii_lowercase().replace('-', "_").as_str() {
            "auto_url" => Ok(Self::AutoUrl),
            "auto_match" => Ok(Self::AutoMatch),
            "manual" => Ok(Self::Manual),
            other => anyhow::bail!(
                "Invalid entry link origin '{other}': expected 'auto_url', 'auto_match', or 'manual'"
            ),
        }
    }
}

/// Canonicalizes an unordered ID pair into `(min, max)` in UTF-8 byte order (matching SQLite's
/// default `BINARY` collation and `CHECK (a < b)` constraints).
///
/// Trims whitespace and returns `None` if either ID is blank or both IDs are equal.
#[must_use]
pub fn canonical_link_pair(a: &str, b: &str) -> Option<(String, String)> {
    let ta = a.trim();
    let tb = b.trim();
    if ta.is_empty() || tb.is_empty() || ta == tb {
        return None;
    }
    match ta.as_bytes().cmp(tb.as_bytes()) {
        Ordering::Less => Some((ta.to_owned(), tb.to_owned())),
        Ordering::Greater => Some((tb.to_owned(), ta.to_owned())),
        Ordering::Equal => None,
    }
}

/// Deterministic primary representative rank for collapsing simulcast groups in global lists.
///
/// Lower rank wins: `PodcastEpisode` (0) < `Article` (1) < `Paper` (2) < `Video` (3) < other (4).
#[must_use]
pub const fn simulcast_primary_rank(kind: EntryKind) -> u8 {
    match kind {
        EntryKind::PodcastEpisode => 0,
        EntryKind::Article => 1,
        EntryKind::Paper => 2,
        EntryKind::Video => 3,
        _ => 4,
    }
}

/// Deterministically selects the primary entry ID for a simulcast group as the minimum by
/// `(simulcast_primary_rank(kind), id_bytes)`.
///
/// Blank IDs are ignored; returns `None` when no valid members exist.
#[must_use]
pub fn pick_simulcast_primary_entry_id(members: &[(String, EntryKind)]) -> Option<String> {
    members
        .iter()
        .filter_map(|(id, kind)| {
            let trimmed = id.trim();
            (!trimmed.is_empty()).then_some((simulcast_primary_rank(*kind), trimmed))
        })
        .min_by(|(rank_a, id_a), (rank_b, id_b)| {
            rank_a.cmp(rank_b).then_with(|| id_a.as_bytes().cmp(id_b.as_bytes()))
        })
        .map(|(_, id)| id.to_owned())
}

/// Returns whether an incoming simulcast link carrying `incoming_hlc` supersedes an existing row
/// carrying `existing_hlc` and dirty flag `local_dirty`.
///
/// Delegates to [`should_incoming_win_hlc`] so Server and Android converge identically.
#[must_use]
pub fn resolve_merged_link_hlc(
    existing_hlc: Option<&str>,
    incoming_hlc: &str,
    local_dirty: bool,
) -> bool {
    should_incoming_win_hlc(incoming_hlc, existing_hlc, local_dirty)
}

/// Clamps an optional confidence score into `[0.0, 1.0]`, normalizing `-0.0` to `0.0` and
/// replacing non-finite values with `None`.
#[must_use]
pub fn sanitize_link_confidence(confidence: Option<f64>) -> Option<f64> {
    confidence.filter(|c| c.is_finite()).map(|c| {
        let clamped = c.clamp(0.0, 1.0);
        if clamped == 0.0 { 0.0 } else { clamped }
    })
}

/// Keeps `static_video_feed_id` only when trimmed non-empty and equal to either `first_feed_id` or
/// `second_feed_id` (matching the SQLite `CHECK` constraint on `feed_links`).
#[must_use]
pub fn sanitize_static_video_feed_id(
    raw: Option<&str>,
    first_feed_id: &str,
    second_feed_id: &str,
) -> Option<String> {
    raw.map(str::trim)
        .filter(|s| !s.is_empty() && (*s == first_feed_id || *s == second_feed_id))
        .map(str::to_owned)
}

/// Exact bitwise equality for optional `f64` values (used for CRDT confidence comparisons).
#[must_use]
pub const fn opt_f64_bits_eq(a: Option<f64>, b: Option<f64>) -> bool {
    match (a, b) {
        (None, None) => true,
        (Some(x), Some(y)) => x.to_bits() == y.to_bits(),
        _ => false,
    }
}

/// Pure CRDT value representation of a `feed_links` row for LWW HLC merging.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FeedLinkMergeSnapshot {
    pub status: LinkStatus,
    pub origin: FeedLinkOrigin,
    pub static_video_feed_id: Option<String>,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

/// Outcome of [`resolve_merged_feed_link`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FeedLinkMergeOutcome {
    pub state: FeedLinkMergeSnapshot,
    pub incoming_won: bool,
    pub changed: bool,
}

/// Pure CRDT LWW merge for a `feed_links` row shared between Server and Android.
///
/// - Clamps incoming `updated_at` and validates `static_video_feed_id` against `(feed_a_id, feed_b_id)`.
/// - Uses strict `incoming > existing` when `local_dirty == true` (server or dirty Android row)
///   and `incoming >= existing` when `local_dirty == false` (clean Android row accepting echoes).
/// - On equal HLC with `local_dirty == true`, applies a deterministic safety-biased join
///   (`Rejected > Linked`, `Manual > Auto`, `max(updated_at)`).
#[must_use]
pub fn resolve_merged_feed_link(
    existing: Option<&FeedLinkMergeSnapshot>,
    incoming: &FeedLinkMergeSnapshot,
    first_feed_id: &str,
    second_feed_id: &str,
    now: UtcDateTime,
    local_dirty: bool,
) -> FeedLinkMergeOutcome {
    let norm_inc = FeedLinkMergeSnapshot {
        status: incoming.status,
        origin: incoming.origin,
        static_video_feed_id: sanitize_static_video_feed_id(
            incoming.static_video_feed_id.as_deref(),
            first_feed_id,
            second_feed_id,
        ),
        updated_at: clamp_incoming_timestamp(incoming.updated_at, now),
        hlc: incoming.hlc.trim().to_owned(),
    };

    let Some(ex) = existing else {
        return FeedLinkMergeOutcome { state: norm_inc, incoming_won: true, changed: true };
    };

    let ex_hlc = ex.hlc.trim();
    if ex_hlc.is_empty() {
        let changed = norm_inc != *ex;
        return FeedLinkMergeOutcome { state: norm_inc, incoming_won: true, changed };
    }

    match compare_hlc(&norm_inc.hlc, ex_hlc) {
        Ordering::Greater => {
            let changed = norm_inc != *ex;
            FeedLinkMergeOutcome { state: norm_inc, incoming_won: true, changed }
        }
        Ordering::Less => {
            FeedLinkMergeOutcome { state: ex.clone(), incoming_won: false, changed: false }
        }
        Ordering::Equal => {
            if !local_dirty {
                let changed = norm_inc != *ex;
                return FeedLinkMergeOutcome { state: norm_inc, incoming_won: true, changed };
            }
            let status =
                if ex.status == LinkStatus::Rejected || norm_inc.status == LinkStatus::Rejected {
                    LinkStatus::Rejected
                } else {
                    LinkStatus::Linked
                };
            let origin = if norm_inc.origin.tie_priority() > ex.origin.tie_priority() {
                norm_inc.origin
            } else {
                ex.origin
            };
            let ex_static = sanitize_static_video_feed_id(
                ex.static_video_feed_id.as_deref(),
                first_feed_id,
                second_feed_id,
            );
            let static_video_feed_id = if status == LinkStatus::Rejected {
                None
            } else {
                match (ex_static, norm_inc.static_video_feed_id) {
                    (Some(a), Some(b)) => Some(if a.as_bytes() <= b.as_bytes() { a } else { b }),
                    (Some(x), None) | (None, Some(x)) => Some(x),
                    (None, None) => None,
                }
            };
            let merged = FeedLinkMergeSnapshot {
                status,
                origin,
                static_video_feed_id,
                updated_at: ex.updated_at.max(norm_inc.updated_at),
                hlc: ex_hlc.to_owned(),
            };
            let changed = merged != *ex;
            let incoming_won = changed && merged.status == norm_inc.status;
            FeedLinkMergeOutcome { state: merged, incoming_won, changed }
        }
    }
}

/// Pure CRDT value representation of an `entry_links` row for LWW HLC merging.
#[derive(Debug, Clone)]
pub struct EntryLinkMergeSnapshot {
    pub status: LinkStatus,
    pub origin: EntryLinkOrigin,
    pub confidence: Option<f64>,
    pub updated_at: UtcDateTime,
    pub hlc: String,
}

impl PartialEq for EntryLinkMergeSnapshot {
    fn eq(&self, other: &Self) -> bool {
        self.status == other.status
            && self.origin == other.origin
            && opt_f64_bits_eq(self.confidence, other.confidence)
            && self.updated_at == other.updated_at
            && self.hlc == other.hlc
    }
}

/// Outcome of [`resolve_merged_entry_link`].
#[derive(Debug, Clone, PartialEq)]
pub struct EntryLinkMergeOutcome {
    pub state: EntryLinkMergeSnapshot,
    pub incoming_won: bool,
    pub changed: bool,
}

/// Pure CRDT LWW merge for an `entry_links` row shared between Server and Android.
///
/// - Clamps incoming `updated_at` and sanitizes `confidence` into `[0.0, 1.0]`.
/// - Uses strict `incoming > existing` when `local_dirty == true` and `incoming >= existing`
///   when `local_dirty == false`.
/// - On equal HLC with `local_dirty == true`, applies a deterministic safety-biased join
///   (`Rejected > Linked`, `Manual > AutoUrl > AutoMatch`, `max(updated_at)`).
#[must_use]
pub fn resolve_merged_entry_link(
    existing: Option<&EntryLinkMergeSnapshot>,
    incoming: &EntryLinkMergeSnapshot,
    now: UtcDateTime,
    local_dirty: bool,
) -> EntryLinkMergeOutcome {
    let norm_inc = EntryLinkMergeSnapshot {
        status: incoming.status,
        origin: incoming.origin,
        confidence: sanitize_link_confidence(incoming.confidence),
        updated_at: clamp_incoming_timestamp(incoming.updated_at, now),
        hlc: incoming.hlc.trim().to_owned(),
    };

    let Some(ex) = existing else {
        return EntryLinkMergeOutcome { state: norm_inc, incoming_won: true, changed: true };
    };

    let ex_hlc = ex.hlc.trim();
    if ex_hlc.is_empty() {
        let changed = norm_inc != *ex;
        return EntryLinkMergeOutcome { state: norm_inc, incoming_won: true, changed };
    }

    match compare_hlc(&norm_inc.hlc, ex_hlc) {
        Ordering::Greater => {
            let changed = norm_inc != *ex;
            EntryLinkMergeOutcome { state: norm_inc, incoming_won: true, changed }
        }
        Ordering::Less => {
            EntryLinkMergeOutcome { state: ex.clone(), incoming_won: false, changed: false }
        }
        Ordering::Equal => {
            if !local_dirty {
                let changed = norm_inc != *ex;
                return EntryLinkMergeOutcome { state: norm_inc, incoming_won: true, changed };
            }
            let status =
                if ex.status == LinkStatus::Rejected || norm_inc.status == LinkStatus::Rejected {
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
                (Some(a), None) => Some(a),
                (None, Some(b)) => Some(b),
                (None, None) => None,
            };
            let merged = EntryLinkMergeSnapshot {
                status,
                origin,
                confidence,
                updated_at: ex.updated_at.max(norm_inc.updated_at),
                hlc: ex_hlc.to_owned(),
            };
            let changed = merged != *ex;
            let incoming_won = changed && merged.status == norm_inc.status;
            EntryLinkMergeOutcome { state: merged, incoming_won, changed }
        }
    }
}

#[cfg(test)]
mod tests {
    use jiff::SignedDuration;

    use super::*;

    #[test]
    fn canonical_link_pair_trims_orders_and_rejects_invalid() {
        assert_eq!(canonical_link_pair("", "b"), None);
        assert_eq!(canonical_link_pair("a", "   "), None);
        assert_eq!(canonical_link_pair("same", " same "), None);
        assert_eq!(
            canonical_link_pair(" z-id ", "a-id"),
            Some(("a-id".to_owned(), "z-id".to_owned()))
        );
        assert_eq!(
            canonical_link_pair("a-id", "b-id"),
            Some(("a-id".to_owned(), "b-id".to_owned()))
        );
    }

    #[test]
    fn primary_rank_and_picker_are_deterministic() {
        assert_eq!(simulcast_primary_rank(EntryKind::PodcastEpisode), 0);
        assert_eq!(simulcast_primary_rank(EntryKind::Article), 1);
        assert_eq!(simulcast_primary_rank(EntryKind::Paper), 2);
        assert_eq!(simulcast_primary_rank(EntryKind::Video), 3);
        assert_eq!(simulcast_primary_rank(EntryKind::Book), 4);

        let members = vec![
            ("vid-1".to_owned(), EntryKind::Video),
            ("art-2".to_owned(), EntryKind::Article),
            ("pod-9".to_owned(), EntryKind::PodcastEpisode),
            ("pap-0".to_owned(), EntryKind::Paper),
        ];
        assert_eq!(pick_simulcast_primary_entry_id(&members).as_deref(), Some("pod-9"));

        let tied = vec![
            ("b-id".to_owned(), EntryKind::Video),
            ("a-id".to_owned(), EntryKind::Video),
            ("   ".to_owned(), EntryKind::PodcastEpisode),
        ];
        assert_eq!(pick_simulcast_primary_entry_id(&tied).as_deref(), Some("a-id"));
        assert_eq!(pick_simulcast_primary_entry_id(&[]), None);
    }

    #[test]
    fn feed_and_entry_link_lww_merge_converges_and_sanitizes() {
        let now = UtcDateTime::now();
        let t1 = now - SignedDuration::from_mins(10);
        let t2 = now - SignedDuration::from_mins(5);
        let hlc1 = "001780000001000-0000-peer-a".to_owned();
        let hlc2 = "001780000002000-0000-peer-b".to_owned();
        let hlc3 = "001780000003000-0000-peer-a".to_owned();

        // FeedLink: invalid static_video_feed_id is cleared; LWW transitions linked -> rejected -> linked.
        let inc1 = FeedLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: FeedLinkOrigin::Auto,
            static_video_feed_id: Some("unrelated-feed".to_owned()),
            updated_at: t1,
            hlc: hlc1.clone(),
        };
        let out1 = resolve_merged_feed_link(None, &inc1, "feed-a", "feed-b", now, true);
        assert!(out1.incoming_won && out1.changed);
        assert_eq!(out1.state.static_video_feed_id, None);

        let inc2 = FeedLinkMergeSnapshot {
            status: LinkStatus::Rejected,
            origin: FeedLinkOrigin::Manual,
            static_video_feed_id: Some("feed-b".to_owned()),
            updated_at: t2,
            hlc: hlc2.clone(),
        };
        let out2 =
            resolve_merged_feed_link(Some(&out1.state), &inc2, "feed-a", "feed-b", now, true);
        assert!(out2.incoming_won && out2.changed);
        assert_eq!(out2.state.status, LinkStatus::Rejected);
        assert_eq!(out2.state.static_video_feed_id.as_deref(), Some("feed-b"));

        // Stale incoming loses to newer existing.
        let stale =
            resolve_merged_feed_link(Some(&out2.state), &inc1, "feed-a", "feed-b", now, true);
        assert!(!stale.incoming_won && !stale.changed);
        assert_eq!(stale.state.status, LinkStatus::Rejected);

        // Newer re-link wins.
        let inc3 = FeedLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: FeedLinkOrigin::Manual,
            static_video_feed_id: Some("feed-a".to_owned()),
            updated_at: now,
            hlc: hlc3,
        };
        let out3 =
            resolve_merged_feed_link(Some(&out2.state), &inc3, "feed-a", "feed-b", now, true);
        assert!(out3.incoming_won && out3.changed);
        assert_eq!(out3.state.status, LinkStatus::Linked);
        assert_eq!(out3.state.static_video_feed_id.as_deref(), Some("feed-a"));

        // EntryLink: confidence sanitized; equal-HLC tie prefers Rejected over Linked.
        let e1 = EntryLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: EntryLinkOrigin::AutoMatch,
            confidence: Some(1.75),
            updated_at: t1,
            hlc: hlc1.clone(),
        };
        let e_out1 = resolve_merged_entry_link(None, &e1, now, true);
        assert_eq!(e_out1.state.confidence, Some(1.0));

        let e_nan = EntryLinkMergeSnapshot {
            status: LinkStatus::Linked,
            origin: EntryLinkOrigin::AutoUrl,
            confidence: Some(f64::NAN),
            updated_at: t1,
            hlc: hlc1.clone(),
        };
        assert_eq!(resolve_merged_entry_link(None, &e_nan, now, true).state.confidence, None);

        let e_tie_reject = EntryLinkMergeSnapshot {
            status: LinkStatus::Rejected,
            origin: EntryLinkOrigin::Manual,
            confidence: None,
            updated_at: t2,
            hlc: hlc1.clone(),
        };
        let tie_out = resolve_merged_entry_link(Some(&e_out1.state), &e_tie_reject, now, true);
        assert!(tie_out.changed && tie_out.incoming_won);
        assert_eq!(tie_out.state.status, LinkStatus::Rejected);
        assert_eq!(tie_out.state.origin, EntryLinkOrigin::Manual);

        // Clean Android row accepts equal-HLC server echo.
        assert!(resolve_merged_link_hlc(Some(&hlc2), &hlc2, false));
        assert!(!resolve_merged_link_hlc(Some(&hlc2), &hlc2, true));
        assert!(resolve_merged_link_hlc(None, &hlc1, true));
    }

    #[test]
    fn equal_hlc_feed_and_entry_link_joins_are_commutative_and_associative() {
        let now = UtcDateTime::now();
        let t1 = now - SignedDuration::from_mins(5);
        let t2 = now - SignedDuration::from_mins(2);
        let hlc = "001780000005000-0000-peer-x";

        // `-0.0` normalizes to `+0.0` so bit comparisons stay canonical.
        assert_eq!(sanitize_link_confidence(Some(-0.0)).map(f64::to_bits), Some(0.0_f64.to_bits()));

        // Exhaustive commutativity and associativity for `resolve_merged_feed_link`.
        let feed_snaps: Vec<FeedLinkMergeSnapshot> = [LinkStatus::Linked, LinkStatus::Rejected]
            .into_iter()
            .flat_map(|status| {
                [FeedLinkOrigin::Auto, FeedLinkOrigin::Manual].into_iter().flat_map(move |origin| {
                    [None, Some("feed-a"), Some("feed-b")].into_iter().flat_map(move |sv| {
                        [t1, t2].into_iter().map(move |ts| FeedLinkMergeSnapshot {
                            status,
                            origin,
                            static_video_feed_id: sv.map(str::to_owned),
                            updated_at: ts,
                            hlc: hlc.to_owned(),
                        })
                    })
                })
            })
            .collect();

        for a in &feed_snaps {
            for b in &feed_snaps {
                let ab = resolve_merged_feed_link(Some(a), b, "feed-a", "feed-b", now, true).state;
                let ba = resolve_merged_feed_link(Some(b), a, "feed-a", "feed-b", now, true).state;
                assert_eq!(ab, ba, "feed link equal-HLC join must be commutative: a={a:?} b={b:?}");
                if ab.status == LinkStatus::Rejected {
                    assert_eq!(
                        ab.static_video_feed_id, None,
                        "equal-HLC rejected feed link must always clear static_video_feed_id"
                    );
                }
            }
        }
        // Spot-check associativity across distinct triples.
        let feed_sample: Vec<&FeedLinkMergeSnapshot> = feed_snaps.iter().step_by(3).collect();
        for a in &feed_sample {
            for b in &feed_sample {
                for c in &feed_sample {
                    let ab =
                        resolve_merged_feed_link(Some(a), b, "feed-a", "feed-b", now, true).state;
                    let ab_c =
                        resolve_merged_feed_link(Some(&ab), c, "feed-a", "feed-b", now, true).state;
                    let bc =
                        resolve_merged_feed_link(Some(b), c, "feed-a", "feed-b", now, true).state;
                    let a_bc =
                        resolve_merged_feed_link(Some(a), &bc, "feed-a", "feed-b", now, true).state;
                    assert_eq!(ab_c, a_bc, "feed link equal-HLC join must be associative");
                }
            }
        }

        // Exhaustive commutativity and associativity for `resolve_merged_entry_link`.
        let entry_snaps: Vec<EntryLinkMergeSnapshot> = [LinkStatus::Linked, LinkStatus::Rejected]
            .into_iter()
            .flat_map(|status| {
                [EntryLinkOrigin::AutoMatch, EntryLinkOrigin::AutoUrl, EntryLinkOrigin::Manual]
                    .into_iter()
                    .flat_map(move |origin| {
                        [None, Some(-0.0), Some(0.0), Some(0.5), Some(0.9)].into_iter().map(
                            move |conf| EntryLinkMergeSnapshot {
                                status,
                                origin,
                                confidence: conf,
                                updated_at: if conf.is_some() { t2 } else { t1 },
                                hlc: hlc.to_owned(),
                            },
                        )
                    })
            })
            .collect();

        for a in &entry_snaps {
            for b in &entry_snaps {
                let ab = resolve_merged_entry_link(Some(a), b, now, true).state;
                let ba = resolve_merged_entry_link(Some(b), a, now, true).state;
                assert_eq!(
                    ab, ba,
                    "entry link equal-HLC join must be commutative: a={a:?} b={b:?}"
                );
            }
        }
        let entry_sample: Vec<&EntryLinkMergeSnapshot> = entry_snaps.iter().step_by(5).collect();
        for a in &entry_sample {
            for b in &entry_sample {
                for c in &entry_sample {
                    let ab = resolve_merged_entry_link(Some(a), b, now, true).state;
                    let ab_c = resolve_merged_entry_link(Some(&ab), c, now, true).state;
                    let bc = resolve_merged_entry_link(Some(b), c, now, true).state;
                    let a_bc = resolve_merged_entry_link(Some(a), &bc, now, true).state;
                    assert_eq!(ab_c, a_bc, "entry link equal-HLC join must be associative");
                }
            }
        }
    }
}
