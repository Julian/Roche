use std::collections::{HashMap, HashSet};

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::discography::{canonical_release_type, classify_and_clean_release_title};

/// Maximum idle gap between consecutive track plays within one album listening session (12 hours).
pub const DEFAULT_ALBUM_SESSION_MAX_GAP_MS: i64 = 12 * 60 * 60 * 1_000;
/// Maximum total duration of a single album listening session (24 hours).
pub const DEFAULT_ALBUM_SESSION_MAX_SPAN_MS: i64 = 24 * 60 * 60 * 1_000;
/// Idle gap after an already-completed listen (`>= required_distinct` tracks) that starts a fresh
/// session so separate morning/evening listens are not merged together (3 hours).
pub const DEFAULT_ALBUM_SESSION_REPEAT_SPLIT_GAP_MS: i64 = 3 * 60 * 60 * 1_000;
/// Maximum timestamp delta within which an imputed album completion deduplicates against a direct
/// album `consumption_log` completion (24 hours).
pub const DEFAULT_DIRECT_DEDUP_WINDOW_MS: i64 = 24 * 60 * 60 * 1_000;
/// Conservative effective track-count floor for an unenriched standard album.
///
/// Strictly more than half of 6 is 4 distinct tracks, preventing 1–3 playlist singles from
/// falsely counting as an album completion when `metadata.tracks` has not yet been enriched.
pub const DEFAULT_UNKNOWN_ALBUM_MIN_TRACKS: usize = 6;
/// Conservative effective track-count floor for an unenriched EP (strictly more than half = 3).
pub const DEFAULT_UNKNOWN_EP_MIN_TRACKS: usize = 4;
/// Effective track-count floor for an unenriched single (strictly more than half = 1).
pub const DEFAULT_UNKNOWN_SINGLE_MIN_TRACKS: usize = 1;
/// Maximum number of tracks read from `metadata.tracks` (matches enrichment cap).
const MAX_ALBUM_METADATA_TRACKS: usize = 120;

/// Configuration controlling how track-level plays are clustered into imputed album completions.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AlbumCompletionConfig {
    pub session_max_gap_ms: i64,
    pub session_max_span_ms: i64,
    pub session_repeat_split_gap_ms: i64,
    pub direct_dedup_window_ms: i64,
    pub unknown_album_min_tracks: usize,
    pub unknown_ep_min_tracks: usize,
    pub unknown_single_min_tracks: usize,
}

impl Default for AlbumCompletionConfig {
    fn default() -> Self {
        Self {
            session_max_gap_ms: DEFAULT_ALBUM_SESSION_MAX_GAP_MS,
            session_max_span_ms: DEFAULT_ALBUM_SESSION_MAX_SPAN_MS,
            session_repeat_split_gap_ms: DEFAULT_ALBUM_SESSION_REPEAT_SPLIT_GAP_MS,
            direct_dedup_window_ms: DEFAULT_DIRECT_DEDUP_WINDOW_MS,
            unknown_album_min_tracks: DEFAULT_UNKNOWN_ALBUM_MIN_TRACKS,
            unknown_ep_min_tracks: DEFAULT_UNKNOWN_EP_MIN_TRACKS,
            unknown_single_min_tracks: DEFAULT_UNKNOWN_SINGLE_MIN_TRACKS,
        }
    }
}

/// Known tracklist sizing metadata for an album used to compute its completion threshold.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct AlbumTracklistSpec {
    /// Authoritative track count from enriched album metadata (e.g. `metadata.tracks.len()`), if
    /// known.
    pub metadata_track_count: Option<usize>,
    /// Number of live child `song` entries currently linked to this album via `collection_entries`.
    pub linked_child_song_count: usize,
    /// Canonical release type (`album`, `ep`, `single`, `live`, `compilation`), if known.
    pub release_type: Option<String>,
}

fn parse_positive_track_count(obj: &Map<String, Value>, key: &str) -> Option<usize> {
    let raw = obj.get(key).and_then(Value::as_u64)?;
    let clamped = u32::try_from(raw).ok()?;
    let count = usize::try_from(clamped).ok()?;
    (count > 0).then_some(count)
}

fn count_valid_metadata_tracks(obj: &Map<String, Value>) -> Option<usize> {
    let arr = obj.get("tracks").and_then(Value::as_array)?;
    let count = arr
        .iter()
        .take(MAX_ALBUM_METADATA_TRACKS)
        .filter(|item| {
            item.get("title")
                .and_then(Value::as_str)
                .map(str::trim)
                .is_some_and(|title| !title.is_empty())
        })
        .count();
    (count > 0).then_some(count)
}

