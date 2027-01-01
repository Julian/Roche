use std::{
    collections::{HashMap, HashSet},
    hash::BuildHasher,
};

use serde::{Deserialize, Serialize};

use super::{COLD_START_VARIANCE, usize_to_f64};

/// Schema/algorithm version for persisted local familiarity caches (`entry_familiarity_cache`).
///
/// Bump whenever the album completion heuristic or familiarity cache semantics change so stale
/// local caches rebuild transparently.
pub const FAMILIARITY_CACHE_VERSION: i64 = 1;

const MILLIS_PER_DAY: f64 = 86_400_000.0;
const RECENCY_HALF_LIFE_DAYS: f64 = 45.0;
const MIN_FREQ_LOG_REF: f64 = std::f64::consts::LN_2 * 2.0; // ln(4)
const FREQ_EXP_STEEPNESS: f64 = 2.0;
const UNDATED_SINGLE_PLAY_RAW: f64 = 0.02;

const REVISIT_FAMILIARITY_FLOOR: f64 = 0.25;
const OPPONENT_FAMILIARITY_FLOOR: f64 = 0.50;
const ANCHOR_FAMILIARITY_FLOOR: f64 = 0.25;
const ANCHOR_FAMILIARITY_WEIGHT: f64 = 0.45;
const ANCHOR_STABILITY_WEIGHT: f64 = 0.25;
const ANCHOR_STALENESS_WEIGHT: f64 = 0.22;
const ANCHOR_JITTER_WEIGHT: f64 = 0.08;

/// Uniform exploration probability preserved on familiarity-biased backlog rounds regardless of
/// pool size.
pub(super) const FAMILIAR_EXPLORATION_PROB: f64 = 0.15;
/// Explicit mixture share reserved for recently consumed uncompared items so newly tried entries
/// across all quality levels enter the ranked pool without competing head-to-head via `raw^4`
/// against high-play classics.
pub(super) const FAMILIAR_RECENT_POOL_PROB: f64 = 0.25;
/// Recency score threshold at or above which the recent backlog pool receives its full share
/// (`~135` days old at `RECENCY_HALF_LIFE_DAYS = 45.0`); below this, the share tapers smoothly to
/// zero so multi-year-old 1-plays do not steal draws from older high-play classics.
pub(super) const FAMILIAR_RECENT_FULL_SHARE_THRESHOLD: f64 = 0.25;
pub(super) const FAMILIAR_RECENT_WINDOW: usize = 8;
pub(super) const FAMILIAR_FRECENCY_WINDOW: usize = 16;
pub(super) const FAMILIAR_BOOTSTRAP_WINDOW: usize = 24;

/// Per-entry consumption familiarity summary (direct `'consumed'` logs, or direct + imputed
/// album completions for `album` entries).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct EntryFamiliarity {
    pub play_count: u32,
    pub last_consumed_ms: Option<i64>,
}

/// Collection-calibrated recency + frequency ("frecency") familiarity model.
///
/// Combines hyperbolic recency decay with smooth log-frequency saturation (normalized to the
/// collection's repeat scale so low-repeat kinds like books and high-repeat kinds like songs work
/// under one formula) via Noisy-OR: an entry is familiar if it was consumed recently **or**
/// consumed frequently.
#[derive(Debug, Clone)]
pub(super) struct FamiliarityModel<'a> {
    active: bool,
    now_ms: i64,
    freq_log_ref: f64,
    signals: HashMap<&'a str, EntryFamiliarity>,
}

impl<'a> FamiliarityModel<'a> {
    #[must_use]
    pub(super) fn build<S: BuildHasher>(
        item_ids: &'a [String],
        raw_signals: &'a HashMap<String, EntryFamiliarity, S>,
        now_ms: i64,
        is_priority_scope: bool,
    ) -> Self {
        if is_priority_scope || raw_signals.is_empty() {
            return Self::inactive();
        }

        let mut seen: HashSet<&'a str> = HashSet::with_capacity(item_ids.len());
        let mut signals: HashMap<&'a str, EntryFamiliarity> = HashMap::new();
        let mut repeat_logs: Vec<f64> = Vec::new();
        let mut has_any_signal = false;

        for raw_id in item_ids {
            let id = raw_id.as_str();
            if id.is_empty() || !seen.insert(id) {
                continue;
            }
            let Some(&sig) = raw_signals.get(id) else {
                continue;
            };
            if sig.play_count == 0 {
                continue;
            }
            has_any_signal = true;
            signals.insert(id, sig);
            if sig.play_count >= 2 {
                repeat_logs.push(f64::from(sig.play_count).ln());
            }
        }

        if !has_any_signal {
            return Self::inactive();
        }

        let freq_log_ref = compute_freq_log_ref(&mut repeat_logs);
        Self { active: true, now_ms, freq_log_ref, signals }
    }

