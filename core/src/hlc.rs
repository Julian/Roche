use std::fmt;

use jiff::SignedDuration;

use crate::UtcDateTime;

pub const MAX_HLC_WALL_MS: i64 = 999_999_999_999_999;
pub const MAX_CLOCK_DRIFT_MS: i64 = 3_600_000;
const WALL_WIDTH: usize = 15;
const COUNTER_WIDTH: usize = 4;

/// Computes the maximum allowed wall-clock timestamp (`now_ms + MAX_CLOCK_DRIFT_MS`), clamped
/// to `[0, MAX_HLC_WALL_MS]`.
#[must_use]
pub const fn max_allowed_wall_ms(now_ms: i64) -> i64 {
    let clamped = if now_ms < 0 {
        0
    } else if now_ms > MAX_HLC_WALL_MS {
        MAX_HLC_WALL_MS
    } else {
        now_ms
    };
    let sum = clamped.saturating_add(MAX_CLOCK_DRIFT_MS);
    if sum > MAX_HLC_WALL_MS { MAX_HLC_WALL_MS } else { sum }
}

/// Zero-allocation HLC parser matching [`HlcTimestamp::parse`]'s exact validation rules.
///
/// Validates `<15-digit-utc-ms>-<4-lowercase-hex-counter>-<node_id>` (with `node_id` trimmed and
/// constrained to `1..=64` ASCII alphanumeric / `-` / `_` / `.` / `:` characters) and returns
/// `(wall_ms, counter, node_id)`.
#[must_use]
pub fn parse_parts(raw: &str) -> Option<(i64, u16, &str)> {
    let trimmed = raw.trim();
    if trimmed.len() < WALL_WIDTH + 1 + COUNTER_WIDTH + 2 {
        return None;
    }
    let bytes = trimmed.as_bytes();
    if bytes.get(WALL_WIDTH) != Some(&b'-')
        || bytes.get(WALL_WIDTH + 1 + COUNTER_WIDTH) != Some(&b'-')
    {
        return None;
    }
    let wall_str = trimmed.get(..WALL_WIDTH)?;
    if !wall_str.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let wall_ms = wall_str.parse::<i64>().ok()?;
    let counter_str = trimmed.get(WALL_WIDTH + 1..WALL_WIDTH + 1 + COUNTER_WIDTH)?;
    if !counter_str.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
        return None;
    }
    let counter = u16::from_str_radix(counter_str, 16).ok()?;
    let node_id = trimmed.get(WALL_WIDTH + 1 + COUNTER_WIDTH + 1..)?.trim();
    if node_id.is_empty() || node_id.len() > 64 || !node_id.chars().all(is_valid_hlc_node_char) {
        return None;
    }
    Some((wall_ms, counter, node_id))
}

/// Parses `raw` via [`parse_parts`] and returns its drift-clamped `(wall_ms, counter)`.
///
/// Future wall-clock values exceeding `max_allowed_wall` are clamped to `(max_allowed_wall, 0)`,
/// matching [`HlcClock::witness`] and [`HlcClock::witness_batch`].
#[must_use]
pub fn effective_clamped_wall_counter(raw: &str, max_allowed_wall: i64) -> Option<(i64, u16)> {
    let (wall_ms, counter, _) = parse_parts(raw)?;
    let max_wall = max_allowed_wall.clamp(0, MAX_HLC_WALL_MS);
    if wall_ms > max_wall { Some((max_wall, 0)) } else { Some((wall_ms, counter)) }
}

const fn advance_on_counter_overflow(wall_ms: i64) -> (i64, u16) {
    if wall_ms < MAX_HLC_WALL_MS { (wall_ms + 1, 0) } else { (MAX_HLC_WALL_MS, u16::MAX) }
}

const fn is_valid_hlc_node_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.' | ':')
}

/// Clamps an incoming peer wall-clock timestamp into `[1970-01-01T00:00:00Z, now + MAX_CLOCK_DRIFT_MS]`.
#[must_use]
pub fn clamp_incoming_timestamp(ts: UtcDateTime, now: UtcDateTime) -> UtcDateTime {
    let max_ts = now
        .checked_add(SignedDuration::from_millis(MAX_CLOCK_DRIFT_MS))
        .unwrap_or(UtcDateTime::MAX)
        .max(UtcDateTime::UNIX_EPOCH);
    ts.clamp(UtcDateTime::UNIX_EPOCH, max_ts)
}