impl AlbumTracklistSpec {
    /// Extracts track count and release type from an album's `title`, `metadata_json`, and live
    /// linked child song count.
    #[must_use]
    pub fn from_entry_metadata(
        title: &str,
        metadata_json: &str,
        linked_child_song_count: usize,
    ) -> Self {
        let parsed_obj =
            serde_json::from_str::<Value>(metadata_json).ok().and_then(|v| v.as_object().cloned());

        let metadata_track_count = parsed_obj.as_ref().and_then(|obj| {
            count_valid_metadata_tracks(obj)
                .or_else(|| parse_positive_track_count(obj, "track_count"))
                .or_else(|| parse_positive_track_count(obj, "total_tracks"))
        });

        let explicit_release_type = parsed_obj
            .as_ref()
            .and_then(|obj| obj.get("release_type"))
            .and_then(Value::as_str)
            .and_then(canonical_release_type);
        let release_type = explicit_release_type.map_or_else(
            || classify_and_clean_release_title(title).release_type,
            ToOwned::to_owned,
        );

        Self { metadata_track_count, linked_child_song_count, release_type: Some(release_type) }
    }

    /// Returns the effective total track count for this album.
    ///
    /// When enriched metadata supplies an authoritative track count, that value is trusted directly
    /// so merged deluxe/remaster bonus tracks linked via `collection_entries` do not inflate the
    /// threshold above the standard album length.
    #[must_use]
    pub fn effective_total_tracks(&self, cfg: &AlbumCompletionConfig) -> usize {
        if let Some(meta_count) = self.metadata_track_count.filter(|&n| n > 0) {
            return meta_count;
        }
        let min_tracks = match self.release_type.as_deref().and_then(canonical_release_type) {
            Some("single") => cfg.unknown_single_min_tracks.max(1),
            Some("ep") => cfg.unknown_ep_min_tracks.max(1),
            _ => cfg.unknown_album_min_tracks.max(1),
        };
        self.linked_child_song_count.max(min_tracks)
    }

    /// Returns the strictly-more-than-half distinct track threshold required for one imputed album
    /// completion (`floor(total / 2) + 1`).
    #[must_use]
    pub fn required_distinct_tracks(&self, cfg: &AlbumCompletionConfig) -> usize {
        let total = self.effective_total_tracks(cfg).max(1);
        (total / 2) + 1
    }
}

/// One timestamped child-song play associated with an album.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct AlbumTrackPlay {
    pub track_id: String,
    pub ts_ms: i64,
}

/// One inferred or direct album completion event.
///
/// Structured for reuse beyond ranking familiarity (e.g. future diary imputation or album-level
/// listen statistics).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct InferredAlbumCompletion {
    /// Completion timestamp in Unix epoch milliseconds.
    pub ts_ms: i64,
    /// Distinct child tracks played in this completion pass (or `total_tracks` for a direct log).
    pub distinct_tracks: u32,
    /// Effective total track count evaluated for this album.
    pub total_tracks: u32,
    /// `true` when backed by an explicit `'consumed'` row on the album entry itself; `false` when
    /// imputed from child track plays.
    pub is_direct_log: bool,
}

/// Aggregated direct + imputed completion summary for a single album.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct AlbumConsumptionSummary {
    pub completions: Vec<InferredAlbumCompletion>,
    pub completion_count: u32,
    pub last_completion_ms: Option<i64>,
}

fn saturating_u32(value: usize) -> u32 {
    u32::try_from(value).unwrap_or(u32::MAX)
}

fn ts_delta_u128(earlier: i64, later: i64) -> u128 {
    i128::from(later).saturating_sub(i128::from(earlier)).max(0).unsigned_abs()
}