    fn inactive() -> Self {
        Self { active: false, now_ms: 0, freq_log_ref: MIN_FREQ_LOG_REF, signals: HashMap::new() }
    }

    #[must_use]
    pub(super) const fn is_active(&self) -> bool {
        self.active
    }

    /// Last completion timestamp clamped to `now_ms` so corrupt future timestamps cannot permanently
    /// squat the top recent-listens slot. Returns `None` when inactive or `play_count == 0`.
    #[must_use]
    pub(super) fn recency_sort_ms(&self, id: &str) -> Option<i64> {
        if !self.active {
            return None;
        }
        self.signals
            .get(id)
            .filter(|s| s.play_count > 0)
            .and_then(|s| s.last_consumed_ms)
            .map(|ts| ts.min(self.now_ms))
    }

    /// Linear hyperbolic recency score in `[0.0, 1.0]` (`1 / (1 + age_days / 45)`). Returns `0.0`
    /// when inactive, `play_count == 0`, or the item has no completion timestamp.
    #[must_use]
    pub(super) fn recency_score(&self, id: &str) -> f64 {
        if !self.active {
            return 0.0;
        }
        let Some(&sig) = self.signals.get(id) else {
            return 0.0;
        };
        if sig.play_count == 0 {
            return 0.0;
        }
        sig.last_consumed_ms.map_or(0.0, |ts| {
            let age_ms = self.now_ms.saturating_sub(ts).max(0);
            #[expect(clippy::cast_precision_loss)]
            let age_days = (age_ms as f64) / MILLIS_PER_DAY;
            (1.0 / (1.0 + age_days / RECENCY_HALF_LIFE_DAYS)).clamp(0.0, 1.0)
        })
    }

    /// Raw familiarity in `[0.0, 1.0]` combining recency and repeat frequency via Noisy-OR.
    /// Returns `0.0` when the model is inactive or the item has no recorded completions.
    #[must_use]
    pub(super) fn raw_score(&self, id: &str) -> f64 {
        if !self.active {
            return 0.0;
        }
        let Some(&sig) = self.signals.get(id) else {
            return 0.0;
        };
        if sig.play_count == 0 {
            return 0.0;
        }
        let f_rec = self.recency_score(id);
        let f_freq = if sig.play_count >= 2 {
            let ratio = f64::from(sig.play_count).ln() / self.freq_log_ref;
            (1.0 - (-FREQ_EXP_STEEPNESS * ratio).exp()).clamp(0.0, 1.0)
        } else {
            0.0
        };
        let noisy_or = (1.0 - (1.0 - f_rec) * (1.0 - f_freq)).clamp(0.0, 1.0);
        if noisy_or == 0.0 {
            UNDATED_SINGLE_PLAY_RAW
        } else if noisy_or.is_finite() {
            noisy_or
        } else {
            0.0
        }
    }

    /// Multiplicative familiarity factor for calibrated refinement seed priority
    /// (`1.0` when inactive; `[0.25, 1.0]` when active).
    #[must_use]
    pub(super) fn revisit_multiplier(&self, id: &str) -> f64 {
        if !self.active {
            return 1.0;
        }
        REVISIT_FAMILIARITY_FLOOR + (1.0 - REVISIT_FAMILIARITY_FLOOR) * self.raw_score(id)
    }

    /// Multiplicative familiarity factor for calibrated confusable opponents
    /// (`1.0` when inactive; `[0.50, 1.0]` when active).
    #[must_use]
    pub(super) fn opponent_multiplier(&self, id: &str) -> f64 {
        if !self.active {
            return 1.0;
        }
        OPPONENT_FAMILIARITY_FLOOR + (1.0 - OPPONENT_FAMILIARITY_FLOOR) * self.raw_score(id)
    }

