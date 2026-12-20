use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::{identity::canonicalize_sync_url, url_guard::parse_public_url};

pub const SERVER_PEER_ID: &str = "server";
pub const PEER_LEASE_TTL_MINUTES: i64 = 120;
pub const DEFAULT_ONLINE_PEER_WEIGHT: f64 = 1.0;
pub const MAX_CONSECUTIVE_FAILURES: i64 = 20;
const DEFAULT_MAX_BACKOFF_SECS: i64 = 24 * 3600;
pub const ABSOLUTE_MAX_BACKOFF_SECS: i64 = 7 * 24 * 3600;
const THROUGHPUT_EWMA_ALPHA: f64 = 0.2;
pub const MIN_PEER_WEIGHT: f64 = 0.2;
pub const MAX_CELLULAR_PEER_WEIGHT: f64 = 2.0;
pub const MAX_PEER_WEIGHT: f64 = 10.0;

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "sqlx", derive(sqlx::Type))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "lowercase")]
#[cfg_attr(feature = "sqlx", sqlx(type_name = "TEXT", rename_all = "lowercase"))]
pub enum NetworkTier {
    Wired,
    #[default]
    Wifi,
    Cellular,
    Offline,
}

impl NetworkTier {
    #[must_use]
    pub fn parse_flexible(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "wired" => Self::Wired,
            "cellular" => Self::Cellular,
            "offline" => Self::Offline,
            _ => Self::Wifi,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct PeerNode {
    pub peer_id: String,
    pub device_name: String,
    pub network_tier: NetworkTier,
    pub weight: f64,
    pub last_seen_at: crate::UtcDateTime,
}

/// Minimal feed state required by the pure cooperative-polling scheduler.
pub trait PollableFeed {
    fn url_str(&self) -> &str;
    fn poll_interval_mins(&self) -> i64;
    fn is_active(&self) -> bool;
    fn last_polled(&self) -> Option<DateTime<Utc>>;
    fn last_polled_by(&self) -> Option<&str>;
    fn last_error(&self) -> Option<&str>;
    fn last_error_by(&self) -> Option<&str>;
    fn consecutive_failures(&self) -> i64;
}

/// Plain value implementation of [`PollableFeed`] for pure tests and non-DB callers.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct FeedPollState {
    pub url: String,
    pub poll_interval: i64,
    pub is_active: bool,
    pub last_polled: Option<crate::UtcDateTime>,
    pub last_polled_by: Option<String>,
    pub last_error: Option<String>,
    pub last_error_by: Option<String>,
    pub consecutive_failures: i64,
}

impl PollableFeed for FeedPollState {
    fn url_str(&self) -> &str {
        self.url.as_str()
    }
    fn poll_interval_mins(&self) -> i64 {
        self.poll_interval
    }
    fn is_active(&self) -> bool {
        self.is_active
    }
    fn last_polled(&self) -> Option<DateTime<Utc>> {
        self.last_polled
    }
    fn last_polled_by(&self) -> Option<&str> {
        self.last_polled_by.as_deref()
    }
    fn last_error(&self) -> Option<&str> {
        self.last_error.as_deref()
    }
    fn last_error_by(&self) -> Option<&str> {
        self.last_error_by.as_deref()
    }
    fn consecutive_failures(&self) -> i64 {
        self.consecutive_failures
    }
}

/// Maps `(peer_id, feed_url, epoch)` deterministically to a uniform value in `(0.0, 1.0)`
/// using the top 53 bits of SHA-256. Identical across Rust and Kotlin/JVM.
#[must_use]
#[allow(clippy::cast_precision_loss)]
fn rendezvous_uniform_unit(peer_id: &str, feed_url: &str, epoch: i64) -> f64 {
    let mut hasher = Sha256::new();
    hasher.update(b"roche:hrw:v1:");
    hasher.update(peer_id.as_bytes());
    hasher.update(b"\0");
    hasher.update(feed_url.as_bytes());
    hasher.update(b"\0");
    hasher.update(epoch.to_string().as_bytes());
    let digest = hasher.finalize();
    let mut head = [0u8; 8];
    head.copy_from_slice(&digest[..8]);
    let raw = u64::from_be_bytes(head);
    let top53 = raw >> 11;
    ((top53 as f64) + 0.5) / ((1u64 << 53) as f64)
}

/// Computes a deterministic per-feed phase offset in `[0, interval_secs)` from the canonicalized
/// feed URL. Bit-for-bit identical across Rust and Kotlin/JVM.
#[must_use]
pub fn feed_phase_offset_secs(feed_url: &str, poll_interval_mins: i64) -> i64 {
    let interval_secs = poll_interval_mins.max(1).saturating_mul(60);
    let canon_url = canonicalize_sync_url(feed_url);
    let mut hasher = Sha256::new();
    hasher.update(b"roche:phase:v1:");
    hasher.update(canon_url.as_bytes());
    let digest = hasher.finalize();
    let mut head = [0u8; 8];
    head.copy_from_slice(&digest[..8]);
    let raw = u64::from_be_bytes(head);
    let interval_u64 = u64::try_from(interval_secs).unwrap_or(60);
    i64::try_from(raw % interval_u64).unwrap_or(0)
}

/// Returns the earliest phase-aligned epoch second `>= earliest_epoch_secs` matching `phase_secs`
/// modulo `interval_secs`.
#[must_use]
pub const fn next_phase_slot_at_or_after(
    earliest_epoch_secs: i64,
    phase_secs: i64,
    interval_secs: i64,
) -> i64 {
    let safe_interval = if interval_secs < 1 { 1 } else { interval_secs };
    let safe_phase = phase_secs.rem_euclid(safe_interval);
    let slot = earliest_epoch_secs
        .saturating_sub(safe_phase)
        .saturating_add(safe_interval - 1)
        .div_euclid(safe_interval);
    slot.saturating_mul(safe_interval).saturating_add(safe_phase)
}

/// Computes the target delay in seconds before the next poll, applying exponential backoff when
/// `consecutive_failures > 0`.
#[must_use]
pub fn target_poll_interval_secs(poll_interval_mins: i64, consecutive_failures: i64) -> i64 {
    let interval_secs = poll_interval_mins.max(1).saturating_mul(60);
    if consecutive_failures <= 0 {
        return interval_secs;
    }
    let cap_secs = DEFAULT_MAX_BACKOFF_SECS
        .max(interval_secs.saturating_mul(4))
        .min(ABSOLUTE_MAX_BACKOFF_SECS);
    let shift = u32::try_from(consecutive_failures.clamp(1, 16)).unwrap_or(1);
    let backed_off = interval_secs.saturating_mul(1_i64 << shift);
    backed_off.min(cap_secs).max(interval_secs)
}

/// Computes the next scheduled phase-aligned poll timestamp in Unix epoch seconds.
#[must_use]
pub fn next_scheduled_poll_epoch_secs(
    feed_url: &str,
    poll_interval_mins: i64,
    last_polled_epoch_secs: i64,
    consecutive_failures: i64,
) -> i64 {
    let interval = poll_interval_mins.max(1).saturating_mul(60);
    let phase = feed_phase_offset_secs(feed_url, poll_interval_mins);
    let earliest = if consecutive_failures <= 0 {
        let min_healthy_gap = (interval / 10).min(120);
        last_polled_epoch_secs.saturating_add(min_healthy_gap)
    } else {
        let target_delay = target_poll_interval_secs(poll_interval_mins, consecutive_failures);
        let snap_margin = interval / 2;
        last_polled_epoch_secs.saturating_add(target_delay).saturating_sub(snap_margin)
    };
    next_phase_slot_at_or_after(earliest, phase, interval)
}

/// Normalizes `consecutive_failures` against `last_error`:
/// - Blank/absent `last_error` yields `0`.
/// - Non-blank `last_error` with `<= 0` (e.g. from a pre-upgrade peer) yields `1`.
/// - Otherwise clamps to `[1, MAX_CONSECUTIVE_FAILURES]`.
#[must_use]
pub fn normalize_consecutive_failures(last_error: Option<&str>, raw: i64) -> i64 {
    let has_error = last_error.is_some_and(|e| !e.trim().is_empty());
    if !has_error {
        0
    } else if raw <= 0 {
        1
    } else {
        raw.min(MAX_CONSECUTIVE_FAILURES)
    }
}

/// Computes a peer's dynamic polling weight from processed work and elapsed wall-clock time.
///
/// Before any work is measured (`feeds_completed == 0`), returns `DEFAULT_ONLINE_PEER_WEIGHT` (1.0)
/// so all online peers start with an equal preliminary allocation.
#[must_use]
#[allow(clippy::cast_precision_loss)]
pub fn compute_throughput_weight(
    feeds_completed: usize,
    items_processed: usize,
    elapsed_secs: f64,
) -> f64 {
    if feeds_completed == 0 || !elapsed_secs.is_finite() {
        return DEFAULT_ONLINE_PEER_WEIGHT;
    }
    let safe_secs = elapsed_secs.max(0.05);
    let work_units = (feeds_completed as f64) + (items_processed as f64) / 25.0;
    let units_per_sec = work_units / safe_secs;
    units_per_sec.clamp(MIN_PEER_WEIGHT, MAX_PEER_WEIGHT)
}

/// Folds a per-feed throughput weight sample into the peer's EWMA throughput weight.
#[must_use]
#[allow(clippy::suboptimal_flops)]
pub fn update_throughput_ewma(current_weight: f64, sample_weight: f64) -> f64 {
    let base = if current_weight.is_finite() && current_weight > 0.0 {
        current_weight.clamp(MIN_PEER_WEIGHT, MAX_PEER_WEIGHT)
    } else {
        DEFAULT_ONLINE_PEER_WEIGHT
    };
    let sample = if sample_weight.is_finite() {
        sample_weight.clamp(MIN_PEER_WEIGHT, MAX_PEER_WEIGHT)
    } else {
        base
    };
    (THROUGHPUT_EWMA_ALPHA * sample + (1.0 - THROUGHPUT_EWMA_ALPHA) * base)
        .clamp(MIN_PEER_WEIGHT, MAX_PEER_WEIGHT)
}

#[must_use]
#[allow(clippy::cast_precision_loss)]
fn peer_liveness_factor(last_seen_at: DateTime<Utc>, now: DateTime<Utc>) -> f64 {
    let stale_secs = (now - last_seen_at).num_seconds();
    if stale_secs <= 120 { 1.0 } else { 1.0 / (1.0 + ((stale_secs - 120) as f64) / 180.0) }
}

/// Computes the effective polling weight of `peer` for a specific feed, incorporating
/// measured throughput (`peer.weight`) and reachability health (`last_error_by` / `last_polled_by`).
#[must_use]
pub fn effective_peer_weight(
    peer: &PeerNode,
    last_polled_by: Option<&str>,
    last_error: Option<&str>,
    last_error_by: Option<&str>,
) -> f64 {
    if peer.network_tier == NetworkTier::Offline || !peer.weight.is_finite() {
        return 0.0;
    }
    let base = peer.weight.clamp(0.0, MAX_PEER_WEIGHT);
    if base <= 0.0 {
        return 0.0;
    }
    let clean_err_by = last_error_by.map(str::trim).filter(|s| !s.is_empty());
    let clean_polled_by = last_polled_by.map(str::trim).filter(|s| !s.is_empty());
    if last_error.is_some_and(|e| !e.trim().is_empty()) {
        if clean_err_by == Some(peer.peer_id.as_str()) { base * 0.05 } else { base * 2.0 }
    } else if clean_polled_by == Some(peer.peer_id.as_str()) {
        base * 1.1
    } else {
        base
    }
}

/// Dynamic throughput-weighted Rendezvous Hash (HRW) peer selector with phase-aligned epochs.
///
/// Preliminarily splits feeds equally (`weight = 1.0`) and dynamically shifts larger portions
/// to whichever peer has higher measured processing throughput (`peer.weight`) and liveness.
#[must_use]
#[allow(clippy::too_many_arguments)]
pub fn select_feed_poller<'a>(
    peers: &'a [PeerNode],
    feed_url: &str,
    poll_interval_mins: i64,
    now: DateTime<Utc>,
    last_polled_by: Option<&str>,
    last_error: Option<&str>,
    last_error_by: Option<&str>,
    local_boost: Option<(&str, f64)>,
) -> Option<&'a str> {
    let interval_secs = poll_interval_mins.max(1).saturating_mul(60);
    let canon_url = canonicalize_sync_url(feed_url);
    let phase_secs = feed_phase_offset_secs(&canon_url, poll_interval_mins);
    let epoch = now.timestamp().saturating_sub(phase_secs).div_euclid(interval_secs);

    let mut best_peer: Option<(&'a str, f64)> = None;
    for peer in peers {
        let mut weight = effective_peer_weight(peer, last_polled_by, last_error, last_error_by)
            * peer_liveness_factor(peer.last_seen_at, now);
        if let Some((boost_peer_id, factor)) = local_boost
            && peer.peer_id == boost_peer_id
        {
            let safe_factor = if factor.is_finite() { factor } else { 1.0 };
            weight *= safe_factor;
        }
        if !weight.is_finite() || weight <= 0.0 {
            continue;
        }
        let u = rendezvous_uniform_unit(&peer.peer_id, &canon_url, epoch);
        let score = -weight / u.ln();
        if !score.is_finite() {
            continue;
        }
        match best_peer {
            None => best_peer = Some((peer.peer_id.as_str(), score)),
            Some((best_id, best_score)) => {
                if score > best_score
                    || ((score - best_score).abs() <= f64::EPSILON
                        && peer.peer_id.as_str() < best_id)
                {
                    best_peer = Some((peer.peer_id.as_str(), score));
                }
            }
        }
    }
    best_peer.map(|(id, _)| id)
}