/// Splits a gap-bounded chronological run so every resulting sub-run has span `<= max_span`.
///
/// When a run exceeds `max_span`, splits at the largest inter-play gap (breaking ties by earliest
/// gap) rather than hard-cutting at a fixed offset from the first play, preventing an earlier
/// stray track play from slicing a subsequent continuous full-album listen in half.
fn split_run_by_max_span<'a>(
    run: &'a [(&'a str, i64)],
    max_span_u128: u128,
    out: &mut Vec<&'a [(&'a str, i64)]>,
) {
    if run.is_empty() {
        return;
    }
    let mut stack: Vec<&'a [(&'a str, i64)]> = vec![run];
    while let Some(slice) = stack.pop() {
        if slice.len() <= 1 || ts_delta_u128(slice[0].1, slice[slice.len() - 1].1) <= max_span_u128
        {
            out.push(slice);
            continue;
        }
        let mid = slice.len() / 2;
        let mut best_split = 1usize;
        let mut best_gap = ts_delta_u128(slice[0].1, slice[1].1);
        for idx in 2..slice.len() {
            let gap = ts_delta_u128(slice[idx - 1].1, slice[idx].1);
            if gap > best_gap || (gap == best_gap && idx.abs_diff(mid) < best_split.abs_diff(mid)) {
                best_gap = gap;
                best_split = idx;
            }
        }
        // Push right half first so stack pops left-to-right chronologically.
        stack.push(&slice[best_split..]);
        stack.push(&slice[..best_split]);
    }
}

/// Splits a span-bounded run at idle gaps `> repeat_split_gap` whenever the prefix already
/// achieved at least `required_distinct` unique tracks, separating distinct morning/evening
/// listens while leaving interrupted single listens intact.
fn split_completed_idle_gaps<'a>(
    run: &'a [(&'a str, i64)],
    required_distinct: usize,
    repeat_split_gap_u128: u128,
    out: &mut Vec<&'a [(&'a str, i64)]>,
) {
    if run.is_empty() {
        return;
    }
    let mut start = 0usize;
    let mut seen: HashSet<&'a str> = HashSet::new();
    seen.insert(run[0].0);

    for idx in 1..run.len() {
        let gap = ts_delta_u128(run[idx - 1].1, run[idx].1);
        if gap > repeat_split_gap_u128 && seen.len() >= required_distinct {
            out.push(&run[start..idx]);
            start = idx;
            seen.clear();
        }
        seen.insert(run[idx].0);
    }
    out.push(&run[start..]);
}

fn flush_session(
    session_plays: &[(&str, i64)],
    required_distinct: usize,
    total_tracks: usize,
    out: &mut Vec<InferredAlbumCompletion>,
) {
    if session_plays.len() < required_distinct {
        return;
    }

    let mut occ_by_track: HashMap<&str, Vec<i64>> = HashMap::new();
    for &(track_id, ts_ms) in session_plays {
        occ_by_track.entry(track_id).or_default().push(ts_ms);
    }
    if occ_by_track.len() < required_distinct {
        return;
    }

    // Collect `(ts_ms, track_id)` per repeat pass until fewer than `required_distinct` tracks
    // participate.
    let mut passes: Vec<Vec<(i64, &str)>> = Vec::new();
    let mut pass_idx = 0usize;
    loop {
        let mut pass_items: Vec<(i64, &str)> = Vec::new();
        for (&track_id, occ) in &occ_by_track {
            if let Some(&ts) = occ.get(pass_idx) {
                pass_items.push((ts, track_id));
            }
        }
        if pass_items.len() < required_distinct {
            break;
        }
        pass_items.sort_unstable_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.cmp(b.1)));
        passes.push(pass_items);
        pass_idx += 1;
    }

    let mut spillover: Vec<(i64, &str)> = Vec::new();
    for idx in 0..passes.len() {
        let mut pass_items = std::mem::take(&mut passes[idx]);
        if !spillover.is_empty() {
            let existing: HashSet<&str> = pass_items.iter().map(|&(_, id)| id).collect();
            for item in std::mem::take(&mut spillover) {
                if !existing.contains(item.1) {
                    pass_items.push(item);
                }
            }
            pass_items.sort_unstable_by(|a, b| a.0.cmp(&b.0).then_with(|| a.1.cmp(b.1)));
        }

        let next_start = passes.get(idx + 1).map(|next| next[0].0);
        let (ts_ms, distinct_tracks) = next_start.map_or_else(
            || (pass_items[pass_items.len() - 1].0, pass_items.len()),
            |next_min| {
                // For non-final passes, avoid letting tracks skipped on Pass 1 and first played
                // during Pass 2 drag Pass 1's timestamp forward past Pass 2's start. Any tracks
                // played strictly after the cutoff carry forward into the next pass.
                let count_before_next = pass_items.partition_point(|&(ts, _)| ts <= next_min);
                let cutoff_count = count_before_next.max(required_distinct);
                if cutoff_count < pass_items.len() {
                    spillover.extend_from_slice(&pass_items[cutoff_count..]);
                }
                (pass_items[cutoff_count - 1].0, cutoff_count)
            },
        );
        out.push(InferredAlbumCompletion {
            ts_ms,
            distinct_tracks: saturating_u32(distinct_tracks),
            total_tracks: saturating_u32(total_tracks),
            is_direct_log: false,
        });
    }
}