    /// Landmark score for quantile-band calibrated anchors: favors high-familiarity, low-variance
    /// (stable) entries while incorporating `staleness` and jitter so anchors rotate naturally
    /// across sessions instead of locking onto the exact same 4 items forever.
    #[must_use]
    pub(super) fn anchor_score(&self, id: &str, variance: f64, staleness: f64, jitter: f64) -> f64 {
        let norm_var = if variance.is_finite() {
            (variance / COLD_START_VARIANCE).clamp(0.0, 1.0)
        } else {
            1.0
        };
        let stability = 1.0 - norm_var;
        let norm_staleness = if staleness.is_finite() { staleness.clamp(0.0, 1.0) } else { 0.0 };
        let fam = ANCHOR_FAMILIARITY_FLOOR + (1.0 - ANCHOR_FAMILIARITY_FLOOR) * self.raw_score(id);
        ANCHOR_FAMILIARITY_WEIGHT * fam
            + ANCHOR_STABILITY_WEIGHT * stability
            + ANCHOR_STALENESS_WEIGHT * norm_staleness
            + ANCHOR_JITTER_WEIGHT * jitter
    }

    /// Sharp sampling weight for backlog familiarity selection (`raw_score^4`).
    #[must_use]
    pub(super) fn backlog_weight(&self, id: &str) -> f64 {
        let r = self.raw_score(id);
        let r2 = r * r;
        r2 * r2
    }
}

fn compute_freq_log_ref(repeat_logs: &mut [f64]) -> f64 {
    if repeat_logs.is_empty() {
        return MIN_FREQ_LOG_REF;
    }
    // O(N) expected 90th percentile selection across items with >= 2 completions.
    let max_idx = repeat_logs.len() - 1;
    #[expect(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
    let p90_idx = ((usize_to_f64(max_idx) * 0.90).round() as usize).min(max_idx);
    let (_, p90, _) = repeat_logs.select_nth_unstable_by(p90_idx, f64::total_cmp);
    p90.max(MIN_FREQ_LOG_REF)
}

#[cfg(test)]
mod tests {
    use super::*;

    const DAY_MS: i64 = 86_400_000;
    const NOW: i64 = 1_800_000_000_000;

    #[test]
    fn priority_scope_and_empty_signals_disable_familiarity() {
        let items = vec!["a".to_owned(), "b".to_owned()];
        let signals = HashMap::from([(
            "a".to_owned(),
            EntryFamiliarity { play_count: 50, last_consumed_ms: Some(NOW) },
        )]);

        let want_model = FamiliarityModel::build(&items, &signals, NOW, true);
        assert!(!want_model.is_active());
        assert!((want_model.revisit_multiplier("a") - 1.0).abs() <= f64::EPSILON);
        assert!((want_model.opponent_multiplier("a") - 1.0).abs() <= f64::EPSILON);

        let empty_signals = HashMap::new();
        let empty_model = FamiliarityModel::build(&items, &empty_signals, NOW, false);
        assert!(!empty_model.is_active());
    }

    #[test]
    fn play_count_zero_and_out_of_scope_signals_are_ignored() {
        let items = vec!["zero".to_owned(), "zero".to_owned(), String::new()];
        let signals = HashMap::from([
            ("zero".to_owned(), EntryFamiliarity { play_count: 0, last_consumed_ms: Some(NOW) }),
            (
                "out_of_scope".to_owned(),
                EntryFamiliarity { play_count: 99, last_consumed_ms: Some(NOW) },
            ),
        ]);
        let model = FamiliarityModel::build(&items, &signals, NOW, false);
        assert!(!model.is_active());
        assert!(model.raw_score("zero").abs() <= f64::EPSILON);
        assert_eq!(model.recency_sort_ms("zero"), None);
    }