struct EvaluatedPollSchedule {
    is_cross_peer_rescue: bool,
    due_at_secs: i64,
    interval_secs: i64,
}

fn evaluate_poll_schedule<F: PollableFeed>(
    local_peer_id: &str,
    feed: &F,
    now_secs: i64,
) -> EvaluatedPollSchedule {
    let has_error = feed.last_error().is_some_and(|e| !e.trim().is_empty());
    let effective_failures =
        normalize_consecutive_failures(feed.last_error(), feed.consecutive_failures());

    // Allow ONE immediate cross-peer rescue when a different peer hit failure #1.
    // Once a second peer also fails (`effective_failures >= 2`), immediate rescue stops
    // and exponential backoff applies to all peers (no ping-pong!).
    let is_cross_peer_rescue = has_error
        && effective_failures == 1
        && feed
            .last_error_by()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .is_some_and(|err_peer| err_peer != local_peer_id);

    let interval_secs = feed.poll_interval_mins().max(1).saturating_mul(60);
    let due_at_secs = feed.last_polled().map_or(now_secs, |lp| {
        next_scheduled_poll_epoch_secs(
            feed.url_str(),
            feed.poll_interval_mins(),
            lp.timestamp(),
            effective_failures,
        )
    });
    EvaluatedPollSchedule { is_cross_peer_rescue, due_at_secs, interval_secs }
}