fn collect_imputed_completions(
    track_plays: &[AlbumTrackPlay],
    required_distinct: usize,
    total_tracks: usize,
    cfg: &AlbumCompletionConfig,
) -> Vec<InferredAlbumCompletion> {
    if track_plays.is_empty() {
        return Vec::new();
    }

    let mut sorted_plays: Vec<(&str, i64)> = track_plays
        .iter()
        .filter(|p| !p.track_id.is_empty())
        .map(|p| (p.track_id.as_str(), p.ts_ms))
        .collect();
    if sorted_plays.is_empty() {
        return Vec::new();
    }
    sorted_plays.sort_by(|a, b| a.1.cmp(&b.1).then_with(|| a.0.cmp(b.0)));
    sorted_plays.dedup();

    let max_gap_u128 = u128::try_from(cfg.session_max_gap_ms.max(0)).unwrap_or(0);
    let max_span_u128 = u128::try_from(cfg.session_max_span_ms.max(0)).unwrap_or(0);
    let repeat_split_u128 =
        u128::try_from(cfg.session_repeat_split_gap_ms.max(0)).unwrap_or(0).min(max_gap_u128);

    let mut gap_runs: Vec<&[(&str, i64)]> = Vec::new();
    let mut run_start = 0usize;
    for idx in 1..sorted_plays.len() {
        if ts_delta_u128(sorted_plays[idx - 1].1, sorted_plays[idx].1) > max_gap_u128 {
            gap_runs.push(&sorted_plays[run_start..idx]);
            run_start = idx;
        }
    }
    gap_runs.push(&sorted_plays[run_start..]);

    let mut span_runs: Vec<&[(&str, i64)]> = Vec::with_capacity(gap_runs.len());
    for run in gap_runs {
        split_run_by_max_span(run, max_span_u128, &mut span_runs);
    }

    let mut sessions: Vec<&[(&str, i64)]> = Vec::with_capacity(span_runs.len());
    for run in span_runs {
        split_completed_idle_gaps(run, required_distinct, repeat_split_u128, &mut sessions);
    }

    let mut imputed: Vec<InferredAlbumCompletion> = Vec::new();
    for session in sessions {
        flush_session(session, required_distinct, total_tracks, &mut imputed);
    }
    imputed.sort_by_key(|c| c.ts_ms);
    imputed
}

/// Infers direct and imputed album completion events from child-song plays.
///
/// Clusters chronologically ordered child-song plays into listening sessions, counts multi-pass
/// completions where strictly more than half of the album's effective tracklist is played, and
/// merges/deduplicates with direct album `consumption_log` completions using optimal 1-to-1
/// interval matching.
#[must_use]
pub fn infer_album_completions(
    spec: &AlbumTracklistSpec,
    track_plays: &[AlbumTrackPlay],
    direct_completion_ts_ms: &[i64],
    cfg: &AlbumCompletionConfig,
) -> AlbumConsumptionSummary {
    let total_tracks = spec.effective_total_tracks(cfg).max(1);
    let required_distinct = spec.required_distinct_tracks(cfg);

    let imputed = collect_imputed_completions(track_plays, required_distinct, total_tracks, cfg);

    let mut sorted_direct: Vec<i64> = direct_completion_ts_ms.to_vec();
    sorted_direct.sort_unstable();

    let dedup_window = i128::from(cfg.direct_dedup_window_ms.max(0));
    let mut completions: Vec<InferredAlbumCompletion> =
        Vec::with_capacity(sorted_direct.len() + imputed.len());

    for &direct_ts in &sorted_direct {
        completions.push(InferredAlbumCompletion {
            ts_ms: direct_ts,
            distinct_tracks: saturating_u32(total_tracks),
            total_tracks: saturating_u32(total_tracks),
            is_direct_log: true,
        });
    }

    // Optimal O(I + D) two-pointer 1-to-1 matching for uniform-width intervals `[ts - W, ts + W]`:
    // matching each sorted imputed completion to the earliest unmatched direct log in its window
    // achieves maximum cardinality matching.
    let mut d_idx = 0usize;
    for imp in imputed {
        let imp_ts = i128::from(imp.ts_ms);
        let lo = imp_ts - dedup_window;
        let hi = imp_ts + dedup_window;
        while d_idx < sorted_direct.len() && i128::from(sorted_direct[d_idx]) < lo {
            d_idx += 1;
        }
        if d_idx < sorted_direct.len() && i128::from(sorted_direct[d_idx]) <= hi {
            d_idx += 1;
        } else {
            completions.push(imp);
        }
    }

    completions
        .sort_by(|a, b| a.ts_ms.cmp(&b.ts_ms).then_with(|| b.is_direct_log.cmp(&a.is_direct_log)));

    let completion_count = saturating_u32(completions.len());
    let last_completion_ms = completions.last().map(|c| c.ts_ms);
    AlbumConsumptionSummary { completions, completion_count, last_completion_ms }
}