#[must_use]
pub fn clamp_incoming_timestamp_opt(
    ts: Option<UtcDateTime>,
    now: UtcDateTime,
) -> Option<UtcDateTime> {
    ts.map(|t| clamp_incoming_timestamp(t, now))
}

/// Clamps historical domain dates into `[0001-01-01T00:00:00Z, now + MAX_CLOCK_DRIFT_MS]`.
///
/// Preserves historical diary/comparison dates while rejecting BCE dates (which SQLite `strftime`
/// rejects as `NULL`) and far-future timestamps.
#[must_use]
pub fn clamp_incoming_upper_timestamp(ts: UtcDateTime, now: UtcDateTime) -> UtcDateTime {
    let min_ts = UtcDateTime::YEAR_1;
    let max_ts = now
        .checked_add(SignedDuration::from_millis(MAX_CLOCK_DRIFT_MS))
        .unwrap_or(UtcDateTime::MAX)
        .max(min_ts);
    ts.clamp(min_ts, max_ts)
}

/// Hybrid Logical Clock timestamp formatted as `<15-digit-utc-ms>-<4-hex-counter>-<node_id>`.
///
/// The canonical string representation is strictly order-preserving under standard ASCII / UTF-8
/// byte comparison (`strcmp` and SQLite `BINARY` `TEXT` collation).
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct HlcTimestamp {
    pub wall_ms: i64,
    pub counter: u16,
    pub node_id: String,
}

impl HlcTimestamp {
    #[must_use]
    pub fn new(wall_ms: i64, counter: u16, node_id: impl Into<String>) -> Self {
        let clamped_ms = wall_ms.clamp(0, MAX_HLC_WALL_MS);
        let raw_node = node_id.into();
        let clean_node = sanitize_hlc_node_id(&raw_node);
        Self { wall_ms: clamped_ms, counter, node_id: clean_node }
    }

    #[must_use]
    pub fn from_datetime(dt: UtcDateTime, node_id: &str) -> Self {
        Self::new(dt.timestamp_millis(), 0, node_id)
    }

    #[must_use]
    pub fn parse(raw: &str) -> Option<Self> {
        let (wall_ms, counter, node_id) = parse_parts(raw)?;
        Some(Self { wall_ms, counter, node_id: node_id.to_owned() })
    }

    #[must_use]
    pub fn encode(&self) -> String {
        format!("{:015}-{:04x}-{}", self.wall_ms, self.counter, self.node_id)
    }

    /// Clamps this timestamp's wall clock to `[0, min(now_ms + MAX_CLOCK_DRIFT_MS, MAX_HLC_WALL_MS)]`,
    /// resetting `counter` to `0` when future drift is clamped.
    #[must_use]
    fn clamp_for_drift(&self, now_ms: i64) -> Self {
        let max_allowed = max_allowed_wall_ms(now_ms);
        let clamped_wall = self.wall_ms.clamp(0, MAX_HLC_WALL_MS);
        if clamped_wall > max_allowed {
            Self::new(max_allowed, 0, self.node_id.clone())
        } else {
            Self::new(clamped_wall, self.counter, self.node_id.clone())
        }
    }
}

impl fmt::Display for HlcTimestamp {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{:015}-{:04x}-{}", self.wall_ms, self.counter, self.node_id)
    }
}

#[must_use]
fn sanitize_hlc_node_id(raw: &str) -> String {
    let filtered: String =
        raw.trim().chars().filter(|&c| is_valid_hlc_node_char(c)).take(64).collect();
    if filtered.is_empty() { "peer".to_owned() } else { filtered }
}

/// Stateful Hybrid Logical Clock generator for a single peer/node.
#[derive(Debug, Clone)]
pub struct HlcClock {
    node_id: String,
    last: Option<HlcTimestamp>,
}