    #[test]
    fn noisy_or_rewards_recent_single_play_and_old_high_play_count_above_old_single_play() {
        let items = vec![
            "fresh_once".to_owned(),
            "classic_many".to_owned(),
            "old_once".to_owned(),
            "undated_once".to_owned(),
            "future_skew".to_owned(),
            "never".to_owned(),
        ];
        let signals = HashMap::from([
            (
                "fresh_once".to_owned(),
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW - 2 * DAY_MS) },
            ),
            (
                "classic_many".to_owned(),
                EntryFamiliarity { play_count: 25, last_consumed_ms: Some(NOW - 730 * DAY_MS) },
            ),
            (
                "old_once".to_owned(),
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW - 730 * DAY_MS) },
            ),
            ("undated_once".to_owned(), EntryFamiliarity { play_count: 1, last_consumed_ms: None }),
            (
                "future_skew".to_owned(),
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW + 365 * DAY_MS) },
            ),
        ]);
        let model = FamiliarityModel::build(&items, &signals, NOW, false);
        assert!(model.is_active());

        let fresh = model.raw_score("fresh_once");
        let classic = model.raw_score("classic_many");
        let old = model.raw_score("old_once");
        let undated = model.raw_score("undated_once");
        let future = model.raw_score("future_skew");
        let never = model.raw_score("never");

        assert!(fresh > 0.90, "expected fresh 1-play score > 0.90, got {fresh}");
        assert!(classic > 0.80, "expected old 25-play score > 0.80, got {classic}");
        assert!(old < 0.10, "expected old 1-play score < 0.10, got {old}");
        assert!((undated - UNDATED_SINGLE_PLAY_RAW).abs() <= f64::EPSILON);
        assert!((future - 1.0).abs() <= f64::EPSILON);
        assert_eq!(model.recency_sort_ms("future_skew"), Some(NOW));
        assert!(never <= f64::EPSILON);
        assert!((model.revisit_multiplier("never") - REVISIT_FAMILIARITY_FLOOR).abs() <= 1e-12);
        assert!((model.opponent_multiplier("never") - OPPONENT_FAMILIARITY_FLOOR).abs() <= 1e-12);
    }

    #[test]
    fn frequency_curve_stays_strictly_monotonic_past_p90_and_auto_scales_for_books() {
        let mut song_items = Vec::new();
        let mut song_signals = HashMap::new();
        for c in [1u32, 2, 5, 10, 20, 30, 50, 100, u32::MAX] {
            let id = format!("s{c}");
            song_items.push(id.clone());
            song_signals.insert(
                id,
                EntryFamiliarity { play_count: c, last_consumed_ms: Some(NOW - 500 * DAY_MS) },
            );
        }
        let song_model = FamiliarityModel::build(&song_items, &song_signals, NOW, false);
        assert!(song_model.raw_score("s100") > song_model.raw_score("s50"));
        assert!(song_model.raw_score("s50") > song_model.raw_score("s20"));
        assert!(song_model.raw_score("s20") > song_model.raw_score("s5"));
        assert!(song_model.raw_score("s5") > song_model.raw_score("s2"));
        assert!(song_model.raw_score("s2") > song_model.raw_score("s1"));
        assert!(song_model.raw_score(&format!("s{}", u32::MAX)).is_finite());

        let book_items = vec!["b1".to_owned(), "b2".to_owned()];
        let book_signals = HashMap::from([
            (
                "b1".to_owned(),
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW - 1000 * DAY_MS) },
            ),
            (
                "b2".to_owned(),
                EntryFamiliarity { play_count: 2, last_consumed_ms: Some(NOW - 1000 * DAY_MS) },
            ),
        ]);
        let book_model = FamiliarityModel::build(&book_items, &book_signals, NOW, false);
        assert!(book_model.raw_score("b2") > 0.60);
        assert!(book_model.raw_score("b1") < 0.08);
    }

    #[test]
    fn anchor_score_prefers_familiar_stable_landmarks_and_rotates_on_staleness() {
        let items =
            vec!["iconic".to_owned(), "obscure_stable".to_owned(), "iconic_uncertain".to_owned()];
        let signals = HashMap::from([
            (
                "iconic".to_owned(),
                EntryFamiliarity { play_count: 30, last_consumed_ms: Some(NOW - 10 * DAY_MS) },
            ),
            (
                "iconic_uncertain".to_owned(),
                EntryFamiliarity { play_count: 30, last_consumed_ms: Some(NOW - 10 * DAY_MS) },
            ),
            (
                "obscure_stable".to_owned(),
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW - 900 * DAY_MS) },
            ),
        ]);
        let model = FamiliarityModel::build(&items, &signals, NOW, false);
        let s_iconic = model.anchor_score("iconic", 0.1, 1.0, 0.0);
        let s_uncertain = model.anchor_score("iconic_uncertain", 0.9, 1.0, 0.0);
        let s_obscure = model.anchor_score("obscure_stable", 0.1, 1.0, 0.0);
        let s_iconic_fresh_used = model.anchor_score("iconic", 0.1, 0.0, 0.0);

        assert!(s_iconic > s_uncertain);
        assert!(s_iconic > s_obscure);
        assert!(s_uncertain > s_obscure);
        // After being used in the latest round (staleness=0), iconic yields to a stale peer while
        // still beating an obscure item.
        assert!(s_iconic > s_iconic_fresh_used);
        assert!(s_iconic_fresh_used > s_obscure);
        // Non-finite variance/staleness inputs remain finite.
        assert!(model.anchor_score("iconic", f64::NAN, f64::INFINITY, 0.5).is_finite());
    }
}