#[cfg(test)]
mod tests {
    use super::*;

    const HOUR_MS: i64 = 60 * 60 * 1_000;
    const MIN_MS: i64 = 60 * 1_000;
    const DAY_MS: i64 = 24 * HOUR_MS;
    const T0: i64 = 1_700_000_000_000;

    fn play(track: &str, ts_ms: i64) -> AlbumTrackPlay {
        AlbumTrackPlay { track_id: track.to_owned(), ts_ms }
    }

    #[test]
    fn enriched_album_requires_strictly_more_than_half_distinct_tracks() {
        let spec = AlbumTracklistSpec {
            metadata_track_count: Some(10),
            linked_child_song_count: 10,
            release_type: Some("album".to_owned()),
        };
        let cfg = AlbumCompletionConfig::default();
        assert_eq!(spec.required_distinct_tracks(&cfg), 6);

        // Exactly 5/10 tracks is NOT strictly more than half -> 0 completions.
        let five_tracks: Vec<AlbumTrackPlay> =
            (1..=5).map(|i| play(&format!("t{i}"), T0 + i * 4 * MIN_MS)).collect();
        let res5 = infer_album_completions(&spec, &five_tracks, &[], &cfg);
        assert_eq!(res5.completion_count, 0);
        assert_eq!(res5.last_completion_ms, None);

        // 6/10 distinct tracks within 30 minutes -> 1 completion.
        let six_tracks: Vec<AlbumTrackPlay> =
            (1..=6).map(|i| play(&format!("t{i}"), T0 + i * 4 * MIN_MS)).collect();
        let res6 = infer_album_completions(&spec, &six_tracks, &[], &cfg);
        assert_eq!(res6.completion_count, 1);
        assert_eq!(res6.last_completion_ms, Some(T0 + 6 * 4 * MIN_MS));
        assert_eq!(res6.completions[0].distinct_tracks, 6);
        assert_eq!(res6.completions[0].total_tracks, 10);
        assert!(!res6.completions[0].is_direct_log);
    }

    #[test]
    fn repeating_single_hit_track_never_triggers_album_completion() {
        let spec = AlbumTracklistSpec::from_entry_metadata("OK Computer", "{}", 1);
        let cfg = AlbumCompletionConfig::default();
        // Unenriched album with 1 linked song uses min_tracks=6 -> requires 4 distinct tracks.
        assert_eq!(spec.required_distinct_tracks(&cfg), 4);

        let plays: Vec<AlbumTrackPlay> =
            (0..25).map(|i| play("hit-song", T0 + i * 4 * MIN_MS)).collect();
        let res = infer_album_completions(&spec, &plays, &[], &cfg);
        assert_eq!(res.completion_count, 0);
        assert_eq!(res.last_completion_ms, None);
    }

    #[test]
    fn unenriched_ep_and_single_respect_release_type_floors() {
        let cfg = AlbumCompletionConfig::default();

        let single = AlbumTracklistSpec::from_entry_metadata("Brother - Single", "{}", 1);
        assert_eq!(single.required_distinct_tracks(&cfg), 1);
        let single_res = infer_album_completions(&single, &[play("s1", T0)], &[], &cfg);
        assert_eq!(single_res.completion_count, 1);

        let ep = AlbumTracklistSpec::from_entry_metadata("Into the Flame - EP", "{}", 2);
        assert_eq!(ep.required_distinct_tracks(&cfg), 3);
        let ep_two =
            infer_album_completions(&ep, &[play("e1", T0), play("e2", T0 + MIN_MS)], &[], &cfg);
        assert_eq!(ep_two.completion_count, 0);
        let ep_three = infer_album_completions(
            &ep,
            &[play("e1", T0), play("e2", T0 + MIN_MS), play("e3", T0 + 2 * MIN_MS)],
            &[],
            &cfg,
        );
        assert_eq!(ep_three.completion_count, 1);
    }