/// Returns `true` when `feed` is active and either normally due or eligible for immediate
/// single-hop cross-peer rescue by `local_peer_id` at `now`.
#[must_use]
pub fn is_feed_due_or_rescue_for_peer<F: PollableFeed>(
    local_peer_id: &str,
    feed: &F,
    now: DateTime<Utc>,
) -> bool {
    if !feed.is_active() {
        return false;
    }
    let now_secs = now.timestamp();
    let schedule = evaluate_poll_schedule(local_peer_id, feed, now_secs);
    schedule.is_cross_peer_rescue || now_secs >= schedule.due_at_secs
}

/// Like [`should_peer_poll_feed`], with optional local-only polling for non-public URLs.
///
/// When `force_local_for_non_public` is `true`, LAN/tailnet/localhost URLs are evaluated locally
/// so a mobile peer never delegates private-network feeds to a remote peer that cannot reach them.
#[must_use]
pub fn should_peer_poll_feed_with_policy<F: PollableFeed>(
    local_peer_id: &str,
    active_peers: &[PeerNode],
    feed: &F,
    now: DateTime<Utc>,
    force_local_for_non_public: bool,
) -> bool {
    if force_local_for_non_public && parse_public_url(feed.url_str()).is_err() {
        return is_feed_due_or_rescue_for_peer(local_peer_id, feed, now);
    }
    should_peer_poll_feed(local_peer_id, active_peers, feed, now)
}