impl HlcClock {
    #[must_use]
    pub fn new(node_id: impl Into<String>, initial: Option<&str>) -> Self {
        let clean_node = sanitize_hlc_node_id(&node_id.into());
        let parsed = initial.and_then(HlcTimestamp::parse);
        Self { node_id: clean_node, last: parsed }
    }

    #[must_use]
    pub const fn current(&self) -> Option<&HlcTimestamp> {
        self.last.as_ref()
    }

    /// Advances the clock for a local write at `now_ms`.
    pub fn tick(&mut self, now_ms: i64) -> HlcTimestamp {
        let phys = now_ms.clamp(0, MAX_HLC_WALL_MS);
        let next = match &self.last {
            None => HlcTimestamp::new(phys, 0, self.node_id.clone()),
            Some(prev) if phys > prev.wall_ms => HlcTimestamp::new(phys, 0, self.node_id.clone()),
            Some(prev) => {
                if let Some(c) = prev.counter.checked_add(1) {
                    HlcTimestamp::new(prev.wall_ms, c, self.node_id.clone())
                } else {
                    let (w, c) = advance_on_counter_overflow(prev.wall_ms);
                    HlcTimestamp::new(w, c, self.node_id.clone())
                }
            }
        };
        self.last = Some(next.clone());
        next
    }

    /// Witnesses a remote HLC timestamp and advances the local clock causally beyond both
    /// `self.last` and `remote` at wall-clock `now_ms`, enforcing `MAX_CLOCK_DRIFT_MS`.
    pub fn witness(&mut self, remote: &HlcTimestamp, now_ms: i64) -> HlcTimestamp {
        let phys = now_ms.clamp(0, MAX_HLC_WALL_MS);
        let max_allowed_wall = max_allowed_wall_ms(now_ms);
        let (rem_ms, rem_counter) = if remote.wall_ms > max_allowed_wall {
            (max_allowed_wall, 0)
        } else {
            (remote.wall_ms.clamp(0, MAX_HLC_WALL_MS), remote.counter)
        };
        let next = match &self.last {
            None => {
                if phys > rem_ms {
                    HlcTimestamp::new(phys, 0, self.node_id.clone())
                } else if let Some(c) = rem_counter.checked_add(1) {
                    HlcTimestamp::new(rem_ms, c, self.node_id.clone())
                } else {
                    let (w, c) = advance_on_counter_overflow(rem_ms);
                    let (cw, cc) =
                        if w > max_allowed_wall { (max_allowed_wall, u16::MAX) } else { (w, c) };
                    HlcTimestamp::new(cw, cc, self.node_id.clone())
                }
            }
            Some(prev) => {
                let prev_wall = prev.wall_ms.min(max_allowed_wall);
                let prev_counter = if prev.wall_ms > max_allowed_wall { 0 } else { prev.counter };
                let max_wall = phys.max(prev_wall).max(rem_ms);
                let next_counter = if max_wall == prev_wall && max_wall == rem_ms {
                    prev_counter.max(rem_counter).checked_add(1)
                } else if max_wall == prev_wall {
                    prev_counter.checked_add(1)
                } else if max_wall == rem_ms {
                    rem_counter.checked_add(1)
                } else {
                    Some(0)
                };
                if let Some(c) = next_counter {
                    HlcTimestamp::new(max_wall, c, self.node_id.clone())
                } else {
                    let (w, c) = advance_on_counter_overflow(max_wall);
                    let (cw, cc) =
                        if w > max_allowed_wall { (max_allowed_wall, u16::MAX) } else { (w, c) };
                    HlcTimestamp::new(cw, cc, self.node_id.clone())
                }
            }
        };
        self.last = Some(next.clone());
        next
    }

    pub fn witness_str(&mut self, remote_raw: &str, now_ms: i64) -> HlcTimestamp {
        if let Some(rem) = HlcTimestamp::parse(remote_raw) {
            self.witness(&rem, now_ms)
        } else {
            self.tick(now_ms)
        }
    }