    #[test]
    fn back_to_back_album_listens_count_as_multiple_completions() {
        let spec = AlbumTracklistSpec {
            metadata_track_count: Some(8),
            linked_child_song_count: 8,
            release_type: Some("album".to_owned()),
        };
        let cfg = AlbumCompletionConfig::default();

        let mut plays = Vec::new();
        // First full listen: T0 + 4m .. T0 + 32m
        for i in 1..=8 {
            plays.push(play(&format!("t{i}"), T0 + i * 4 * MIN_MS));
        }
        // Second full listen right after: T0 + 40m .. T0 + 68m
        for i in 1..=8 {
            plays.push(play(&format!("t{i}"), T0 + (36 + i * 4) * MIN_MS));
        }

        let res = infer_album_completions(&spec, &plays, &[], &cfg);
        assert_eq!(res.completion_count, 2);
        assert_eq!(res.completions[0].ts_ms, T0 + 32 * MIN_MS);
        assert_eq!(res.completions[1].ts_ms, T0 + 68 * MIN_MS);
        assert_eq!(res.last_completion_ms, Some(T0 + 68 * MIN_MS));
    }

    #[test]
    fn multi_pass_with_newly_added_tracks_preserves_monotonic_timestamps_and_counts_both_sessions()
    {
        let cfg = AlbumCompletionConfig::default();

        // Case A: Pass 1 plays t1..t4 (10:00..10:12); immediate Pass 2 (10:30..10:50) plays t1..t6
        // on a 6-track album (required=4). Pass 1 must keep 10:12, not be dragged to 10:50.
        let six_track = AlbumTracklistSpec {
            metadata_track_count: Some(6),
            linked_child_song_count: 6,
            release_type: Some("album".to_owned()),
        };
        let mut plays_a = Vec::new();
        for i in 1..=4 {
            plays_a.push(play(&format!("t{i}"), T0 + (i - 1) * 4 * MIN_MS));
        }
        for i in 1..=6 {
            plays_a.push(play(&format!("t{i}"), T0 + 30 * MIN_MS + (i - 1) * 4 * MIN_MS));
        }
        let res_a = infer_album_completions(&six_track, &plays_a, &[], &cfg);
        assert_eq!(res_a.completion_count, 2);
        assert_eq!(res_a.completions[0].ts_ms, T0 + 12 * MIN_MS);
        assert_eq!(res_a.completions[0].distinct_tracks, 4);
        assert_eq!(res_a.completions[1].ts_ms, T0 + 50 * MIN_MS);
        assert!(res_a.completions[0].ts_ms <= res_a.completions[1].ts_ms);

        // Case B: Morning listen (08:00) plays t1..t6; evening listen (18:00, 10h gap) plays
        // t1..t4, t7, t8 on a 10-track album (required=6). Both listens must count.
        let ten_track = AlbumTracklistSpec {
            metadata_track_count: Some(10),
            linked_child_song_count: 10,
            release_type: Some("album".to_owned()),
        };
        let mut plays_b = Vec::new();
        for i in 1..=6 {
            plays_b.push(play(&format!("t{i}"), T0 + i * 4 * MIN_MS));
        }
        for (offset, track) in [1, 2, 3, 4, 7, 8].into_iter().enumerate() {
            let off_i64 = i64::try_from(offset).unwrap_or(0);
            plays_b.push(play(&format!("t{track}"), T0 + 10 * HOUR_MS + off_i64 * 4 * MIN_MS));
        }
        let res_b = infer_album_completions(&ten_track, &plays_b, &[], &cfg);
        assert_eq!(res_b.completion_count, 2);
        assert_eq!(res_b.completions[0].ts_ms, T0 + 24 * MIN_MS);
        assert_eq!(res_b.completions[1].ts_ms, T0 + 10 * HOUR_MS + 20 * MIN_MS);
    }