/// Determines whether `local_peer_id` should poll `feed` at `now` given `active_peers`.
///
/// Uses deterministic per-feed phase slots for healthy feeds, exponential backoff for failing
/// feeds, single-hop cross-peer rescue on failure #1 (without ping-pong), and progressive overdue
/// rescue relative to the scheduled due time.
#[must_use]
#[allow(clippy::cast_precision_loss)]
pub fn should_peer_poll_feed<F: PollableFeed>(
    local_peer_id: &str,
    active_peers: &[PeerNode],
    feed: &F,
    now: DateTime<Utc>,
) -> bool {
    if !feed.is_active() {
        return false;
    }
    let now_secs = now.timestamp();
    let schedule = evaluate_poll_schedule(local_peer_id, feed, now_secs);
    let is_normally_due = now_secs >= schedule.due_at_secs;
    if !schedule.is_cross_peer_rescue && !is_normally_due {
        return false;
    }

    let overdue_secs = now_secs.saturating_sub(schedule.due_at_secs).max(0);

    // If a feed is overdue by >= 1 full interval past `due_at_secs`, any active peer can rescue
    // it even if another peer won the initial allocation for the current epoch.
    if feed.last_polled().is_some() && overdue_secs >= schedule.interval_secs {
        return true;
    }

    if active_peers.len() <= 1 {
        return true;
    }

    let local_steal_boost = if overdue_secs > 0 {
        let overdue_ratio = (overdue_secs as f64) / (schedule.interval_secs as f64);
        (4.0 * overdue_ratio).mul_add(overdue_ratio, 1.0)
    } else {
        1.0
    };

    select_feed_poller(
        active_peers,
        feed.url_str(),
        feed.poll_interval_mins(),
        now,
        feed.last_polled_by(),
        feed.last_error(),
        feed.last_error_by(),
        Some((local_peer_id, local_steal_boost)),
    ) == Some(local_peer_id)
}