    /// Witnesses a batch of raw remote HLC strings in a single causal step by selecting the
    /// maximum drift-clamped valid `(wall_ms, counter)` and witnessing it once (avoiding
    /// logical counter runaway across large multi-record sync pages).
    pub fn witness_batch<'a>(
        &mut self,
        remotes: impl IntoIterator<Item = &'a str>,
        now_ms: i64,
    ) -> HlcTimestamp {
        let max_allowed_wall = max_allowed_wall_ms(now_ms);
        let mut max_clamped: Option<(i64, u16)> = None;
        for raw in remotes {
            if let Some(candidate) = effective_clamped_wall_counter(raw, max_allowed_wall)
                && max_clamped.is_none_or(|cur| candidate > cur)
            {
                max_clamped = Some(candidate);
            }
        }
        if let Some((max_ms, max_counter)) = max_clamped {
            self.witness(&HlcTimestamp::new(max_ms, max_counter, String::new()), now_ms)
        } else {
            self.tick(now_ms)
        }
    }
}

/// Compares two HLC strings with valid HLC timestamps strictly dominating invalid/empty strings
/// and falling back to lexicographical ordering when neither parses as a valid HLC.
#[must_use]
pub fn compare_hlc(a: &str, b: &str) -> std::cmp::Ordering {
    match (parse_parts(a), parse_parts(b)) {
        (Some(pa), Some(pb)) => pa.cmp(&pb),
        (Some(_), None) => std::cmp::Ordering::Greater,
        (None, Some(_)) => std::cmp::Ordering::Less,
        (None, None) => a.cmp(b),
    }
}

/// Returns the greater of two HLC strings under [`compare_hlc`], favoring `a` on ties.
#[must_use]
pub fn max_hlc<'a>(a: &'a str, b: &'a str) -> &'a str {
    if compare_hlc(a, b).is_ge() { a } else { b }
}

/// Normalizes an incoming HLC string or synthesizes a deterministic fallback from `fallback_ms`
/// (falling back to `now_ms`) and `peer_id`, clamping future wall-clock drift to
/// `now_ms + MAX_CLOCK_DRIFT_MS`.
#[must_use]
pub fn resolve_or_synthesize_hlc_ms(
    raw_hlc: &str,
    fallback_ms: Option<i64>,
    now_ms: i64,
    peer_id: &str,
) -> String {
    let ts = HlcTimestamp::parse(raw_hlc)
        .unwrap_or_else(|| HlcTimestamp::new(fallback_ms.unwrap_or(now_ms), 0, peer_id));
    ts.clamp_for_drift(now_ms).encode()
}