    #[test]
    fn earlier_stray_plays_do_not_slice_continuous_album_listen_at_24h_boundary() {
        let spec = AlbumTracklistSpec {
            metadata_track_count: Some(10),
            linked_child_song_count: 10,
            release_type: Some("album".to_owned()),
        };
        let cfg = AlbumCompletionConfig::default();

        // Stray t1 plays at 0h, 11h, 22h30m, then a continuous 9-track album listen straddling 24h.
        let mut plays = vec![
            play("t1", T0),
            play("t1", T0 + 11 * HOUR_MS),
            play("t1", T0 + 22 * HOUR_MS + 30 * MIN_MS),
        ];
        let start_listen = T0 + 23 * HOUR_MS + 44 * MIN_MS;
        for i in 1..=9 {
            plays.push(play(&format!("t{i}"), start_listen + (i - 1) * 4 * MIN_MS));
        }

        let res = infer_album_completions(&spec, &plays, &[], &cfg);
        assert_eq!(res.completion_count, 1);
        assert_eq!(res.completions[0].distinct_tracks, 9);
        assert_eq!(res.last_completion_ms, Some(start_listen + 32 * MIN_MS));
    }

    #[test]
    fn continuous_equal_gap_repeat_loop_past_24h_preserves_early_day_completions() {
        let spec = AlbumTracklistSpec {
            metadata_track_count: Some(6),
            linked_child_song_count: 6,
            release_type: Some("album".to_owned()),
        };
        let cfg = AlbumCompletionConfig::default();

        // 48h continuous loop of a 6-track album at uniform 4-minute intervals (720 plays = 120
        // full passes). Equal-gap tie-breaking toward midpoint splits into two intact 24h runs
        // instead of peeling 1 play at a time and discarding the first 24h.
        let mut plays = Vec::with_capacity(720);
        for i in 0..720i64 {
            let track = (i % 6) + 1;
            plays.push(play(&format!("t{track}"), T0 + i * 4 * MIN_MS));
        }

        let res = infer_album_completions(&spec, &plays, &[], &cfg);
        assert_eq!(
            res.completion_count, 120,
            "48h continuous equal-gap repeat must keep all 120 album completions, got {}",
            res.completion_count
        );
        assert!(
            res.completions[0].ts_ms < T0 + HOUR_MS,
            "earliest completion must remain in the first hour, got {}",
            res.completions[0].ts_ms
        );
    }

    #[test]
    fn split_commute_listen_completes_while_multi_day_shuffle_trickle_does_not() {
        let spec = AlbumTracklistSpec {
            metadata_track_count: Some(10),
            linked_child_song_count: 10,
            release_type: Some("album".to_owned()),
        };
        let cfg = AlbumCompletionConfig::default();

        // Split commute: tracks 1..4 at 08:00, tracks 5..10 at 17:00 (9h gap, 9.5h span) -> 1 completion.
        let mut commute = Vec::new();
        for i in 1..=4 {
            commute.push(play(&format!("t{i}"), T0 + i * 4 * MIN_MS));
        }
        for i in 5..=10 {
            commute.push(play(&format!("t{i}"), T0 + 9 * HOUR_MS + i * 4 * MIN_MS));
        }
        let commute_res = infer_album_completions(&spec, &commute, &[], &cfg);
        assert_eq!(commute_res.completion_count, 1);

        // Shuffle trickle: 1 track every 10 hours across 4 days -> max 3 tracks in any 24h span -> 0 completions.
        let trickle: Vec<AlbumTrackPlay> =
            (1..=10).map(|i| play(&format!("t{i}"), T0 + i * 10 * HOUR_MS)).collect();
        let trickle_res = infer_album_completions(&spec, &trickle, &[], &cfg);
        assert_eq!(trickle_res.completion_count, 0);
    }