#[must_use]
pub fn bound_peer_weight(network_tier: NetworkTier, raw_weight: Option<f64>) -> f64 {
    let finite = raw_weight.filter(|w| w.is_finite());
    match network_tier {
        NetworkTier::Offline => 0.0,
        NetworkTier::Cellular => {
            finite.unwrap_or(0.5).clamp(MIN_PEER_WEIGHT, MAX_CELLULAR_PEER_WEIGHT)
        }
        NetworkTier::Wifi | NetworkTier::Wired => {
            finite.unwrap_or(DEFAULT_ONLINE_PEER_WEIGHT).clamp(MIN_PEER_WEIGHT, MAX_PEER_WEIGHT)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_compute_throughput_weight_non_finite_and_due_or_rescue() {
        assert!(
            (compute_throughput_weight(0, 10, 1.0) - DEFAULT_ONLINE_PEER_WEIGHT).abs() <= 1e-12
        );
        assert!(
            (compute_throughput_weight(3, 10, f64::NAN) - DEFAULT_ONLINE_PEER_WEIGHT).abs()
                <= 1e-12
        );
        assert!(
            (compute_throughput_weight(3, 10, f64::INFINITY) - DEFAULT_ONLINE_PEER_WEIGHT).abs()
                <= 1e-12
        );

        let now = DateTime::from_timestamp(1_700_000_000, 0).unwrap_or(DateTime::<Utc>::UNIX_EPOCH);
        let lan_feed = FeedPollState {
            url: "http://192.168.1.50/rss.xml".to_owned(),
            poll_interval: 30,
            is_active: true,
            last_polled: None,
            last_polled_by: None,
            last_error: None,
            last_error_by: None,
            consecutive_failures: 0,
        };
        assert!(is_feed_due_or_rescue_for_peer("android-1", &lan_feed, now));
    }

    #[test]
    fn test_select_feed_poller_canonicalizes_feed_url() {
        let now = DateTime::from_timestamp(1_700_000_000, 0).unwrap_or(DateTime::<Utc>::UNIX_EPOCH);
        let peers = vec![
            PeerNode {
                peer_id: "server".to_owned(),
                device_name: "Server".to_owned(),
                network_tier: NetworkTier::Wired,
                weight: 1.0,
                last_seen_at: now,
            },
            PeerNode {
                peer_id: "android-pixel".to_owned(),
                device_name: "Pixel".to_owned(),
                network_tier: NetworkTier::Wifi,
                weight: 1.0,
                last_seen_at: now,
            },
            PeerNode {
                peer_id: "android-tablet".to_owned(),
                device_name: "Tablet".to_owned(),
                network_tier: NetworkTier::Wifi,
                weight: 1.0,
                last_seen_at: now,
            },
        ];
        let canon = select_feed_poller(
            &peers,
            "https://blog.rust-lang.org/feed.xml",
            30,
            now,
            None,
            None,
            None,
            None,
        );
        let messy = select_feed_poller(
            &peers,
            "  HTTPS://Blog.Rust-Lang.ORG:443/feed.xml  ",
            30,
            now,
            None,
            None,
            None,
            None,
        );
        assert!(canon.is_some());
        assert_eq!(messy, canon);
    }

    #[test]
    fn test_effective_weight_nan_phase_spread_slot_stability_and_backoff_caps() {
        let now = DateTime::from_timestamp(1_780_315_200, 0).unwrap_or(DateTime::<Utc>::UNIX_EPOCH);
        let nan_peer = PeerNode {
            peer_id: "bad".to_owned(),
            device_name: "Bad".to_owned(),
            network_tier: NetworkTier::Wifi,
            weight: f64::NAN,
            last_seen_at: now,
        };
        let ok_peer = PeerNode {
            peer_id: "good".to_owned(),
            device_name: "Good".to_owned(),
            network_tier: NetworkTier::Wifi,
            weight: 1.0,
            last_seen_at: now,
        };
        assert!(effective_peer_weight(&nan_peer, None, None, None).abs() <= f64::EPSILON);
        assert_eq!(
            select_feed_poller(
                &[nan_peer, ok_peer],
                "https://example.com/rss.xml",
                30,
                now,
                None,
                None,
                None,
                None,
            ),
            Some("good")
        );

        let url = "https://blog.rust-lang.org/feed.xml";
        let interval_secs = 1_800_i64;
        let phase = feed_phase_offset_secs(url, 30);
        assert!((0..interval_secs).contains(&phase));
        let phases: Vec<i64> = (0..100)
            .map(|i| feed_phase_offset_secs(&format!("https://feed-{i}.example.com/rss.xml"), 30))
            .collect();
        let distinct_phases: std::collections::HashSet<i64> = phases.iter().copied().collect();
        assert!(distinct_phases.len() >= 85);
        assert!(phases.iter().any(|&p| p < 450));
        assert!(phases.iter().any(|&p| (450..=1_350).contains(&p)));
        assert!(phases.iter().any(|&p| p > 1_350));

        let peers = vec![
            PeerNode {
                peer_id: "server".to_owned(),
                device_name: "Headless".to_owned(),
                network_tier: NetworkTier::Wired,
                weight: 1.0,
                last_seen_at: now,
            },
            PeerNode {
                peer_id: "android-1".to_owned(),
                device_name: "Pixel".to_owned(),
                network_tier: NetworkTier::Wifi,
                weight: 1.0,
                last_seen_at: now,
            },
        ];
        let slot_start = 1_780_315_200 + phase;
        let slot_start_dt =
            DateTime::from_timestamp(slot_start, 0).unwrap_or(DateTime::<Utc>::UNIX_EPOCH);
        let slot_end_dt = DateTime::from_timestamp(slot_start + interval_secs - 1, 0)
            .unwrap_or(DateTime::<Utc>::UNIX_EPOCH);
        assert_eq!(
            select_feed_poller(&peers, url, 30, slot_start_dt, None, None, None, None),
            select_feed_poller(&peers, url, 30, slot_end_dt, None, None, None, None),
        );
        assert_eq!(
            next_scheduled_poll_epoch_secs(url, 30, slot_start + 5, 0),
            slot_start + interval_secs
        );

        let backoff_30m: Vec<i64> = [0, 1, 2, 3, 4, 5, 6, 20]
            .into_iter()
            .map(|k| target_poll_interval_secs(30, k))
            .collect();
        assert_eq!(backoff_30m, vec![1_800, 3_600, 7_200, 14_400, 28_800, 57_600, 86_400, 86_400]);
        assert_eq!(target_poll_interval_secs(1_440, 1), 172_800);
        assert_eq!(target_poll_interval_secs(1_440, 2), 345_600);
        assert_eq!(target_poll_interval_secs(1_440, 5), 345_600);
        assert_eq!(target_poll_interval_secs(2_880, 2), 604_800);
    }
}