/// Normalizes an incoming HLC string or synthesizes a deterministic fallback from `fallback_ts`
/// and `peer_id` when a client omits `hlc`, clamping future wall-clock drift to
/// `now + MAX_CLOCK_DRIFT_MS`.
#[must_use]
pub fn resolve_or_synthesize_hlc(
    raw_hlc: &str,
    fallback_ts: Option<UtcDateTime>,
    now: UtcDateTime,
    peer_id: &str,
) -> String {
    resolve_or_synthesize_hlc_ms(
        raw_hlc,
        fallback_ts.map(UtcDateTime::timestamp_millis),
        now.timestamp_millis(),
        peer_id,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_compare_max_clamp_and_synthesize_hlc() {
        let older = "001750000000000-0000-peer-a";
        let newer = "001750000000000-0001-peer-a";
        assert_eq!(compare_hlc(older, newer), std::cmp::Ordering::Less);
        assert_eq!(compare_hlc(newer, older), std::cmp::Ordering::Greater);
        assert_eq!(compare_hlc(older, older), std::cmp::Ordering::Equal);
        assert_eq!(compare_hlc(older, ""), std::cmp::Ordering::Greater);
        assert_eq!(compare_hlc("", older), std::cmp::Ordering::Less);
        assert_eq!(compare_hlc(older, "not-an-hlc"), std::cmp::Ordering::Greater);
        assert_eq!(max_hlc(older, newer), newer);
        assert_eq!(max_hlc(newer, older), newer);

        let now_ms = 1_750_000_000_000_i64;
        let max_allowed = max_allowed_wall_ms(now_ms);
        assert_eq!(max_allowed, now_ms + MAX_CLOCK_DRIFT_MS);
        assert_eq!(max_allowed_wall_ms(MAX_HLC_WALL_MS), MAX_HLC_WALL_MS);
        assert_eq!(max_allowed_wall_ms(-100), MAX_CLOCK_DRIFT_MS);

        assert_eq!(
            parse_parts("  001750000000000-001a-peer_1:ok  "),
            Some((1_750_000_000_000, 0x1a, "peer_1:ok"))
        );
        assert_eq!(parse_parts("001750000000000-001A-peer"), None);
        assert_eq!(parse_parts("001750000000000-0000-"), None);
        assert_eq!(parse_parts(&format!("001750000000000-0000-{}", "a".repeat(65))), None);
        assert_eq!(
            effective_clamped_wall_counter("001750000000000-000a-peer", max_allowed),
            Some((1_750_000_000_000, 10))
        );
        assert_eq!(
            effective_clamped_wall_counter(
                &HlcTimestamp::new(max_allowed + 120_000, 99, "skew").encode(),
                max_allowed
            ),
            Some((max_allowed, 0))
        );
        assert_eq!(effective_clamped_wall_counter("invalid", max_allowed), None);

        let far_future = HlcTimestamp::new(now_ms + MAX_CLOCK_DRIFT_MS + 90_000, 42, "srv");
        let clamped = far_future.clamp_for_drift(now_ms);
        assert_eq!(clamped.wall_ms, max_allowed);
        assert_eq!(clamped.counter, 0);
        assert_eq!(clamped.node_id, "srv");

        assert_eq!(
            resolve_or_synthesize_hlc_ms("", Some(now_ms - 10_000), now_ms, "peer a!"),
            "001749999990000-0000-peera"
        );
        assert_eq!(
            resolve_or_synthesize_hlc_ms(&far_future.encode(), None, now_ms, "ignored"),
            format!("{max_allowed:015}-0000-srv")
        );
    }

    #[test]
    fn test_witness_batch_selects_max_clamped_without_counter_runaway() {
        let now_ms = 1_750_000_000_000_i64;
        let ahead_ms = now_ms + 5_000;
        let max_allowed = max_allowed_wall_ms(now_ms);

        // 5,000 older historical HLCs following an ahead-of-now server_hlc must advance
        // the logical counter by at most 1 (never overflowing u16::MAX).
        let mut batch = Vec::with_capacity(5_005);
        batch.push(HlcTimestamp::new(ahead_ms, 5, "srv").encode());
        batch.push(HlcTimestamp::new(ahead_ms, 0, "peer-a").encode());
        for i in 0..5_000_i64 {
            batch.push(HlcTimestamp::new(ahead_ms - 1_000 - i, 99, "hist").encode());
        }
        let mut clock =
            HlcClock::new("android1", Some(&HlcTimestamp::new(now_ms, 0, "a").encode()));
        let witnessed = clock.witness_batch(batch.iter().map(String::as_str), now_ms);
        assert_eq!(witnessed.wall_ms, ahead_ms);
        assert_eq!(witnessed.counter, 6);

        // Far-future drifted HLC clamps to (max_allowed, 0), so an in-bounds HLC at
        // (max_allowed, 7) strictly dominates it.
        let drifted = HlcTimestamp::new(max_allowed + 60_000, 99, "skew").encode();
        let in_bounds = HlcTimestamp::new(max_allowed, 7, "ok").encode();
        let mut drift_clock = HlcClock::new("android1", None);
        let drift_res = drift_clock.witness_batch([drifted.as_str(), in_bounds.as_str()], now_ms);
        assert_eq!(drift_res.wall_ms, max_allowed);
        assert_eq!(drift_res.counter, 8);
    }

    #[test]
    fn test_clamp_incoming_timestamp_overflow_safe_extremes() {
        let sample =
            UtcDateTime::from_unix_millis(1_780_315_200_000).unwrap_or(UtcDateTime::UNIX_EPOCH);
        assert_eq!(clamp_incoming_timestamp(sample, UtcDateTime::MAX), sample);
        assert_eq!(clamp_incoming_upper_timestamp(sample, UtcDateTime::MAX), sample);
        assert_eq!(clamp_incoming_timestamp(sample, UtcDateTime::MIN), UtcDateTime::UNIX_EPOCH);
    }
}