    #[test]
    fn direct_album_logs_merge_and_optimally_deduplicate_overlapping_windows() {
        let spec = AlbumTracklistSpec {
            metadata_track_count: Some(6),
            linked_child_song_count: 6,
            release_type: Some("album".to_owned()),
        };
        let cfg = AlbumCompletionConfig::default();

        // Standard dedup + vinyl direct log.
        let mut plays = Vec::new();
        for i in 1..=6 {
            plays.push(play(&format!("t{i}"), T0 + i * 3 * MIN_MS));
            plays.push(play(&format!("t{i}"), T0 + 10 * DAY_MS + i * 3 * MIN_MS));
        }
        let direct = vec![T0 + 20 * DAY_MS, T0 + 2 * HOUR_MS]; // intentionally unsorted
        let res = infer_album_completions(&spec, &plays, &direct, &cfg);
        assert_eq!(res.completion_count, 3);
        assert!(res.completions[0].is_direct_log);
        assert_eq!(res.completions[0].ts_ms, T0 + 2 * HOUR_MS);
        assert!(!res.completions[1].is_direct_log);
        assert_eq!(res.completions[1].ts_ms, T0 + 10 * DAY_MS + 18 * MIN_MS);
        assert!(res.completions[2].is_direct_log);
        assert_eq!(res.completions[2].ts_ms, T0 + 20 * DAY_MS);

        // Overlapping 24h dedup windows: imputed at [10h, 25h], direct at [0h, 15h].
        // Optimal 1-to-1 matching pairs (10h <-> 0h) and (25h <-> 15h) -> 2 total, not 3.
        let mut overlap_plays = Vec::new();
        for i in 1..=4 {
            overlap_plays.push(play(&format!("t{i}"), T0 + 10 * HOUR_MS - (4 - i) * MIN_MS));
            overlap_plays.push(play(&format!("t{i}"), T0 + 25 * HOUR_MS - (4 - i) * MIN_MS));
        }
        overlap_plays.reverse(); // intentionally unsorted
        let overlap_res =
            infer_album_completions(&spec, &overlap_plays, &[T0 + 15 * HOUR_MS, T0], &cfg);
        assert_eq!(overlap_res.completion_count, 2);
        assert!(overlap_res.completions.iter().all(|c| c.is_direct_log));
    }

    #[test]
    fn deduplicates_identical_double_scrobbles_and_handles_edge_inputs() {
        let spec = AlbumTracklistSpec {
            metadata_track_count: Some(6),
            linked_child_song_count: 20, // deluxe bonus tracks merged onto canonical album
            release_type: Some("album".to_owned()),
        };
        let cfg = AlbumCompletionConfig::default();
        // Authoritative metadata_track_count (6) takes precedence over merged bonus songs (20).
        assert_eq!(spec.effective_total_tracks(&cfg), 6);
        assert_eq!(spec.required_distinct_tracks(&cfg), 4);

        // Duplicate identical (track_id, ts_ms) scrobbles must count once, not twice.
        let mut plays = Vec::new();
        for i in 1..=6 {
            plays.push(play(&format!("t{i}"), T0 + i * 3 * MIN_MS));
            plays.push(play(&format!("t{i}"), T0 + i * 3 * MIN_MS));
        }
        plays.push(play("", T0)); // empty track ID ignored
        let res = infer_album_completions(&spec, &plays, &[], &cfg);
        assert_eq!(res.completion_count, 1);

        // Extreme timestamps do not overflow.
        let extreme = infer_album_completions(
            &AlbumTracklistSpec {
                metadata_track_count: Some(1),
                linked_child_song_count: 1,
                release_type: Some("single".to_owned()),
            },
            &[play("s1", i64::MIN), play("s1", i64::MAX)],
            &[i64::MIN],
            &cfg,
        );
        assert_eq!(extreme.completion_count, 2);
    }

    #[test]
    fn from_entry_metadata_handles_tracks_fallbacks_and_malformed_json() {
        let meta = r#"{"tracks":[{"title":"A"},{"title":"B"},{"title":" "},{},{"title":"C"},{"title":"D"}],"release_type":"EP"}"#;
        let spec = AlbumTracklistSpec::from_entry_metadata("Some Title", meta, 2);
        assert_eq!(spec.metadata_track_count, Some(4));
        assert_eq!(spec.release_type.as_deref(), Some("ep"));
        assert_eq!(spec.effective_total_tracks(&AlbumCompletionConfig::default()), 4);
        assert_eq!(spec.required_distinct_tracks(&AlbumCompletionConfig::default()), 3);

        // `track_count: 0` / `null` falls through to `total_tracks`.
        let fallback_zero = AlbumTracklistSpec::from_entry_metadata(
            "Album",
            r#"{"tracks":[],"track_count":0,"total_tracks":10}"#,
            1,
        );
        assert_eq!(fallback_zero.metadata_track_count, Some(10));
        let fallback_null = AlbumTracklistSpec::from_entry_metadata(
            "Album",
            r#"{"track_count":null,"total_tracks":8}"#,
            1,
        );
        assert_eq!(fallback_null.metadata_track_count, Some(8));

        // Malformed JSON and non-object JSON degrade cleanly to unenriched floor.
        let bad = AlbumTracklistSpec::from_entry_metadata("Album", "{not json", 2);
        assert_eq!(bad.metadata_track_count, None);
        assert_eq!(bad.effective_total_tracks(&AlbumCompletionConfig::default()), 6);
    }
}
