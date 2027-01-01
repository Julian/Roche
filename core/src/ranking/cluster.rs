use std::{
    collections::{HashMap, HashSet},
    sync::atomic::{AtomicU64, Ordering},
    time::{SystemTime, UNIX_EPOCH},
};

use super::{
    COLD_START_VARIANCE, MAX_COMPARISON_WIDTH, MAX_K_DEFAULT, MIN_CONFUSABILITY, MIN_K,
    RANDOM_SEED_EVERY, Score,
    familiarity::{
        EntryFamiliarity, FAMILIAR_BOOTSTRAP_WINDOW, FAMILIAR_EXPLORATION_PROB,
        FAMILIAR_FRECENCY_WINDOW, FAMILIAR_RECENT_FULL_SHARE_THRESHOLD, FAMILIAR_RECENT_POOL_PROB,
        FAMILIAR_RECENT_WINDOW, FamiliarityModel,
    },
    focused_safety_round_cap,
    history::{FocusedSessionHistory, RankingHistory},
    math::{SQRT2, inv_norm},
    sanitize_score, usize_to_f64,
};

const REVISIT_WEIGHT_VAR: f64 = 0.35;
const REVISIT_WEIGHT_DISAGREEMENT: f64 = 0.35;
const REVISIT_WEIGHT_STALENESS: f64 = 0.20;
const REVISIT_WEIGHT_ISLAND: f64 = 0.25;
const REVISIT_WEIGHT_JITTER: f64 = 0.05;
const DISAGREEMENT_NORM_CAP: f64 = 0.8;
const FRESHNESS_MULTIPLIER: f64 = 1.15;
const RECENT_UNCOMPARED_PROB: f64 = 0.80;
const RECENT_UNCOMPARED_TOP_WINDOW: usize = 8;
const OPEN_TAIL_CONVEX_EXPONENT: f64 = 1.3;
const RERANK_SPREAD_SD_MULT: f64 = 1.4;
const RERANK_MIN_SD: f64 = 0.5;
const SWEEP_BIAS_SD_MULT: f64 = 0.35;
const SWEEP_UPSET_MIN_SD: f64 = 0.35;
const TARGET_MEAN_FAMILIARITY_NUDGE_SD: f64 = 0.12;

#[expect(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
fn round_to_usize(value: f64) -> usize {
    if !value.is_finite() || value <= 0.0 {
        return 0;
    }
    value.round() as usize
}

/// Lightweight deterministic `SplitMix64` PRNG for cluster tie-breaking and random seed selection.
#[derive(Debug, Clone)]
pub struct ClusterRng {
    state: u64,
}

impl ClusterRng {
    #[must_use]
    pub const fn from_seed(seed: u64) -> Self {
        Self { state: seed }
    }

    #[must_use]
    pub(super) fn from_system_time() -> Self {
        static COUNTER: AtomicU64 = AtomicU64::new(1);
        let nanos = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| {
            let low = d.as_nanos() & u128::from(u64::MAX);
            u64::try_from(low).unwrap_or(0)
        });
        let seq = COUNTER.fetch_add(1, Ordering::Relaxed);
        Self::from_seed(nanos ^ seq.wrapping_mul(0x9E37_79B9_7F4A_7C15))
    }

    const fn next_u64(&mut self) -> u64 {
        self.state = self.state.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.state;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        z ^ (z >> 31)
    }

    #[expect(clippy::cast_precision_loss)]
    fn next_f64(&mut self) -> f64 {
        ((self.next_u64() >> 11) as f64) * (1.0 / ((1u64 << 53) as f64))
    }

    fn next_index(&mut self, len: usize) -> usize {
        if len <= 1 {
            return 0;
        }
        usize::try_from(self.next_u64() % u64::try_from(len).unwrap_or(u64::MAX)).unwrap_or(0)
    }
}

/// Posterior probability that the apparently-worse item is actually better (`0.5` = uncertain, `0` = separated).
#[must_use]
pub(super) fn confusability(a: Score, b: Score) -> f64 {
    if !a.mean.is_finite()
        || !b.mean.is_finite()
        || !a.variance.is_finite()
        || !b.variance.is_finite()
    {
        return 0.0;
    }
    let diff_var = a.variance.max(0.0) + b.variance.max(0.0);
    if !diff_var.is_finite() {
        return 0.0;
    }
    let diff = (a.mean - b.mean).abs();
    if !diff.is_finite() {
        return 0.0;
    }
    if diff_var <= 0.0 {
        return if diff <= f64::EPSILON { 0.5 } else { 0.0 };
    }
    let z = diff / diff_var.sqrt();
    let res = 0.5 * libm::erfc(z / SQRT2);
    if res.is_finite() { res } else { 0.0 }
}

/// Reason a focused-placement session stopped automatically.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum FocusedSettlementReason {
    SafetyCap,
    NoConfusablePeers,
    SettledLocal,
    SettledExtreme,
    InsufficientItems,
}

/// Per-session state passed when selecting a cluster in focused-placement mode.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct FocusedSessionContext {
    pub focus_id: String,
    pub session_round: usize,
    /// Hard round cap (`0` uses [`focused_safety_round_cap`] for `max_k`).
    pub round_cap: usize,
    /// Explicit minimum round floor before auto-settlement (`0` uses automatic minimum).
    pub min_rounds_before_settle: usize,
    /// When `true`, bypasses adaptive auto-settlement and safety cap (e.g. Skip / Keep Refining).
    pub bypass_settlement: bool,
    /// Additional opponent IDs already faced during this session (merged with stateless history).
    pub session_faced_ids: Vec<String>,
}

/// Unified input request for both focused and unfocused ranking cluster selection.
#[derive(Debug, Clone, PartialEq)]
pub struct RankClusterRequest {
    pub item_ids: Vec<String>,
    pub scores: HashMap<String, Score>,
    pub orderings: Vec<Vec<Vec<String>>>,
    pub max_k: usize,
    pub round_index: usize,
    pub is_priority_scope: bool,
    pub force_random_seed: bool,
    pub unrestricted_random_seed: bool,
    pub min_confusability: f64,
    pub seed_pool: Option<Vec<String>>,
    pub excluded_ids: Vec<String>,
    pub recent_uncompared_ids: Vec<String>,
    /// Optional per-item consumption familiarity (`play_count`, `last_consumed_ms`). Ignored when
    /// `is_priority_scope` is `true` or when empty.
    pub familiarity_signals: HashMap<String, EntryFamiliarity>,
    /// Reference "now" timestamp (Unix ms) for recency decay when `familiarity_signals` is
    /// populated (`None` falls back to system wall-clock time).
    pub now_ms: Option<i64>,
    pub focused: Option<FocusedSessionContext>,
}

impl Default for RankClusterRequest {
    fn default() -> Self {
        Self {
            item_ids: Vec::new(),
            scores: HashMap::new(),
            orderings: Vec::new(),
            max_k: MAX_K_DEFAULT,
            round_index: 0,
            is_priority_scope: false,
            force_random_seed: false,
            unrestricted_random_seed: false,
            min_confusability: MIN_CONFUSABILITY,
            seed_pool: None,
            excluded_ids: Vec::new(),
            recent_uncompared_ids: Vec::new(),
            familiarity_signals: HashMap::new(),
            now_ms: None,
            focused: None,
        }
    }
}

/// Selected comparison cluster in both display order and selection-priority order.
///
/// `ordered_ids` is sorted by descending posterior mean (empty or `< 2` items when settled),
/// while `priority_ids` preserves `[seed, highest_priority_opponent, ...]` so UIs can safely
/// shrink cluster width without dropping the seed/focus item or biasing against lower-ranked items.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct SelectedCluster {
    pub ordered_ids: Vec<String>,
    pub priority_ids: Vec<String>,
    pub settlement_reason: Option<FocusedSettlementReason>,
}

impl SelectedCluster {
    const fn empty(settlement_reason: Option<FocusedSettlementReason>) -> Self {
        Self { ordered_ids: Vec::new(), priority_ids: Vec::new(), settlement_reason }
    }

    fn single(seed_id: &str) -> Self {
        Self {
            ordered_ids: vec![seed_id.to_owned()],
            priority_ids: vec![seed_id.to_owned()],
            settlement_reason: None,
        }
    }

    fn from_priority(priority_ids: Vec<String>, scores: &HashMap<String, Score>) -> Self {
        let mut ordered_ids = priority_ids.clone();
        ordered_ids.sort_by(|a, b| {
            let ma = score_of(scores, a).mean;
            let mb = score_of(scores, b).mean;
            mb.total_cmp(&ma).then_with(|| a.cmp(b))
        });
        Self { ordered_ids, priority_ids, settlement_reason: None }
    }
}

const fn sanitize_min_confusability(value: f64) -> f64 {
    if value.is_finite() { value.max(0.0) } else { MIN_CONFUSABILITY }
}

fn current_unix_millis() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| i64::try_from(d.as_millis()).unwrap_or(i64::MAX))
}

/// Selects a comparison cluster using the unified focused/unfocused ranking planner.
#[must_use]
pub fn select_rank_cluster(req: &RankClusterRequest, rng: &mut ClusterRng) -> SelectedCluster {
    let min_conf = sanitize_min_confusability(req.min_confusability);
    let focus_id = req.focused.as_ref().map(|ctx| ctx.focus_id.as_str());
    let history = RankingHistory::analyze(&req.item_ids, &req.scores, &req.orderings, focus_id);
    let now_ms = if req.is_priority_scope || req.familiarity_signals.is_empty() {
        0
    } else {
        req.now_ms.unwrap_or_else(current_unix_millis)
    };
    let familiarity = FamiliarityModel::build(
        &req.item_ids,
        &req.familiarity_signals,
        now_ms,
        req.is_priority_scope,
    );
    match &req.focused {
        Some(ctx) => select_focused_cluster(req, ctx, min_conf, &history, &familiarity, rng),
        None => select_unfocused_cluster(req, min_conf, &history, &familiarity, rng),
    }
}

/// Selects a comparison cluster with an optional deterministic RNG seed (or system-time entropy).
#[must_use]
pub fn select_rank_cluster_with_seed(
    req: &RankClusterRequest,
    seed: Option<u64>,
) -> SelectedCluster {
    let mut rng = seed.map_or_else(ClusterRng::from_system_time, ClusterRng::from_seed);
    select_rank_cluster(req, &mut rng)
}

fn score_of(scores: &HashMap<String, Score>, id: &str) -> Score {
    scores.get(id).copied().map_or_else(Score::default, sanitize_score)
}

fn dedup_item_ids<'a>(item_ids: &'a [String]) -> Vec<&'a str> {
    let mut seen: HashSet<&'a str> = HashSet::with_capacity(item_ids.len());
    let mut out = Vec::with_capacity(item_ids.len());
    for raw in item_ids {
        let id = raw.as_str();
        if !id.is_empty() && seen.insert(id) {
            out.push(id);
        }
    }
    out
}

fn revisit_priority(
    id: &str,
    scores: &HashMap<String, Score>,
    history: &RankingHistory<'_>,
    familiarity: &FamiliarityModel<'_>,
    rng: &mut ClusterRng,
) -> f64 {
    let var = score_of(scores, id).variance;
    let norm_var = if var.is_finite() { (var / COLD_START_VARIANCE).clamp(0.0, 1.0) } else { 0.0 };
    let disagreement = history.disagreement_score(id);
    let norm_disagreement = if disagreement.is_finite() {
        (disagreement / DISAGREEMENT_NORM_CAP).clamp(0.0, 1.0)
    } else {
        0.0
    };
    let staleness = history.staleness(id);
    let island_bonus = if history.main_component_len() >= MIN_K && !history.in_main_component(id) {
        1.0
    } else {
        0.0
    };
    let base_info = REVISIT_WEIGHT_VAR * norm_var
        + REVISIT_WEIGHT_DISAGREEMENT * norm_disagreement
        + REVISIT_WEIGHT_STALENESS * staleness;
    let island_term = REVISIT_WEIGHT_ISLAND * island_bonus;
    let jitter = REVISIT_WEIGHT_JITTER * rng.next_f64();
    if !familiarity.is_active() {
        return base_info + island_term + jitter;
    }
    let mult = familiarity.revisit_multiplier(id);
    (base_info + jitter) * mult + island_term
}

/// Rank distance between a calibrated opponent at `opp_idx` and `focus` inserted at `pos_asc`.
///
/// Adjacent items immediately above (`opp_idx == pos_asc`) and below (`opp_idx + 1 == pos_asc`)
/// both have distance `1`.
const fn rank_distance(opp_idx: usize, pos_asc: usize) -> usize {
    if opp_idx >= pos_asc { opp_idx - pos_asc + 1 } else { pos_asc - opp_idx }
}

/// Picks `count` items spread across evenly-spaced quantile bands of `sorted_asc`. When
/// familiarity signals are active, prefers familiar, well-calibrated (low-variance) landmarks
/// within each band; otherwise favors higher `revisit_priority`. Returns `(index_in_sorted_asc, id)`.
fn pick_spread_quantile_bands<'a>(
    sorted_asc: &[&'a str],
    count: usize,
    scores: &HashMap<String, Score>,
    history: &RankingHistory<'_>,
    familiarity: &FamiliarityModel<'_>,
    rng: &mut ClusterRng,
) -> Vec<(usize, &'a str)> {
    let n = sorted_asc.len();
    let m_take = count.min(n);
    if m_take == 0 {
        return Vec::new();
    }
    if m_take == n {
        return sorted_asc.iter().copied().enumerate().collect();
    }

    let radius = if familiarity.is_active() {
        let max_non_overlapping = (n / (m_take + 1)).saturating_sub(1) / 2;
        (n / 15).clamp(0, 4).min(max_non_overlapping)
    } else {
        (n / 20).clamp(0, 2)
    };
    let max_idx = n.saturating_sub(1);
    let mut used = vec![false; n];
    let mut picked = Vec::with_capacity(m_take);

    for j in 1..=m_take {
        let frac = usize_to_f64(j) / usize_to_f64(m_take + 1);
        let target = round_to_usize(frac * usize_to_f64(max_idx)).min(max_idx);
        let lo = target.saturating_sub(radius);
        let hi = (target + radius).min(max_idx);

        let mut best: Option<(f64, usize)> = None;
        for idx in lo..=hi {
            if used[idx] {
                continue;
            }
            let cand = sorted_asc[idx];
            let prio = if familiarity.is_active() {
                familiarity.anchor_score(
                    cand,
                    score_of(scores, cand).variance,
                    history.staleness(cand),
                    rng.next_f64(),
                )
            } else {
                revisit_priority(cand, scores, history, familiarity, rng)
            };
            if best.is_none_or(|(b_prio, _)| prio.total_cmp(&b_prio).is_gt()) {
                best = Some((prio, idx));
            }
        }

        let chosen_idx = if let Some((_, idx)) = best {
            idx
        } else if let Some(idx) = nearest_unused_index(&used, target) {
            idx
        } else {
            break;
        };
        used[chosen_idx] = true;
        picked.push((chosen_idx, sorted_asc[chosen_idx]));
    }
    picked
}

fn nearest_unused_index(used: &[bool], target: usize) -> Option<usize> {
    let n = used.len();
    if target < n && !used[target] {
        return Some(target);
    }
    for d in 1..n {
        if let Some(left) = target.checked_sub(d)
            && !used[left]
        {
            return Some(left);
        }
        if let Some(right) = target.checked_add(d)
            && right < n
            && !used[right]
        {
            return Some(right);
        }
    }
    None
}

fn pick_nearest_to_target_means<'a>(
    pool: &[&'a str],
    targets: &[f64],
    scores: &HashMap<String, Score>,
    familiarity: &FamiliarityModel<'_>,
    familiarity_nudge: f64,
    rng: &mut ClusterRng,
) -> Vec<&'a str> {
    let n = pool.len();
    let m_take = targets.len().min(n);
    if m_take == 0 {
        return Vec::new();
    }
    let eff_nudge = if familiarity.is_active() && familiarity_nudge.is_finite() {
        familiarity_nudge.max(0.0)
    } else {
        0.0
    };
    let mut used = vec![false; n];
    let mut picked = Vec::with_capacity(m_take);

    for &target_mean in targets.iter().take(m_take) {
        let mut best: Option<(f64, f64, usize)> = None;
        for (idx, &id) in pool.iter().enumerate() {
            if used[idx] {
                continue;
            }
            let dist = (score_of(scores, id).mean - target_mean).abs()
                - eff_nudge * familiarity.raw_score(id);
            let tie = rng.next_f64();
            let is_better = best.is_none_or(|(b_dist, b_tie, _)| {
                dist.total_cmp(&b_dist).then_with(|| tie.total_cmp(&b_tie)).is_lt()
            });
            if is_better {
                best = Some((dist, tie, idx));
            }
        }
        let Some((_, _, chosen)) = best else {
            break;
        };
        used[chosen] = true;
        picked.push(pool[chosen]);
    }
    picked
}

fn sample_without_replacement<'a>(
    pool: &[&'a str],
    count: usize,
    rng: &mut ClusterRng,
) -> Vec<&'a str> {
    let m_take = count.min(pool.len());
    if m_take == 0 {
        return Vec::new();
    }
    let mut remaining: Vec<&'a str> = pool.to_vec();
    let mut picked = Vec::with_capacity(m_take);
    for _ in 0..m_take {
        let idx = rng.next_index(remaining.len());
        picked.push(remaining.swap_remove(idx));
    }
    picked
}

fn sort_ids_asc_by_mean(ids: &mut [&str], scores: &HashMap<String, Score>) {
    ids.sort_by(|a, b| {
        let ma = score_of(scores, a).mean;
        let mb = score_of(scores, b).mean;
        ma.total_cmp(&mb).then_with(|| a.cmp(b))
    });
}

fn insert_top_k_desc<'a>(
    buf: &mut Vec<(f64, f64, &'a str)>,
    limit: usize,
    entry: (f64, f64, &'a str),
) {
    if limit == 0 {
        return;
    }
    let is_greater = |a: &(f64, f64, &str), b: &(f64, f64, &str)| {
        a.0.total_cmp(&b.0).then_with(|| a.1.total_cmp(&b.1)).is_gt()
    };
    if buf.len() == limit && !is_greater(&entry, &buf[limit - 1]) {
        return;
    }
    let pos = buf.partition_point(|x| !is_greater(&entry, x));
    if pos < limit {
        if buf.len() == limit {
            buf.pop();
        }
        buf.insert(pos, entry);
    }
}

fn insert_top_k_ts_desc<'a>(
    buf: &mut Vec<(i64, f64, &'a str)>,
    limit: usize,
    entry: (i64, f64, &'a str),
) {
    if limit == 0 {
        return;
    }
    let is_greater = |a: &(i64, f64, &str), b: &(i64, f64, &str)| {
        a.0.cmp(&b.0).then_with(|| a.1.total_cmp(&b.1)).is_gt()
    };
    if buf.len() == limit && !is_greater(&entry, &buf[limit - 1]) {
        return;
    }
    let pos = buf.partition_point(|x| !is_greater(&entry, x));
    if pos < limit {
        if buf.len() == limit {
            buf.pop();
        }
        buf.insert(pos, entry);
    }
}

// ================================================================================================
// Focused-placement mode
// ================================================================================================

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FocusedBracketState {
    UnbracketedUp,
    UnbracketedDown,
    Bracketed,
}

const fn is_extending_refinement(ctx: &FocusedSessionContext) -> bool {
    ctx.bypass_settlement || ctx.session_round < ctx.min_rounds_before_settle
}

struct FocusedState<'a> {
    focus_id: &'a str,
    focus_score: Score,
    cap: usize,
    n_need: usize,
    effective_cap: usize,
    min_conf: f64,
    active_cal: Vec<&'a str>,
    cal_pos: HashMap<&'a str, usize>,
    pos_asc: usize,
    non_excluded_cal: Vec<&'a str>,
    avail_cal: Vec<&'a str>,
    uncompared_avail: Vec<&'a str>,
    all_non_excluded_opps: Vec<&'a str>,
    session: FocusedSessionHistory<'a>,
    bracket_state: FocusedBracketState,
    at_confirmed_extreme: bool,
}

impl<'a> FocusedState<'a> {
    fn build(
        req: &'a RankClusterRequest,
        ctx: &'a FocusedSessionContext,
        min_conf: f64,
        history: &RankingHistory<'a>,
    ) -> Result<Self, FocusedSettlementReason> {
        let focus_id = ctx.focus_id.as_str();
        let all_ids = dedup_item_ids(&req.item_ids);
        if all_ids.len() < MIN_K || !all_ids.contains(&focus_id) {
            return Err(FocusedSettlementReason::InsufficientItems);
        }

        let cap = req.max_k.clamp(MIN_K, MAX_COMPARISON_WIDTH);
        let n_need = cap - 1;
        let effective_cap =
            if ctx.round_cap == 0 { focused_safety_round_cap(cap) } else { ctx.round_cap };

        let excluded: HashSet<&'a str> = req
            .excluded_ids
            .iter()
            .map(String::as_str)
            .filter(|&id| !id.is_empty() && id != focus_id)
            .collect();

        let all_non_excluded_opps: Vec<&'a str> = all_ids
            .iter()
            .copied()
            .filter(|&id| id != focus_id && !excluded.contains(id))
            .collect();
        if all_non_excluded_opps.is_empty() {
            return Err(FocusedSettlementReason::InsufficientItems);
        }

        let session = FocusedSessionHistory::build(
            focus_id,
            ctx.session_round,
            &ctx.session_faced_ids,
            &req.scores,
            history,
        );

        let calibrated =
            build_calibrated_opponents(&all_ids, focus_id, &excluded, n_need, &req.scores, history);
        let active_cal: Vec<&'a str> = calibrated
            .into_iter()
            .filter(|id| !excluded.contains(id) || session.faced_in_session.contains(id))
            .collect();
        let cal_pos: HashMap<&'a str, usize> =
            active_cal.iter().enumerate().map(|(i, &id)| (id, i)).collect();
        let focus_score = score_of(&req.scores, focus_id);
        let pos_asc = active_cal.partition_point(|&id| {
            let m = score_of(&req.scores, id).mean;
            m.total_cmp(&focus_score.mean).then_with(|| id.cmp(focus_id)).is_lt()
        });

        let non_excluded_cal: Vec<&'a str> =
            active_cal.iter().copied().filter(|id| !excluded.contains(id)).collect();
        let avail_cal: Vec<&'a str> = non_excluded_cal
            .iter()
            .copied()
            .filter(|id| !session.faced_in_session.contains(id))
            .collect();
        let uncompared_avail: Vec<&'a str> = if non_excluded_cal.len() < n_need {
            all_non_excluded_opps
                .iter()
                .copied()
                .filter(|&id| !history.is_compared(id) && !session.faced_in_session.contains(id))
                .collect()
        } else {
            Vec::new()
        };

        let n_cal = active_cal.len();
        let beat_top = active_cal.last().is_some_and(|&top| session.beat_top_in_session(top));
        let lost_bottom =
            active_cal.first().is_some_and(|&bot| session.lost_bottom_in_session(bot));
        let at_confirmed_extreme =
            n_cal > 0 && ((pos_asc == n_cal && beat_top) || (pos_asc == 0 && lost_bottom));
        let bracket_state = if session.session_ties == 0
            && session.session_wins > 0
            && session.session_losses == 0
            && !beat_top
        {
            FocusedBracketState::UnbracketedUp
        } else if session.session_ties == 0
            && session.session_losses > 0
            && session.session_wins == 0
            && !lost_bottom
        {
            FocusedBracketState::UnbracketedDown
        } else {
            FocusedBracketState::Bracketed
        };

        Ok(Self {
            focus_id,
            focus_score,
            cap,
            n_need,
            effective_cap,
            min_conf,
            active_cal,
            cal_pos,
            pos_asc,
            non_excluded_cal,
            avail_cal,
            uncompared_avail,
            all_non_excluded_opps,
            session,
            bracket_state,
            at_confirmed_extreme,
        })
    }

    const fn need_uncompared_fallback(&self) -> bool {
        self.non_excluded_cal.len() < self.n_need
    }

    const fn is_unbracketed(&self) -> bool {
        !matches!(self.bracket_state, FocusedBracketState::Bracketed)
    }

    const fn swept_cluster(&self) -> bool {
        self.cap > MIN_K && self.session.last_round_sweep != 0
    }

    fn near_below(&self) -> &[&'a str] {
        &self.active_cal[self.pos_asc.saturating_sub(2)..self.pos_asc]
    }

    fn near_above(&self) -> &[&'a str] {
        let end = (self.pos_asc + 2).min(self.active_cal.len());
        &self.active_cal[self.pos_asc..end]
    }

    fn faced_near_counts(&self) -> (usize, usize) {
        let faced_above = self
            .near_above()
            .iter()
            .filter(|&&id| self.session.faced_in_session.contains(id))
            .count();
        let faced_below = self
            .near_below()
            .iter()
            .filter(|&&id| self.session.faced_in_session.contains(id))
            .count();
        (faced_above, faced_below)
    }

    fn check_auto_settlement(
        &self,
        req: &RankClusterRequest,
        ctx: &FocusedSessionContext,
    ) -> Option<FocusedSettlementReason> {
        if ctx.bypass_settlement {
            return None;
        }
        if ctx.session_round >= self.effective_cap {
            return Some(FocusedSettlementReason::SafetyCap);
        }
        if ctx.session_round == 0 {
            return None;
        }

        let near_below = self.near_below();
        let near_above = self.near_above();
        let near_len = near_below.len() + near_above.len();
        let min_near = if self.at_confirmed_extreme || self.cap == MIN_K {
            2.min(near_len)
        } else {
            3.min(near_len)
        };
        let (faced_above, faced_below) = self.faced_near_counts();
        let faced_near = faced_above + faced_below;

        let sweep_ok =
            (!self.is_unbracketed() && !self.swept_cluster()) || self.at_confirmed_extreme;

        // Check whether any unfaced candidate remains above `min_conf`.
        if sweep_ok && ctx.session_round >= ctx.min_rounds_before_settle {
            let has_confusable_cal = self.avail_cal.iter().any(|&id| {
                confusability(self.focus_score, score_of(&req.scores, id)) >= self.min_conf
            });
            let has_confusable_fallback = self.need_uncompared_fallback()
                && self.uncompared_avail.iter().any(|&id| {
                    confusability(self.focus_score, score_of(&req.scores, id)) >= self.min_conf
                });
            if !has_confusable_cal && !has_confusable_fallback {
                if self.at_confirmed_extreme && faced_near >= min_near {
                    return Some(FocusedSettlementReason::SettledExtreme);
                }
                return Some(FocusedSettlementReason::NoConfusablePeers);
            }
        }

        let n_cal = self.active_cal.len();
        if n_cal == 0 {
            return None;
        }

        let auto_min_rounds = if n_cal >= 12 { 3 } else { 2 };
        let effective_min_rounds = ctx.min_rounds_before_settle.max(auto_min_rounds);
        if ctx.session_round < effective_min_rounds
            || !sweep_ok
            || self.session.last_round_fresh_upset
        {
            return None;
        }

        let local_radius = 4usize.max((n_cal * 6).div_ceil(100));
        let has_unfaced_in_local_band = self.active_cal.iter().enumerate().any(|(idx, &id)| {
            !self.session.faced_in_session.contains(id)
                && rank_distance(idx, self.pos_asc) <= local_radius
        });
        let last_round_local = n_cal < self.cap
            || !has_unfaced_in_local_band
            || self.session.last_round_opponents.iter().any(|&opp| {
                self.cal_pos
                    .get(opp)
                    .is_some_and(|&opp_idx| rank_distance(opp_idx, self.pos_asc) <= local_radius)
            });
        if !last_round_local {
            return None;
        }

        if self.at_confirmed_extreme && faced_near >= min_near {
            return Some(FocusedSettlementReason::SettledExtreme);
        }
        let is_session_bracketed = self.session.session_ties > 0
            || (self.session.session_wins > 0 && self.session.session_losses > 0);
        let faced_above_ok = near_above.is_empty() || faced_above > 0;
        let faced_below_ok = near_below.is_empty() || faced_below > 0;
        if is_session_bracketed && faced_above_ok && faced_below_ok && faced_near >= min_near {
            return Some(FocusedSettlementReason::SettledLocal);
        }
        None
    }

    fn select_opponents(
        &self,
        req: &RankClusterRequest,
        ctx: &FocusedSessionContext,
        history: &RankingHistory<'a>,
        familiarity: &FamiliarityModel<'a>,
        rng: &mut ClusterRng,
    ) -> Result<Vec<&'a str>, FocusedSettlementReason> {
        let extending_refinement = is_extending_refinement(ctx);
        let mut avail = self.avail_cal.clone();
        if extending_refinement && avail.is_empty() && !self.non_excluded_cal.is_empty() {
            avail.clone_from(&self.non_excluded_cal);
        }

        let is_cold_start = ctx.session_round == 0 && self.session.total_prior_comparisons == 0;
        let mut picked = if is_cold_start {
            self.select_cold_start_opponents(&avail, req, history, familiarity, rng)
        } else if ctx.session_round == 0 {
            self.select_rerank_round0_opponents(&avail, req, ctx, familiarity, rng)?
        } else if self.is_unbracketed() {
            self.select_open_tail_opponents(&avail)
        } else {
            self.select_bracketed_opponents(&avail, req, ctx, familiarity, rng)?
        };

        // Top up from uncompared pool ONLY when fewer than `cap - 1` calibrated items exist.
        if self.need_uncompared_fallback() && picked.len() < self.n_need {
            let remaining = self.n_need - picked.len();
            let uncomp_pool: Vec<&'a str> = if is_cold_start || extending_refinement {
                self.uncompared_avail.clone()
            } else {
                self.uncompared_avail
                    .iter()
                    .copied()
                    .filter(|&id| {
                        confusability(self.focus_score, score_of(&req.scores, id)) >= self.min_conf
                    })
                    .collect()
            };
            if familiarity.is_active() {
                picked.extend(sample_familiar_uncompared_without_replacement(
                    &uncomp_pool,
                    remaining,
                    familiarity,
                    rng,
                ));
            } else {
                picked.extend(sample_without_replacement(&uncomp_pool, remaining, rng));
            }

            if extending_refinement && picked.len() < self.n_need {
                let picked_set: HashSet<&'a str> = picked.iter().copied().collect();
                let refill_uncomp: Vec<&'a str> = self
                    .all_non_excluded_opps
                    .iter()
                    .copied()
                    .filter(|&id| !history.is_compared(id) && !picked_set.contains(id))
                    .collect();
                if familiarity.is_active() {
                    picked.extend(sample_familiar_uncompared_without_replacement(
                        &refill_uncomp,
                        self.n_need - picked.len(),
                        familiarity,
                        rng,
                    ));
                } else {
                    picked.extend(sample_without_replacement(
                        &refill_uncomp,
                        self.n_need - picked.len(),
                        rng,
                    ));
                }
            }
        }

        if picked.is_empty() && extending_refinement {
            picked = sample_without_replacement(&self.all_non_excluded_opps, self.n_need, rng);
        }

        if picked.is_empty() {
            let reason = if self.active_cal.is_empty() {
                FocusedSettlementReason::InsufficientItems
            } else {
                FocusedSettlementReason::NoConfusablePeers
            };
            return Err(reason);
        }

        Ok(picked)
    }

    fn select_cold_start_opponents(
        &self,
        avail: &[&'a str],
        req: &RankClusterRequest,
        history: &RankingHistory<'a>,
        familiarity: &FamiliarityModel<'a>,
        rng: &mut ClusterRng,
    ) -> Vec<&'a str> {
        pick_spread_quantile_bands(avail, self.n_need, &req.scores, history, familiarity, rng)
            .into_iter()
            .map(|(_, id)| id)
            .collect()
    }

    fn select_rerank_round0_opponents(
        &self,
        avail: &[&'a str],
        req: &RankClusterRequest,
        ctx: &FocusedSessionContext,
        familiarity: &FamiliarityModel<'a>,
        rng: &mut ClusterRng,
    ) -> Result<Vec<&'a str>, FocusedSettlementReason> {
        let pool = self.filter_confusable_pool(avail, req, ctx)?;
        let m_take = self.n_need.min(pool.len());
        let focus_sd = self.focus_score.variance.max(0.0).sqrt().max(RERANK_MIN_SD);
        let spread = RERANK_SPREAD_SD_MULT * focus_sd;
        let targets: Vec<f64> = (1..=m_take)
            .map(|j| {
                let p = usize_to_f64(j) / usize_to_f64(m_take + 1);
                self.focus_score.mean + spread * inv_norm(p)
            })
            .collect();
        Ok(pick_nearest_to_target_means(
            &pool,
            &targets,
            &req.scores,
            familiarity,
            TARGET_MEAN_FAMILIARITY_NUDGE_SD * focus_sd,
            rng,
        ))
    }

    fn select_open_tail_opponents(&self, avail: &[&'a str]) -> Vec<&'a str> {
        let m_take = self.n_need.min(avail.len());
        if m_take == 0 {
            return Vec::new();
        }
        let direction_up = self.bracket_state == FocusedBracketState::UnbracketedUp;

        let indexed_avail: Vec<(usize, &'a str)> = avail
            .iter()
            .copied()
            .filter_map(|id| self.cal_pos.get(id).map(|&idx| (idx, id)))
            .collect();

        let (boundary_idx, tail): (usize, Vec<(usize, &'a str)>) = if direction_up {
            let highest_beaten = self
                .session
                .beaten_opponents()
                .filter_map(|id| self.cal_pos.get(id).copied())
                .max();
            let boundary = highest_beaten.unwrap_or(self.pos_asc);
            let t: Vec<(usize, &'a str)> = indexed_avail
                .iter()
                .copied()
                .filter(|&(idx, _)| highest_beaten.map_or(idx >= self.pos_asc, |hb| idx > hb))
                .collect();
            (boundary, t)
        } else {
            let lowest_lost =
                self.session.lost_opponents().filter_map(|id| self.cal_pos.get(id).copied()).min();
            let boundary = lowest_lost.unwrap_or(self.pos_asc);
            let mut t: Vec<(usize, &'a str)> = indexed_avail
                .iter()
                .copied()
                .filter(|&(idx, _)| lowest_lost.map_or(idx < self.pos_asc, |ll| idx < ll))
                .collect();
            // Reverse so index 0 is closest to the boundary and the last item is the bottom extreme.
            t.reverse();
            (boundary, t)
        };

        if tail.len() <= m_take {
            let mut picked: Vec<&'a str> = tail.iter().map(|&(_, id)| id).collect();
            if picked.len() < m_take {
                let tail_set: HashSet<&'a str> = picked.iter().copied().collect();
                let mut rest: Vec<(usize, &'a str)> =
                    indexed_avail.into_iter().filter(|&(_, id)| !tail_set.contains(id)).collect();
                rest.sort_by(|&(idx_a, id_a), &(idx_b, id_b)| {
                    idx_a
                        .abs_diff(boundary_idx)
                        .cmp(&idx_b.abs_diff(boundary_idx))
                        .then_with(|| id_a.cmp(id_b))
                });
                picked.extend(rest.into_iter().take(m_take - picked.len()).map(|(_, id)| id));
            }
            return picked;
        }

        if m_take == 1 {
            let target = tail.len() / 2;
            return vec![tail[target].1];
        }

        let mut used = vec![false; tail.len()];
        let mut picked = Vec::with_capacity(m_take);
        let max_tail_idx = tail.len() - 1;
        for j in 0..m_take {
            let frac = (usize_to_f64(j + 1) / usize_to_f64(m_take)).powf(OPEN_TAIL_CONVEX_EXPONENT);
            let target = round_to_usize(frac * usize_to_f64(max_tail_idx)).min(max_tail_idx);
            let Some(chosen) = nearest_unused_index(&used, target) else {
                break;
            };
            used[chosen] = true;
            picked.push(tail[chosen].1);
        }
        picked
    }

    fn select_bracketed_opponents(
        &self,
        avail: &[&'a str],
        req: &RankClusterRequest,
        ctx: &FocusedSessionContext,
        familiarity: &FamiliarityModel<'a>,
        rng: &mut ClusterRng,
    ) -> Result<Vec<&'a str>, FocusedSettlementReason> {
        let pool = self.filter_confusable_pool(avail, req, ctx)?;
        let m_take = self.n_need.min(pool.len());
        if m_take == 0 {
            return Ok(Vec::new());
        }

        if self.swept_cluster() {
            let mut focus_sd = self.focus_score.variance.max(1e-6).sqrt();
            if self.session.last_round_fresh_upset
                || self.session.total_prior_comparisons > ctx.session_round
            {
                focus_sd = focus_sd.max(SWEEP_UPSET_MIN_SD);
            }
            let sweep_shift =
                f64::from(self.session.last_round_sweep) * SWEEP_BIAS_SD_MULT * focus_sd;
            let targets: Vec<f64> = (1..=m_take)
                .map(|j| {
                    let p = usize_to_f64(j) / usize_to_f64(m_take + 1);
                    self.focus_score.mean + sweep_shift + focus_sd * inv_norm(p)
                })
                .collect();
            return Ok(pick_nearest_to_target_means(
                &pool,
                &targets,
                &req.scores,
                familiarity,
                TARGET_MEAN_FAMILIARITY_NUDGE_SD * focus_sd,
                rng,
            ));
        }

        // Landed inside cluster (or `cap == 2`): interleave immediate closest unfaced neighbors
        // directly above and below `pos_asc`, balancing whichever immediate side has fewer faced.
        let mut below_desc: Vec<&'a str> = Vec::new();
        let mut above_asc: Vec<&'a str> = Vec::new();
        for &id in &pool {
            let idx = self.cal_pos.get(id).copied().unwrap_or(self.pos_asc);
            if idx < self.pos_asc {
                below_desc.push(id);
            } else {
                above_asc.push(id);
            }
        }
        below_desc.reverse();

        let (faced_above, faced_below) = self.faced_near_counts();

        let mut pick_above = if faced_above == faced_below {
            match (above_asc.first(), below_desc.first()) {
                (Some(&ab), Some(&bl)) => {
                    let da = (score_of(&req.scores, ab).mean - self.focus_score.mean).abs();
                    let db = (score_of(&req.scores, bl).mean - self.focus_score.mean).abs();
                    da <= db
                }
                (Some(_), None) => true,
                _ => false,
            }
        } else {
            faced_above < faced_below
        };

        let mut ia = 0usize;
        let mut ib = 0usize;
        let mut picked = Vec::with_capacity(m_take);
        while picked.len() < m_take && (ia < above_asc.len() || ib < below_desc.len()) {
            if pick_above {
                if ia < above_asc.len() {
                    picked.push(above_asc[ia]);
                    ia += 1;
                } else if ib < below_desc.len() {
                    picked.push(below_desc[ib]);
                    ib += 1;
                }
            } else if ib < below_desc.len() {
                picked.push(below_desc[ib]);
                ib += 1;
            } else if ia < above_asc.len() {
                picked.push(above_asc[ia]);
                ia += 1;
            }
            pick_above = !pick_above;
        }
        Ok(picked)
    }

    fn filter_confusable_pool(
        &self,
        avail: &[&'a str],
        req: &RankClusterRequest,
        ctx: &FocusedSessionContext,
    ) -> Result<Vec<&'a str>, FocusedSettlementReason> {
        let filtered: Vec<&'a str> = if self.min_conf > 0.0 {
            avail
                .iter()
                .copied()
                .filter(|&id| {
                    confusability(self.focus_score, score_of(&req.scores, id)) >= self.min_conf
                })
                .collect()
        } else {
            avail.to_vec()
        };

        let extending_refinement = is_extending_refinement(ctx);
        let active_sweep = self.swept_cluster() && !self.at_confirmed_extreme;
        let force_continue = extending_refinement || active_sweep;
        let needs_full_sweep_pool = active_sweep && filtered.len() < self.n_need.min(avail.len());
        if !filtered.is_empty() && !needs_full_sweep_pool {
            return Ok(filtered);
        }
        // Mirror `check_auto_settlement`: do not prematurely terminate with `NoConfusablePeers`
        // while extending refinement (`bypass_settlement` or `session_round < min_rounds_before_settle`),
        // or while actively sweeping a cluster and not yet at a confirmed extreme.
        if force_continue {
            if !avail.is_empty() {
                return Ok(avail.to_vec());
            }
            if extending_refinement {
                return Ok(self.non_excluded_cal.clone());
            }
        }
        if !filtered.is_empty() {
            return Ok(filtered);
        }
        if self.need_uncompared_fallback() && !self.uncompared_avail.is_empty() {
            return Ok(Vec::new());
        }
        Err(FocusedSettlementReason::NoConfusablePeers)
    }
}

fn build_calibrated_opponents<'a>(
    all_ids: &[&'a str],
    focus_id: &str,
    excluded: &HashSet<&'a str>,
    n_need: usize,
    scores: &HashMap<String, Score>,
    history: &RankingHistory<'a>,
) -> Vec<&'a str> {
    let all_compared_opps: Vec<&'a str> =
        all_ids.iter().copied().filter(|&id| id != focus_id && history.is_compared(id)).collect();
    let main_non_excluded_count = all_compared_opps
        .iter()
        .filter(|&&id| history.in_main_component(id) && !excluded.contains(id))
        .count();

    let mut calibrated: Vec<&'a str> = if main_non_excluded_count >= n_need {
        all_compared_opps.into_iter().filter(|&id| history.in_main_component(id)).collect()
    } else {
        all_compared_opps
    };
    sort_ids_asc_by_mean(&mut calibrated, scores);
    calibrated
}

fn select_focused_cluster(
    req: &RankClusterRequest,
    ctx: &FocusedSessionContext,
    min_conf: f64,
    history: &RankingHistory<'_>,
    familiarity: &FamiliarityModel<'_>,
    rng: &mut ClusterRng,
) -> SelectedCluster {
    let state = match FocusedState::build(req, ctx, min_conf, history) {
        Ok(state) => state,
        Err(reason) => return SelectedCluster::empty(Some(reason)),
    };

    if let Some(reason) = state.check_auto_settlement(req, ctx) {
        return SelectedCluster::empty(Some(reason));
    }

    let mut opponents = match state.select_opponents(req, ctx, history, familiarity, rng) {
        Ok(opps) => opps,
        Err(reason) => return SelectedCluster::empty(Some(reason)),
    };

    // Order opponents in `priority_ids` by descending confusability (ties by closeness in rank).
    opponents.sort_by(|&a, &b| {
        let ca = confusability(state.focus_score, score_of(&req.scores, a));
        let cb = confusability(state.focus_score, score_of(&req.scores, b));
        let da = state.cal_pos.get(a).map_or(usize::MAX, |&idx| rank_distance(idx, state.pos_asc));
        let db = state.cal_pos.get(b).map_or(usize::MAX, |&idx| rank_distance(idx, state.pos_asc));
        cb.total_cmp(&ca).then_with(|| da.cmp(&db)).then_with(|| a.cmp(b))
    });

    let mut priority_ids = Vec::with_capacity(1 + opponents.len());
    priority_ids.push(state.focus_id.to_owned());
    priority_ids.extend(opponents.into_iter().map(ToOwned::to_owned));
    SelectedCluster::from_priority(priority_ids, &req.scores)
}

// ================================================================================================
// Unfocused mode
// ================================================================================================

fn pick_recent_biased_uncompared<'a>(
    uncompared: &[&'a str],
    recent_uncompared_ids: &[String],
    rng: &mut ClusterRng,
) -> &'a str {
    let uncomp_set: HashSet<&'a str> = uncompared.iter().copied().collect();
    let mut seen_recent: HashSet<&'a str> = HashSet::new();
    let mut recent_eligible: Vec<&'a str> = Vec::new();
    for raw in recent_uncompared_ids {
        if let Some(&id) = uncomp_set.get(raw.as_str())
            && seen_recent.insert(id)
        {
            recent_eligible.push(id);
        }
    }

    let top_n = recent_eligible.len().min(RECENT_UNCOMPARED_TOP_WINDOW);
    let has_other = top_n < uncompared.len();
    if top_n > 0 && (!has_other || rng.next_f64() < RECENT_UNCOMPARED_PROB) {
        let pick = rng.next_index(top_n);
        return recent_eligible[pick];
    }
    let pick = rng.next_index(uncompared.len());
    uncompared[pick]
}

fn weighted_pick<'a>(items: &[(&'a str, f64)], rng: &mut ClusterRng) -> Option<&'a str> {
    let total_weight: f64 = items.iter().map(|&(_, w)| w).sum();
    if !total_weight.is_finite() || total_weight <= 0.0 || items.is_empty() {
        return None;
    }
    let mut draw = rng.next_f64() * total_weight;
    for &(id, w) in items {
        draw -= w;
        if draw <= 0.0 {
            return Some(id);
        }
    }
    Some(items[items.len() - 1].0)
}

fn pick_familiar_biased_uncompared<'a>(
    uncompared: &[&'a str],
    recent_uncompared_ids: &[String],
    familiarity: &FamiliarityModel<'_>,
    rng: &mut ClusterRng,
) -> &'a str {
    if uncompared.len() <= 1 {
        return uncompared[0];
    }

    // Single O(N) pass maintaining bounded top-8 recent and top-16 frecency buffers.
    let mut top_recent: Vec<(i64, f64, &'a str)> = Vec::with_capacity(FAMILIAR_RECENT_WINDOW);
    let mut top_frecency: Vec<(f64, f64, &'a str)> = Vec::with_capacity(FAMILIAR_FRECENCY_WINDOW);
    for &id in uncompared {
        if let Some(ts) = familiarity.recency_sort_ms(id) {
            insert_top_k_ts_desc(&mut top_recent, FAMILIAR_RECENT_WINDOW, (ts, rng.next_f64(), id));
        }
        let raw = familiarity.raw_score(id);
        if raw > 0.0 {
            insert_top_k_desc(
                &mut top_frecency,
                FAMILIAR_FRECENCY_WINDOW,
                (raw, rng.next_f64(), id),
            );
        }
    }

    if top_recent.is_empty() && top_frecency.is_empty() {
        return pick_recent_biased_uncompared(uncompared, recent_uncompared_ids, rng);
    }

    // Explicit 3-way mixture regardless of pool size:
    // - 15% uniform exploration across all uncompared entries
    // - Up to 25% linear-recency-weighted draw from the top-8 most recently consumed uncompared
    //   entries (tapering smoothly toward 0% when even the newest uncompared item is multi-year
    //   ancient so forgotten 1-plays neither dilute fresh listens nor steal share from classics)
    // - Remaining ~60%–85% sharp `raw^4` weighted draw from the top-16 frecency pool.
    let max_recency = top_recent.first().map_or(0.0, |&(_, _, id)| familiarity.recency_score(id));
    let effective_recent_prob = FAMILIAR_RECENT_POOL_PROB
        * (max_recency / FAMILIAR_RECENT_FULL_SHARE_THRESHOLD).clamp(0.0, 1.0);

    let u = rng.next_f64();
    if u < FAMILIAR_EXPLORATION_PROB {
        return uncompared[rng.next_index(uncompared.len())];
    }
    if u < FAMILIAR_EXPLORATION_PROB + effective_recent_prob && !top_recent.is_empty() {
        let recent_weighted: Vec<(&'a str, f64)> = top_recent
            .iter()
            .filter_map(|&(_, _, id)| {
                let w = familiarity.recency_score(id);
                (w > 0.0).then_some((id, w))
            })
            .collect();
        if let Some(chosen) = weighted_pick(&recent_weighted, rng) {
            return chosen;
        }
    }

    let weighted: Vec<(&'a str, f64)> = top_frecency
        .iter()
        .filter_map(|&(_, _, id)| {
            let w = familiarity.backlog_weight(id);
            (w > 0.0).then_some((id, w))
        })
        .collect();
    if let Some(chosen) = weighted_pick(&weighted, rng) {
        return chosen;
    }
    uncompared[rng.next_index(uncompared.len())]
}

/// Stochastically samples up to `count` uncompared opponents without replacement, preferring
/// familiar candidates (`raw_score > 0`) via `backlog_weight` before falling back to uniform
/// draws from any remaining unplayed candidates.
fn sample_familiar_uncompared_without_replacement<'a>(
    pool: &[&'a str],
    count: usize,
    familiarity: &FamiliarityModel<'_>,
    rng: &mut ClusterRng,
) -> Vec<&'a str> {
    let m_take = count.min(pool.len());
    if m_take == 0 {
        return Vec::new();
    }

    let top_cap = FAMILIAR_BOOTSTRAP_WINDOW.max(m_take);
    let mut top_fam: Vec<(f64, f64, &'a str)> = Vec::with_capacity(top_cap);
    for &id in pool {
        let raw = familiarity.raw_score(id);
        if raw > 0.0 {
            insert_top_k_desc(&mut top_fam, top_cap, (raw, rng.next_f64(), id));
        }
    }

    let mut weighted: Vec<(&'a str, f64)> = top_fam
        .into_iter()
        .filter_map(|(_, _, id)| {
            let w = familiarity.backlog_weight(id);
            (w > 0.0).then_some((id, w))
        })
        .collect();

    let mut picked: Vec<&'a str> = Vec::with_capacity(m_take);
    while picked.len() < m_take && !weighted.is_empty() {
        let total: f64 = weighted.iter().map(|&(_, w)| w).sum();
        if !total.is_finite() || total <= 0.0 {
            break;
        }
        let mut draw = rng.next_f64() * total;
        let mut chosen_idx = weighted.len() - 1;
        for (idx, &(_, w)) in weighted.iter().enumerate() {
            draw -= w;
            if draw <= 0.0 {
                chosen_idx = idx;
                break;
            }
        }
        picked.push(weighted.swap_remove(chosen_idx).0);
    }

    if picked.len() < m_take {
        let picked_set: HashSet<&'a str> = picked.iter().copied().collect();
        let rest: Vec<&'a str> =
            pool.iter().copied().filter(|id| !picked_set.contains(id)).collect();
        picked.extend(sample_without_replacement(&rest, m_take - picked.len(), rng));
    }
    picked
}

fn select_spread_anchors_from_median<'a>(
    anchor_pool: &[&'a str],
    count: usize,
    scores: &HashMap<String, Score>,
    history: &RankingHistory<'_>,
    familiarity: &FamiliarityModel<'_>,
    rng: &mut ClusterRng,
) -> Vec<&'a str> {
    let mut sorted_asc = anchor_pool.to_vec();
    sort_ids_asc_by_mean(&mut sorted_asc, scores);
    let mut picked =
        pick_spread_quantile_bands(&sorted_asc, count, scores, history, familiarity, rng);
    if sorted_asc.is_empty() {
        return Vec::new();
    }
    let mid = usize_to_f64(sorted_asc.len() - 1) * 0.5;
    picked.sort_by(|&(idx_a, id_a), &(idx_b, id_b)| {
        let da = (usize_to_f64(idx_a) - mid).abs();
        let db = (usize_to_f64(idx_b) - mid).abs();
        let ca = confusability(Score::default(), score_of(scores, id_a));
        let cb = confusability(Score::default(), score_of(scores, id_b));
        da.total_cmp(&db).then_with(|| cb.total_cmp(&ca)).then_with(|| id_a.cmp(id_b))
    });
    picked.into_iter().map(|(_, id)| id).collect()
}

fn select_preferred_anchor_pool<'a>(
    compared: &[&'a str],
    exclude_id: Option<&str>,
    min_needed: usize,
    history: &RankingHistory<'_>,
) -> Vec<&'a str> {
    let main_pool: Vec<&'a str> = compared
        .iter()
        .copied()
        .filter(|&id| exclude_id != Some(id) && history.in_main_component(id))
        .collect();
    if main_pool.len() >= min_needed {
        main_pool
    } else {
        compared.iter().copied().filter(|&id| exclude_id != Some(id)).collect()
    }
}

fn build_uncompared_anchored_cluster<'a>(
    seed_id: &'a str,
    compared: &[&'a str],
    n_need: usize,
    scores: &HashMap<String, Score>,
    history: &RankingHistory<'_>,
    familiarity: &FamiliarityModel<'_>,
    rng: &mut ClusterRng,
) -> SelectedCluster {
    let anchor_pool = select_preferred_anchor_pool(compared, None, n_need, history);
    let anchors =
        select_spread_anchors_from_median(&anchor_pool, n_need, scores, history, familiarity, rng);
    let mut priority_ids = Vec::with_capacity(1 + anchors.len());
    priority_ids.push(seed_id.to_owned());
    priority_ids.extend(anchors.into_iter().map(ToOwned::to_owned));
    SelectedCluster::from_priority(priority_ids, scores)
}

fn pick_highest_revisit_priority<'a>(
    candidates: &[&'a str],
    scores: &HashMap<String, Score>,
    history: &RankingHistory<'_>,
    familiarity: &FamiliarityModel<'_>,
    rng: &mut ClusterRng,
) -> &'a str {
    let mut best: Option<(f64, &'a str)> = None;
    for &id in candidates {
        let prio = revisit_priority(id, scores, history, familiarity, rng);
        if best.is_none_or(|(b_prio, _)| prio.total_cmp(&b_prio).is_gt()) {
            best = Some((prio, id));
        }
    }
    best.map_or(candidates[0], |(_, id)| id)
}

struct UnfocusedPlanner<'a> {
    req: &'a RankClusterRequest,
    cap: usize,
    n_need: usize,
    min_conf: f64,
    eligible: Vec<&'a str>,
    compared: Vec<&'a str>,
    uncompared: Vec<&'a str>,
    history: &'a RankingHistory<'a>,
    familiarity: &'a FamiliarityModel<'a>,
}

impl<'a> UnfocusedPlanner<'a> {
    fn build(
        req: &'a RankClusterRequest,
        min_conf: f64,
        history: &'a RankingHistory<'a>,
        familiarity: &'a FamiliarityModel<'a>,
    ) -> Option<Self> {
        let cap = req.max_k.clamp(MIN_K, MAX_COMPARISON_WIDTH);
        let n_need = cap - 1;
        let excluded: HashSet<&str> =
            req.excluded_ids.iter().map(String::as_str).filter(|id| !id.is_empty()).collect();

        let eligible: Vec<&'a str> =
            dedup_item_ids(&req.item_ids).into_iter().filter(|id| !excluded.contains(id)).collect();
        if eligible.len() < MIN_K {
            return None;
        }

        let mut compared: Vec<&'a str> = Vec::new();
        let mut uncompared: Vec<&'a str> = Vec::new();
        for &id in &eligible {
            if history.is_compared(id) {
                compared.push(id);
            } else {
                uncompared.push(id);
            }
        }

        Some(Self {
            req,
            cap,
            n_need,
            min_conf,
            eligible,
            compared,
            uncompared,
            history,
            familiarity,
        })
    }

    fn pick_uncompared_seed(&self, uniform_random: bool, rng: &mut ClusterRng) -> &'a str {
        if uniform_random {
            self.uncompared[rng.next_index(self.uncompared.len())]
        } else if self.familiarity.is_active() {
            pick_familiar_biased_uncompared(
                &self.uncompared,
                &self.req.recent_uncompared_ids,
                self.familiarity,
                rng,
            )
        } else {
            pick_recent_biased_uncompared(&self.uncompared, &self.req.recent_uncompared_ids, rng)
        }
    }

    fn anchored_backlog_cluster(&self, seed_id: &'a str, rng: &mut ClusterRng) -> SelectedCluster {
        build_uncompared_anchored_cluster(
            seed_id,
            &self.compared,
            self.n_need,
            &self.req.scores,
            self.history,
            self.familiarity,
            rng,
        )
    }

    fn select(&self, rng: &mut ClusterRng) -> SelectedCluster {
        if let Some(pool) = self.req.seed_pool.as_deref() {
            return self.select_with_explicit_seed_pool(pool, rng);
        }

        if self.compared.len() < self.n_need {
            return self.select_bootstrap_cluster(rng);
        }

        // When `compared` has enough anchors (`>= n_need`) but fewer than `cap` items (e.g. 4 at
        // `max_k = 5`), pair an uncompared item with all calibrated anchors so clusters stay full
        // and grow `compared` past `cap`.
        if !self.uncompared.is_empty() && self.compared.len() < self.cap {
            let uniform = self.req.force_random_seed || self.req.unrestricted_random_seed;
            let seed_id = self.pick_uncompared_seed(uniform, rng);
            return self.anchored_backlog_cluster(seed_id, rng);
        }

        if self.req.unrestricted_random_seed && !self.uncompared.is_empty() {
            return self.select_unrestricted_random_cluster(rng);
        }

        let is_backlog_round = !self.uncompared.is_empty()
            && !self.req.force_random_seed
            && if self.req.is_priority_scope {
                self.req.round_index % 3 != 2
            } else {
                self.req.round_index % 3 == 2
            };

        if is_backlog_round {
            let seed_id = self.pick_uncompared_seed(false, rng);
            return self.anchored_backlog_cluster(seed_id, rng);
        }

        // Pure calibrated refinement round.
        let use_random_seed = self.req.force_random_seed
            || (self.req.round_index > 0 && self.req.round_index.is_multiple_of(RANDOM_SEED_EVERY));
        let seed_id = if use_random_seed {
            self.compared[rng.next_index(self.compared.len())]
        } else {
            pick_highest_revisit_priority(
                &self.compared,
                &self.req.scores,
                self.history,
                self.familiarity,
                rng,
            )
        };

        self.refine_calibrated_or_fallback_backlog(seed_id, use_random_seed, rng)
    }

    fn select_unrestricted_random_cluster(&self, rng: &mut ClusterRng) -> SelectedCluster {
        // When all compared items fit inside one cluster (`compared.len() <= cap`), retrying a
        // covered cluster must bring in an uncompared item anchored against `compared` so we never
        // stall in a post-bootstrap trap or create disconnected islands.
        if self.compared.len() <= self.cap {
            let seed_id = self.pick_uncompared_seed(true, rng);
            return self.anchored_backlog_cluster(seed_id, rng);
        }

        let seed_id = self.eligible[rng.next_index(self.eligible.len())];
        if !self.history.is_compared(seed_id) {
            return self.anchored_backlog_cluster(seed_id, rng);
        }
        self.refine_calibrated_or_fallback_backlog(seed_id, true, rng)
    }

    fn refine_calibrated_or_fallback_backlog(
        &self,
        seed_id: &'a str,
        use_random_seed: bool,
        rng: &mut ClusterRng,
    ) -> SelectedCluster {
        let cluster = self.select_calibrated_refinement_around_seed(seed_id, rng);
        if cluster.ordered_ids.len() >= MIN_K {
            return cluster;
        }
        // `seed_id` may be an isolated extreme (0 calibrated neighbors >= `min_conf`) while other
        // calibrated items still have confusable peers. Check remaining calibrated candidates before
        // falling back to backlog or settling the entire list.
        if self.min_conf > 0.0 && self.compared.len() >= MIN_K {
            let valid_seeds = self.calibrated_items_with_refinement_targets(seed_id);
            if !valid_seeds.is_empty() {
                let alt_seed = if use_random_seed {
                    valid_seeds[rng.next_index(valid_seeds.len())]
                } else {
                    pick_highest_revisit_priority(
                        &valid_seeds,
                        &self.req.scores,
                        self.history,
                        self.familiarity,
                        rng,
                    )
                };
                let alt_cluster = self.select_calibrated_refinement_around_seed(alt_seed, rng);
                if alt_cluster.ordered_ids.len() >= MIN_K {
                    return alt_cluster;
                }
            }
        }
        if !self.uncompared.is_empty() {
            let fallback_seed = self.pick_uncompared_seed(use_random_seed, rng);
            return self.anchored_backlog_cluster(fallback_seed, rng);
        }
        cluster
    }

    /// Returns calibrated items (excluding `skip_seed`) that have at least one valid refinement
    /// target: either an island-stitching target in `main_component` or a calibrated peer with
    /// `confusability >= self.min_conf`, evaluated in `O(C log C)` via sorted mean windowing.
    fn calibrated_items_with_refinement_targets(&self, skip_seed: &str) -> Vec<&'a str> {
        let mut sorted: Vec<(&'a str, Score)> =
            self.compared.iter().copied().map(|id| (id, score_of(&self.req.scores, id))).collect();
        sorted.sort_by(|a, b| a.1.mean.total_cmp(&b.1.mean).then_with(|| a.0.cmp(b.0)));

        let has_main = sorted.iter().any(|&(id, _)| self.history.in_main_component(id));
        // Pairwise `confusability` is bounded above by `0.5`, so when `min_conf > 0.5` only
        // island-stitching targets into `main_component` can yield a valid cluster.
        if self.min_conf > 0.5 {
            return if has_main {
                sorted
                    .into_iter()
                    .filter_map(|(id, _)| {
                        (id != skip_seed && !self.history.in_main_component(id)).then_some(id)
                    })
                    .collect()
            } else {
                Vec::new()
            };
        }

        let max_var = sorted.iter().map(|(_, s)| s.variance).fold(0.0_f64, f64::max);
        let z_thresh = if self.min_conf >= 0.5 {
            0.0
        } else if self.min_conf < 1e-12 {
            // `libm::erfc(z / sqrt(2)) == 0.0` for `z >= 28.0 * sqrt(2) ≈ 39.60`.
            40.0
        } else {
            (-inv_norm(self.min_conf)).max(0.0) + 1e-6
        };

        let mut valid = Vec::new();
        for (i, &(id, score_i)) in sorted.iter().enumerate() {
            if id == skip_seed {
                continue;
            }
            if has_main && !self.history.in_main_component(id) {
                valid.push(id);
                continue;
            }
            let sum_var = score_i.variance + max_var;
            let max_reach = if !sum_var.is_finite() {
                f64::INFINITY
            } else if z_thresh == 0.0 {
                f64::EPSILON * (1.0 + sum_var.sqrt())
            } else {
                z_thresh * sum_var.sqrt() + f64::EPSILON
            };
            let mut has_peer = false;
            for &(other_id, score_j) in sorted[..i].iter().rev() {
                if score_i.mean - score_j.mean > max_reach {
                    break;
                }
                if other_id != id && confusability(score_i, score_j) >= self.min_conf {
                    has_peer = true;
                    break;
                }
            }
            if !has_peer {
                for &(other_id, score_j) in &sorted[i + 1..] {
                    if score_j.mean - score_i.mean > max_reach {
                        break;
                    }
                    if other_id != id && confusability(score_i, score_j) >= self.min_conf {
                        has_peer = true;
                        break;
                    }
                }
            }
            if has_peer {
                valid.push(id);
            }
        }
        valid
    }

    fn pick_calibrated_confusable_opponents(
        &self,
        seed_id: &'a str,
        candidates: &[&'a str],
        needed: usize,
        rng: &mut ClusterRng,
    ) -> Vec<&'a str> {
        let limit = needed.min(candidates.len());
        if limit == 0 {
            return Vec::new();
        }
        let seed_score = score_of(&self.req.scores, seed_id);
        let recent_opps = self.history.recent_opponents_of(seed_id);
        let mut top: Vec<(f64, f64, &'a str)> = Vec::with_capacity(limit);

        for &cand in candidates {
            if cand == seed_id {
                continue;
            }
            let conf = confusability(seed_score, score_of(&self.req.scores, cand));
            if conf < self.min_conf {
                continue;
            }
            let freshness = if recent_opps.contains(cand) { 1.0 } else { FRESHNESS_MULTIPLIER };
            let sel_score = conf * freshness * self.familiarity.opponent_multiplier(cand);
            insert_top_k_desc(&mut top, limit, (sel_score, rng.next_f64(), cand));
        }
        top.into_iter().map(|(_, _, id)| id).collect()
    }

    fn select_calibrated_refinement_around_seed(
        &self,
        seed_id: &'a str,
        rng: &mut ClusterRng,
    ) -> SelectedCluster {
        let seed_score = score_of(&self.req.scores, seed_id);
        let main_opps: Vec<&'a str> = self
            .compared
            .iter()
            .copied()
            .filter(|&id| id != seed_id && self.history.in_main_component(id))
            .collect();

        // Disconnected island stitching: pair an island seed against spread anchors from `main_component`.
        if !self.history.in_main_component(seed_id) && !main_opps.is_empty() {
            let mut sorted_main = main_opps;
            sort_ids_asc_by_mean(&mut sorted_main, &self.req.scores);
            let mut anchors = pick_spread_quantile_bands(
                &sorted_main,
                self.n_need,
                &self.req.scores,
                self.history,
                self.familiarity,
                rng,
            );
            let mid = usize_to_f64(sorted_main.len().saturating_sub(1)) * 0.5;
            anchors.sort_by(|&(idx_a, id_a), &(idx_b, id_b)| {
                let ca = confusability(seed_score, score_of(&self.req.scores, id_a));
                let cb = confusability(seed_score, score_of(&self.req.scores, id_b));
                let da = (usize_to_f64(idx_a) - mid).abs();
                let db = (usize_to_f64(idx_b) - mid).abs();
                cb.total_cmp(&ca).then_with(|| da.total_cmp(&db)).then_with(|| id_a.cmp(id_b))
            });
            let mut priority_ids = Vec::with_capacity(1 + anchors.len());
            priority_ids.push(seed_id.to_owned());
            priority_ids.extend(anchors.into_iter().map(|(_, id)| id.to_owned()));
            return SelectedCluster::from_priority(priority_ids, &self.req.scores);
        }

        let opponents =
            self.pick_calibrated_confusable_opponents(seed_id, &self.compared, self.n_need, rng);
        if opponents.is_empty() && self.min_conf > 0.0 {
            return SelectedCluster::single(seed_id);
        }
        let mut priority_ids = Vec::with_capacity(1 + opponents.len());
        priority_ids.push(seed_id.to_owned());
        priority_ids.extend(opponents.into_iter().map(ToOwned::to_owned));
        SelectedCluster::from_priority(priority_ids, &self.req.scores)
    }

    fn select_with_explicit_seed_pool(
        &self,
        pool: &[String],
        rng: &mut ClusterRng,
    ) -> SelectedCluster {
        let pool_set: HashSet<&str> = pool.iter().map(String::as_str).collect();
        let eligible_pool: Vec<&'a str> =
            self.eligible.iter().copied().filter(|id| pool_set.contains(id)).collect();
        if eligible_pool.is_empty() {
            return SelectedCluster::empty(None);
        }

        let seed_id = if self.req.force_random_seed {
            eligible_pool[rng.next_index(eligible_pool.len())]
        } else {
            let mut best: Option<(f64, &'a str)> = None;
            for &id in &eligible_pool {
                let score = if self.history.is_compared(id) {
                    revisit_priority(id, &self.req.scores, self.history, self.familiarity, rng)
                } else {
                    // Uncompared items carry maximum cold-start variance, gently tilted toward
                    // higher familiarity when signals are present.
                    1.0 + 0.25 * self.familiarity.raw_score(id)
                        + REVISIT_WEIGHT_JITTER * rng.next_f64()
                };
                if best.is_none_or(|(b_score, _)| score.total_cmp(&b_score).is_gt()) {
                    best = Some((score, id));
                }
            }
            best.map_or(eligible_pool[0], |(_, id)| id)
        };

        if !self.history.is_compared(seed_id) && self.compared.len() >= self.n_need {
            return self.anchored_backlog_cluster(seed_id, rng);
        }

        if self.history.is_compared(seed_id) && self.compared.len() >= MIN_K {
            let base = self.select_calibrated_refinement_around_seed(seed_id, rng);
            if self.compared.len() > self.n_need || self.uncompared.is_empty() {
                return base;
            }
            let mut priority_ids = base.priority_ids;
            let remaining = (1 + self.n_need).saturating_sub(priority_ids.len());
            if remaining > 0 {
                let extra = self.pick_calibrated_confusable_opponents(
                    seed_id,
                    &self.uncompared,
                    remaining,
                    rng,
                );
                priority_ids.extend(extra.into_iter().map(ToOwned::to_owned));
            }
            if priority_ids.len() < MIN_K && self.min_conf > 0.0 {
                return SelectedCluster::single(seed_id);
            }
            return SelectedCluster::from_priority(priority_ids, &self.req.scores);
        }

        self.fill_bootstrap_opponents(seed_id, rng)
    }

    fn select_bootstrap_cluster(&self, rng: &mut ClusterRng) -> SelectedCluster {
        let seed_id = if self.req.force_random_seed {
            if self.req.unrestricted_random_seed || self.uncompared.is_empty() {
                self.eligible[rng.next_index(self.eligible.len())]
            } else {
                self.uncompared[rng.next_index(self.uncompared.len())]
            }
        } else if !self.uncompared.is_empty() {
            self.pick_uncompared_seed(false, rng)
        } else {
            pick_highest_revisit_priority(
                &self.compared,
                &self.req.scores,
                self.history,
                self.familiarity,
                rng,
            )
        };

        self.fill_bootstrap_opponents(seed_id, rng)
    }

    fn fill_bootstrap_opponents(&self, seed_id: &'a str, rng: &mut ClusterRng) -> SelectedCluster {
        let seed_score = score_of(&self.req.scores, seed_id);
        let seed_is_compared = self.history.is_compared(seed_id);
        let total_pool = self.compared.len().saturating_add(self.uncompared.len());
        let mut opponents: Vec<&'a str> = Vec::with_capacity(self.n_need.min(total_pool));

        // Include available compared items first so newly ranked items anchor to existing ones.
        let comp_limit = self.n_need.min(self.compared.len());
        let mut comp_cands: Vec<(f64, f64, &'a str)> = Vec::with_capacity(comp_limit);
        for &id in &self.compared {
            if id == seed_id {
                continue;
            }
            let conf = confusability(seed_score, score_of(&self.req.scores, id));
            if seed_is_compared && conf < self.min_conf {
                continue;
            }
            let score = conf * self.familiarity.opponent_multiplier(id);
            insert_top_k_desc(&mut comp_cands, comp_limit, (score, rng.next_f64(), id));
        }
        opponents.extend(comp_cands.into_iter().map(|(_, _, id)| id));

        let remaining = self.n_need.saturating_sub(opponents.len());
        let uncomp_limit = remaining.min(self.uncompared.len());
        if uncomp_limit > 0 {
            if self.familiarity.is_active() && !self.req.force_random_seed {
                let eligible_uncomp: Vec<&'a str> = self
                    .uncompared
                    .iter()
                    .copied()
                    .filter(|&id| {
                        id != seed_id
                            && confusability(seed_score, score_of(&self.req.scores, id))
                                >= self.min_conf
                    })
                    .collect();
                opponents.extend(sample_familiar_uncompared_without_replacement(
                    &eligible_uncomp,
                    uncomp_limit,
                    self.familiarity,
                    rng,
                ));
            } else {
                let mut uncomp_cands: Vec<(f64, f64, &'a str)> = Vec::with_capacity(uncomp_limit);
                for &id in &self.uncompared {
                    if id == seed_id {
                        continue;
                    }
                    let conf = confusability(seed_score, score_of(&self.req.scores, id));
                    if conf < self.min_conf {
                        continue;
                    }
                    insert_top_k_desc(&mut uncomp_cands, uncomp_limit, (conf, rng.next_f64(), id));
                }
                opponents.extend(uncomp_cands.into_iter().map(|(_, _, id)| id));
            }
        }

        if opponents.is_empty() && self.min_conf > 0.0 {
            return SelectedCluster::single(seed_id);
        }

        let mut priority_ids = Vec::with_capacity(1 + opponents.len());
        priority_ids.push(seed_id.to_owned());
        priority_ids.extend(opponents.into_iter().map(ToOwned::to_owned));
        SelectedCluster::from_priority(priority_ids, &self.req.scores)
    }
}

fn select_unfocused_cluster(
    req: &RankClusterRequest,
    min_conf: f64,
    history: &RankingHistory<'_>,
    familiarity: &FamiliarityModel<'_>,
    rng: &mut ClusterRng,
) -> SelectedCluster {
    let Some(planner) = UnfocusedPlanner::build(req, min_conf, history, familiarity) else {
        return SelectedCluster::empty(None);
    };
    planner.select(rng)
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::ranking::{
        FOCUSED_REFINE_EXTENSION_ROUNDS, FOCUSED_REFINE_MIN_EXTRA_ROUNDS, infer_scores,
    };

    fn s(v: &str) -> String {
        v.to_owned()
    }

    /// Builds a realistic calibrated baseline list of `n` ranked items (`r000` best .. `r{n-1}` worst)
    /// using overlapping k=5 local windows plus deterministic random k=5 cross-comparisons so every
    /// item sits in a single well-calibrated main component with realistic EP score spread.
    fn build_calibrated_ladder(n: usize) -> (Vec<String>, Vec<Vec<Vec<String>>>) {
        let items: Vec<String> = (0..n).map(|i| format!("r{i:03}")).collect();
        let mut orderings = Vec::new();
        // Local overlapping k=5 windows connect every adjacent neighborhood.
        for start in (0..n.saturating_sub(1)).step_by(2) {
            let end = (start + 5).min(n);
            if end - start >= 2 {
                let ord: Vec<Vec<String>> =
                    items[start..end].iter().map(|id| vec![id.clone()]).collect();
                orderings.push(ord);
            }
        }
        // Uniform random k=5 cross-comparisons give every item constant ~3 extra comparisons
        // regardless of list size N, producing a well-calibrated single main component.
        let mut rng = ClusterRng::from_seed(0xC0DE_5EED ^ u64::try_from(n).unwrap_or(0));
        let k = 5.min(n);
        let extra_rounds = (n * 3 / 5).max(6);
        for _ in 0..extra_rounds {
            let mut chosen: Vec<usize> = Vec::with_capacity(k);
            while chosen.len() < k {
                let idx = rng.next_index(n);
                if !chosen.contains(&idx) {
                    chosen.push(idx);
                }
            }
            chosen.sort_unstable();
            orderings.push(chosen.into_iter().map(|idx| vec![items[idx].clone()]).collect());
        }
        (items, orderings)
    }

    /// Builds a `true_rank` oracle consistent with the baseline EP ordering of `ranked`, inserting
    /// `focus_id` at `target_pos` (`0` = #1 best, `ranked.len()` = dead last).
    fn oracle_ranks_inserting(
        ranked: &[String],
        baseline_orderings: &[Vec<Vec<String>>],
        focus_id: &str,
        target_pos: usize,
    ) -> HashMap<String, usize> {
        let base_scores = infer_scores(ranked, baseline_orderings);
        let mut sorted: Vec<String> = ranked.to_vec();
        sorted.sort_by(|a, b| {
            base_scores[b].mean.total_cmp(&base_scores[a].mean).then_with(|| a.cmp(b))
        });
        let mut true_rank = HashMap::with_capacity(sorted.len() + 1);
        for (idx, id) in sorted.into_iter().enumerate() {
            let r = if idx < target_pos { idx } else { idx + 1 };
            true_rank.insert(id, r);
        }
        true_rank.insert(focus_id.to_owned(), target_pos);
        true_rank
    }

    /// Simulates a full focused-placement session against a noiseless oracle (`true_rank_map`,
    /// lower number = better). Optionally injects a deliberate mistake on `mistake_round`
    /// (reversing the oracle's ordering on that round).
    fn simulate_focused_session(
        items: &[String],
        initial_orderings: &[Vec<Vec<String>>],
        focus_id: &str,
        true_rank: &HashMap<String, usize>,
        max_k: usize,
        mistake_round: Option<usize>,
        seed: u64,
    ) -> (usize, Option<FocusedSettlementReason>, usize, Vec<Vec<Vec<String>>>) {
        simulate_focused_session_with_excluded(
            items,
            initial_orderings,
            focus_id,
            true_rank,
            max_k,
            mistake_round,
            &[],
            seed,
        )
    }

    #[expect(clippy::too_many_arguments)]
    fn simulate_focused_session_with_excluded(
        items: &[String],
        initial_orderings: &[Vec<Vec<String>>],
        focus_id: &str,
        true_rank: &HashMap<String, usize>,
        max_k: usize,
        mistake_round: Option<usize>,
        excluded_ids: &[String],
        seed: u64,
    ) -> (usize, Option<FocusedSettlementReason>, usize, Vec<Vec<Vec<String>>>) {
        let mut orderings = initial_orderings.to_vec();
        let mut rng = ClusterRng::from_seed(seed);
        let mut session_round = 0usize;
        let mut settlement_reason = None;

        for _ in 0..30 {
            let scores = infer_scores(items, &orderings);
            let req = RankClusterRequest {
                item_ids: items.to_vec(),
                scores,
                orderings: orderings.clone(),
                max_k,
                excluded_ids: excluded_ids.to_vec(),
                focused: Some(FocusedSessionContext {
                    focus_id: focus_id.to_owned(),
                    session_round,
                    ..Default::default()
                }),
                ..Default::default()
            };
            let sel = select_rank_cluster(&req, &mut rng);
            if sel.settlement_reason.is_some() || sel.ordered_ids.len() < MIN_K {
                settlement_reason = sel.settlement_reason;
                break;
            }
            for ex in excluded_ids {
                assert!(
                    !sel.ordered_ids.contains(ex),
                    "excluded item {ex} must never appear in cluster {:?}",
                    sel.ordered_ids
                );
            }
            let mut ranked = sel.ordered_ids;
            if mistake_round == Some(session_round) {
                ranked.sort_by(|a, b| true_rank[b].cmp(&true_rank[a]));
            } else {
                ranked.sort_by(|a, b| true_rank[a].cmp(&true_rank[b]));
            }
            orderings.push(ranked.into_iter().map(|id| vec![id]).collect());
            session_round += 1;
        }

        let final_scores = infer_scores(items, &orderings);
        let mut final_order: Vec<&String> = items.iter().collect();
        final_order.sort_by(|a, b| {
            final_scores[*b].mean.total_cmp(&final_scores[*a].mean).then_with(|| a.cmp(b))
        });
        let final_rank = final_order.iter().position(|id| id.as_str() == focus_id).unwrap();
        (session_round, settlement_reason, final_rank, orderings)
    }

    #[test]
    fn cold_start_focused_placement_ignores_unranked_gravity_well_and_spreads_wide() {
        let (ranked, orderings) = build_calibrated_ladder(30);
        let mut items = ranked.clone();
        for i in 0..100 {
            items.push(format!("u{i:03}"));
        }
        items.push(s("new_album"));

        let scores = infer_scores(&items, &orderings);
        let req = RankClusterRequest {
            item_ids: items,
            scores: scores.clone(),
            orderings,
            max_k: 5,
            focused: Some(FocusedSessionContext {
                focus_id: s("new_album"),
                session_round: 0,
                ..Default::default()
            }),
            ..Default::default()
        };
        let sel = select_rank_cluster_with_seed(&req, Some(42));
        assert_eq!(sel.settlement_reason, None);
        assert_eq!(sel.ordered_ids.len(), 5);
        assert_eq!(sel.priority_ids[0], "new_album");

        // Zero unranked opponents should be selected when >= 4 calibrated items exist.
        for id in &sel.priority_ids[1..] {
            assert!(id.starts_with('r'), "expected calibrated opponent, got unranked {id}");
        }

        // Verify wide spread across calibrated ladder (top quartile through bottom quartile).
        let mut cal_sorted = ranked;
        cal_sorted.sort_by(|a, b| scores[a].mean.total_cmp(&scores[b].mean).then_with(|| a.cmp(b)));
        let mut indices: Vec<usize> = sel.priority_ids[1..]
            .iter()
            .map(|id| cal_sorted.iter().position(|x| x == id).unwrap())
            .collect();
        indices.sort_unstable();
        assert!(
            indices[0] <= 8 && indices[3] >= 21,
            "expected wide cold-start quantile spread across 30 items, got indices {indices:?}"
        );
    }

    #[test]
    fn focused_simulation_converges_cleanly_on_n30_and_n100() {
        let cases = [
            (30usize, 5usize, 2usize),
            (30, 10, 2),
            (30, 15, 2),
            (30, 22, 2),
            (100, 15, 5),
            (100, 27, 5),
            (100, 50, 5),
            (100, 73, 5),
            (100, 85, 5),
        ];
        let mut total_rounds = 0usize;
        for (n, target_pos, max_err) in cases {
            let (ranked, orderings) = build_calibrated_ladder(n);
            let mut items = ranked.clone();
            items.push(s("focus"));
            let true_rank = oracle_ranks_inserting(&ranked, &orderings, "focus", target_pos);

            let (rounds, reason, final_rank, _) =
                simulate_focused_session(&items, &orderings, "focus", &true_rank, 5, None, 7);
            total_rounds += rounds;
            assert!(
                matches!(
                    reason,
                    Some(
                        FocusedSettlementReason::SettledLocal
                            | FocusedSettlementReason::NoConfusablePeers
                    )
                ),
                "N={n} target={target_pos}: unexpected reason={reason:?} rounds={rounds}"
            );
            assert!(
                (3..=8).contains(&rounds),
                "N={n} target={target_pos}: expected 3..=8 rounds, got {rounds}, final_rank={final_rank}, reason={reason:?}"
            );
            assert!(
                final_rank.abs_diff(target_pos) <= max_err,
                "N={n} target={target_pos}: final_rank={final_rank} drifted by more than {max_err} (rounds={rounds}, reason={reason:?})"
            );
        }
        // Average rounds across N=30 and N=100 interior targets stays comfortably in ~3-6 rounds.
        assert!(
            total_rounds <= cases.len() * 6,
            "average rounds too high: total={total_rounds} across {} cases",
            cases.len()
        );
    }

    #[test]
    fn focused_simulation_converges_for_k2_pairwise() {
        let (ranked, orderings) = build_calibrated_ladder(30);
        let mut items = ranked.clone();
        items.push(s("focus"));

        let target_pos = 8usize;
        let true_rank = oracle_ranks_inserting(&ranked, &orderings, "focus", target_pos);

        let (rounds, reason, final_rank, final_orderings) =
            simulate_focused_session(&items, &orderings, "focus", &true_rank, 2, None, 13);
        assert!(
            matches!(
                reason,
                Some(
                    FocusedSettlementReason::SettledLocal
                        | FocusedSettlementReason::NoConfusablePeers
                )
            ),
            "k=2 unexpected reason={reason:?} rounds={rounds}"
        );
        assert!(rounds <= 9, "k=2 took too many rounds: {rounds}");
        assert!(
            final_rank.abs_diff(target_pos) <= 3,
            "k=2 final_rank={final_rank} vs target={target_pos} rounds={rounds} reason={reason:?} ords={:?}",
            &final_orderings[orderings.len()..]
        );
    }

    #[test]
    fn focused_simulation_recovers_from_round1_mistake() {
        let (ranked, orderings) = build_calibrated_ladder(30);
        let mut items = ranked.clone();
        items.push(s("focus"));

        let target_pos = 8usize;
        let true_rank = oracle_ranks_inserting(&ranked, &orderings, "focus", target_pos);

        // Deliberate full inversion on round 0!
        let (rounds, reason, final_rank, _) =
            simulate_focused_session(&items, &orderings, "focus", &true_rank, 5, Some(0), 21);
        assert!(reason.is_some());
        assert!(rounds <= 10, "mistake recovery took {rounds} rounds");
        assert!(
            final_rank.abs_diff(target_pos) <= 4,
            "failed to recover from round-0 mistake: final_rank={final_rank}, target={target_pos}, rounds={rounds}, reason={reason:?}"
        );
    }

    #[test]
    fn focused_simulation_places_extreme_top_and_bottom() {
        for (target_pos, label) in [(0usize, "top"), (30usize, "bottom")] {
            let (ranked, orderings) = build_calibrated_ladder(30);
            let mut items = ranked.clone();
            items.push(s("focus"));
            let true_rank = oracle_ranks_inserting(&ranked, &orderings, "focus", target_pos);

            let (rounds, reason, final_rank, _) =
                simulate_focused_session(&items, &orderings, "focus", &true_rank, 5, None, 33);
            assert_eq!(
                reason,
                Some(FocusedSettlementReason::SettledExtreme),
                "{label}: expected SettledExtreme, got {reason:?} after {rounds} rounds (rank {final_rank})"
            );
            assert!(rounds <= 5, "{label}: expected <= 5 rounds, got {rounds}");
            assert_eq!(final_rank, target_pos, "{label}: expected exact extreme rank");
        }
    }

    #[test]
    fn focused_simulation_reranks_misplaced_existing_item() {
        let (ranked, mut orderings) = build_calibrated_ladder(30);
        // Existing item `misplaced` previously had a bad comparison against bottom items so it
        // starts near the bottom (rank >= 25, `total_prior_comparisons >= 1`); user now considers
        // it true rank 3!
        let focus_id = "misplaced";
        let mut items = ranked.clone();
        items.push(s(focus_id));
        orderings.push(vec![
            vec![s("r021")],
            vec![s("r023")],
            vec![s("r025")],
            vec![s("r027")],
            vec![s(focus_id)],
        ]);

        let initial_scores = infer_scores(&items, &orderings);
        let mut initial_order = items.clone();
        initial_order.sort_by(|a, b| {
            initial_scores[b].mean.total_cmp(&initial_scores[a].mean).then_with(|| a.cmp(b))
        });
        let initial_rank = initial_order.iter().position(|id| id == focus_id).unwrap();
        assert!(initial_rank >= 24, "expected misplaced item near bottom, got {initial_rank}");

        let mut true_rank = HashMap::new();
        for (idx, id) in ranked.iter().enumerate() {
            true_rank.insert(id.clone(), if idx < 3 { idx } else { idx + 1 });
        }
        true_rank.insert(s(focus_id), 3);

        let (rounds, reason, final_rank, _) =
            simulate_focused_session(&items, &orderings, focus_id, &true_rank, 5, None, 99);
        assert!(reason.is_some());
        assert!(rounds <= 10, "rerank took {rounds} rounds");
        assert!(
            final_rank <= 7,
            "expected misplaced item to climb from rank {initial_rank} into top neighborhood, got rank {final_rank} (rounds={rounds}, reason={reason:?})"
        );
    }

    #[test]
    fn keep_refining_extends_rounds_and_bypass_settlement_forces_cluster() {
        let (ranked, orderings) = build_calibrated_ladder(30);
        let mut items = ranked.clone();
        items.push(s("focus"));

        let target_pos = 14usize;
        let mut true_rank = HashMap::new();
        for (idx, id) in ranked.iter().enumerate() {
            true_rank.insert(id.clone(), if idx < target_pos { idx } else { idx + 1 });
        }
        true_rank.insert(s("focus"), target_pos);

        let (settled_round, reason, _, settled_orderings) =
            simulate_focused_session(&items, &orderings, "focus", &true_rank, 5, None, 7);
        assert!(reason.is_some());

        // Simulate "Keep Refining": extend cap and set `min_rounds_before_settle`.
        let scores = infer_scores(&items, &settled_orderings);
        let keep_req = RankClusterRequest {
            item_ids: items,
            scores,
            orderings: settled_orderings,
            max_k: 5,
            focused: Some(FocusedSessionContext {
                focus_id: s("focus"),
                session_round: settled_round,
                round_cap: focused_safety_round_cap(5) + FOCUSED_REFINE_EXTENSION_ROUNDS,
                min_rounds_before_settle: settled_round + FOCUSED_REFINE_MIN_EXTRA_ROUNDS,
                bypass_settlement: false,
                session_faced_ids: Vec::new(),
            }),
            ..Default::default()
        };
        let continued = select_rank_cluster_with_seed(&keep_req, Some(7));
        assert_eq!(continued.settlement_reason, None);
        assert!(continued.ordered_ids.len() >= MIN_K);

        // Even past safety cap with zero confusable peers, `bypass_settlement: true` returns a cluster.
        let extreme_scores = HashMap::from([
            (s("a"), Score { mean: 8.0, variance: 0.05 }),
            (s("b"), Score { mean: 0.0, variance: 0.05 }),
            (s("c"), Score { mean: -8.0, variance: 0.05 }),
        ]);
        let bypass_req = RankClusterRequest {
            item_ids: vec![s("a"), s("b"), s("c")],
            scores: extreme_scores,
            orderings: vec![vec![vec![s("a")], vec![s("b")], vec![s("c")]]],
            max_k: 3,
            focused: Some(FocusedSessionContext {
                focus_id: s("a"),
                session_round: 20,
                bypass_settlement: true,
                ..Default::default()
            }),
            ..Default::default()
        };
        let forced = select_rank_cluster_with_seed(&bypass_req, Some(5));
        assert_eq!(forced.settlement_reason, None);
        assert_eq!(forced.ordered_ids.len(), 3);
        assert_eq!(forced.priority_ids[0], "a");
    }

    #[test]
    fn unfocused_quality_and_priority_cadence_prevents_islands_and_favors_recent() {
        let (ranked, orderings) = build_calibrated_ladder(30);
        let mut items = ranked;
        let mut unranked = Vec::new();
        for i in 0..100 {
            let id = format!("u{i:03}");
            unranked.push(id.clone());
            items.push(id);
        }
        let recent_five: Vec<String> = unranked[..5].to_vec();
        let scores = infer_scores(&items, &orderings);

        // Quality scope: 2/3 pure calibrated, 1/3 backlog (1 unranked + 4 calibrated anchors).
        let mut rng = ClusterRng::from_seed(101);
        let mut quality_backlog_rounds = 0usize;
        let mut recent_hits = 0usize;
        for round_index in 0..30 {
            let req = RankClusterRequest {
                item_ids: items.clone(),
                scores: scores.clone(),
                orderings: orderings.clone(),
                max_k: 5,
                round_index,
                is_priority_scope: false,
                recent_uncompared_ids: recent_five.clone(),
                ..Default::default()
            };
            let sel = select_rank_cluster(&req, &mut rng);
            let unranked_in_cluster: Vec<&String> =
                sel.ordered_ids.iter().filter(|id| id.starts_with('u')).collect();
            if round_index % 3 == 2 {
                quality_backlog_rounds += 1;
                assert_eq!(sel.ordered_ids.len(), 5);
                assert_eq!(
                    unranked_in_cluster.len(),
                    1,
                    "backlog round must have exactly 1 unranked + 4 calibrated anchors"
                );
                assert!(sel.priority_ids[0].starts_with('u'));
                if recent_five.contains(unranked_in_cluster[0]) {
                    recent_hits += 1;
                }
            } else {
                assert!(
                    (MIN_K..=5).contains(&sel.ordered_ids.len()),
                    "calibrated round should return MIN_K..=5 items, got {}",
                    sel.ordered_ids.len()
                );
                assert_eq!(
                    unranked_in_cluster.len(),
                    0,
                    "quality calibrated round must contain 0 unranked items"
                );
            }
        }
        assert_eq!(quality_backlog_rounds, 10);
        assert!(
            recent_hits >= 5,
            "expected strong preference for recent uncompared, got {recent_hits}/10"
        );

        // Priority/Want scope: 2/3 backlog (1 unranked + 4 calibrated), 1/3 pure calibrated.
        let mut priority_backlog_rounds = 0usize;
        for round_index in 0..12 {
            let req = RankClusterRequest {
                item_ids: items.clone(),
                scores: scores.clone(),
                orderings: orderings.clone(),
                max_k: 5,
                round_index,
                is_priority_scope: true,
                recent_uncompared_ids: recent_five.clone(),
                ..Default::default()
            };
            let sel = select_rank_cluster(&req, &mut rng);
            let unranked_count = sel.ordered_ids.iter().filter(|id| id.starts_with('u')).count();
            if round_index % 3 == 2 {
                assert!((MIN_K..=5).contains(&sel.ordered_ids.len()));
                assert_eq!(unranked_count, 0);
            } else {
                priority_backlog_rounds += 1;
                assert_eq!(sel.ordered_ids.len(), 5);
                assert_eq!(unranked_count, 1);
            }
        }
        assert_eq!(priority_backlog_rounds, 8);
    }

    #[test]
    fn unfocused_stitches_disconnected_island_into_main_component() {
        let (ranked, mut orderings) = build_calibrated_ladder(20);
        let mut items = ranked;
        items.push(s("island_a"));
        items.push(s("island_b"));
        // Separate tiny disconnected island!
        orderings.push(vec![vec![s("island_a")], vec![s("island_b")]]);

        let scores = infer_scores(&items, &orderings);
        let req = RankClusterRequest {
            item_ids: items,
            scores,
            orderings,
            max_k: 5,
            round_index: 0,
            ..Default::default()
        };
        let sel = select_rank_cluster_with_seed(&req, Some(17));
        assert_eq!(sel.ordered_ids.len(), 5);
        assert!(
            sel.priority_ids[0].starts_with("island_"),
            "expected island item to win revisit priority, got {}",
            sel.priority_ids[0]
        );
        for opp in &sel.priority_ids[1..] {
            assert!(
                opp.starts_with('r'),
                "expected island seed to be stitched against main-component anchors, got {opp}"
            );
        }
    }

    #[test]
    fn unfocused_prioritizes_high_disagreement_item_over_clean_item_with_same_variance() {
        let items = vec![s("top"), s("mid"), s("bot"), s("clean_a"), s("clean_b")];
        let mut orderings = Vec::new();
        // Both groups connected into a single main component so island bonus is 0 for all.
        orderings.push(vec![vec![s("mid")], vec![s("clean_a")]]);
        for _ in 0..3 {
            orderings.push(vec![vec![s("top")], vec![s("mid")], vec![s("bot")]]);
            orderings.push(vec![vec![s("clean_a")], vec![s("clean_b")]]);
        }
        // Contradictory upset between top and bot.
        orderings.push(vec![vec![s("bot")], vec![s("top")]]);

        // Give EVERY item the exact same variance so variance alone cannot distinguish them!
        let scores = HashMap::from([
            (s("top"), Score { mean: 1.5, variance: 0.25 }),
            (s("mid"), Score { mean: 0.0, variance: 0.25 }),
            (s("bot"), Score { mean: -1.5, variance: 0.25 }),
            (s("clean_a"), Score { mean: 0.2, variance: 0.25 }),
            (s("clean_b"), Score { mean: -0.2, variance: 0.25 }),
        ]);

        let mut rng = ClusterRng::from_seed(55);
        for _ in 0..20 {
            let req = RankClusterRequest {
                item_ids: items.clone(),
                scores: scores.clone(),
                orderings: orderings.clone(),
                max_k: 3,
                round_index: 0,
                min_confusability: 0.0,
                ..Default::default()
            };
            let sel = select_rank_cluster(&req, &mut rng);
            assert!(
                sel.priority_ids[0] == "top" || sel.priority_ids[0] == "bot",
                "expected high-disagreement item ('top' or 'bot'), got {}",
                sel.priority_ids[0]
            );
        }
    }

    #[test]
    fn select_rank_cluster_with_seed_is_deterministic() {
        let (items, orderings) = build_calibrated_ladder(12);
        let scores = infer_scores(&items, &orderings);
        let req = RankClusterRequest {
            item_ids: items,
            scores,
            orderings,
            max_k: 4,
            force_random_seed: true,
            ..Default::default()
        };

        let a = select_rank_cluster_with_seed(&req, Some(42));
        let b = select_rank_cluster_with_seed(&req, Some(42));
        let mut rng = ClusterRng::from_seed(42);
        let expected = select_rank_cluster(&req, &mut rng);
        assert_eq!(a, b);
        assert_eq!(a, expected);

        let unseeded = select_rank_cluster_with_seed(&req, None);
        assert!((MIN_K..=4).contains(&unseeded.ordered_ids.len()));
    }

    #[test]
    fn unfocused_refinement_skips_isolated_extreme_seed_when_confusable_peers_exist() {
        let items: Vec<String> =
            ["outlier", "mid_a", "mid_b", "mid_c"].into_iter().map(s).collect();
        // `outlier` is very stale (early comparison) and far separated (mean +6.0, var 0.05),
        // while `mid_a`, `mid_b`, `mid_c` remain closely confusable near 0.0.
        let orderings = vec![
            vec![vec![s("outlier")], vec![s("mid_a")]],
            vec![vec![s("mid_a")], vec![s("mid_b")]],
            vec![vec![s("mid_b")], vec![s("mid_c")]],
            vec![vec![s("mid_c")], vec![s("mid_a")]],
        ];
        let scores = HashMap::from([
            (s("outlier"), Score { mean: 6.0, variance: 0.05 }),
            (s("mid_a"), Score { mean: 0.05, variance: 0.2 }),
            (s("mid_b"), Score { mean: 0.0, variance: 0.2 }),
            (s("mid_c"), Score { mean: -0.05, variance: 0.2 }),
        ]);

        // Both deterministic revisit-priority and random seeding across 50 seeds must pick a
        // confusable interior cluster instead of falsely settling on the isolated `outlier`.
        for force_random_seed in [false, true] {
            let req = RankClusterRequest {
                item_ids: items.clone(),
                scores: scores.clone(),
                orderings: orderings.clone(),
                max_k: 3,
                force_random_seed,
                ..Default::default()
            };
            for seed in 0..50u64 {
                let sel = select_rank_cluster_with_seed(&req, Some(seed));
                assert!(
                    sel.ordered_ids.len() >= MIN_K,
                    "force_random={force_random_seed} seed={seed} falsely settled: {sel:?}"
                );
                assert!(
                    !sel.ordered_ids.contains(&s("outlier")),
                    "isolated outlier should not be paired when conf < min_conf"
                );
            }
        }

        // When ALL items are mutually separated below `min_conf`, unfocused refinement still settles.
        let all_separated_scores = HashMap::from([
            (s("outlier"), Score { mean: 6.0, variance: 0.05 }),
            (s("mid_a"), Score { mean: 2.0, variance: 0.05 }),
            (s("mid_b"), Score { mean: -2.0, variance: 0.05 }),
            (s("mid_c"), Score { mean: -6.0, variance: 0.05 }),
        ]);
        let settled = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items.clone(),
                scores: all_separated_scores,
                orderings: orderings.clone(),
                max_k: 3,
                force_random_seed: true,
                ..Default::default()
            },
            Some(7),
        );
        assert!(settled.ordered_ids.len() < MIN_K);

        // Extreme tiny `min_conf = 1e-15` still finds a pair at `z = 7.5` (beyond `inv_norm`'s
        // `1e-12` clamp) when an isolated extreme is sampled first.
        let tiny_conf_scores = HashMap::from([
            (s("outlier"), Score { mean: 100.0, variance: 0.5 }),
            (s("mid_a"), Score { mean: 7.5, variance: 0.5 }),
            (s("mid_b"), Score { mean: 0.0, variance: 0.5 }),
            (s("mid_c"), Score { mean: -100.0, variance: 0.5 }),
        ]);
        let tiny_conf_sel = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items.clone(),
                scores: tiny_conf_scores,
                orderings: orderings.clone(),
                max_k: 2,
                min_confusability: 1e-15,
                force_random_seed: false,
                ..Default::default()
            },
            Some(1),
        );
        assert_eq!(tiny_conf_sel.ordered_ids.len(), 2);
        assert!(tiny_conf_sel.ordered_ids.contains(&s("mid_a")));
        assert!(tiny_conf_sel.ordered_ids.contains(&s("mid_b")));

        // `min_conf = 0.6` with tied means and `f64::MAX` variance settles cleanly without NaN or
        // quadratic blowup.
        let huge_var_scores: HashMap<String, Score> =
            items.iter().map(|id| (id.clone(), Score { mean: 0.0, variance: f64::MAX })).collect();
        let impossible_conf = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items,
                scores: huge_var_scores,
                orderings,
                max_k: 3,
                min_confusability: 0.6,
                force_random_seed: true,
                ..Default::default()
            },
            Some(3),
        );
        assert!(impossible_conf.ordered_ids.len() < MIN_K);
    }

    #[test]
    fn safety_cap_insufficient_items_and_tiny_list_fallback_behave_cleanly() {
        assert_eq!(focused_safety_round_cap(1), 14);
        assert_eq!(focused_safety_round_cap(2), 14);
        assert_eq!(focused_safety_round_cap(3), 12);
        assert_eq!(focused_safety_round_cap(4), 10);
        assert_eq!(focused_safety_round_cap(5), 10);

        // Missing focus_id -> InsufficientItems.
        let missing = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: vec![s("a"), s("b")],
                focused: Some(FocusedSessionContext {
                    focus_id: s("missing"),
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(1),
        );
        assert_eq!(missing.ordered_ids, Vec::<String>::new());
        assert_eq!(missing.settlement_reason, Some(FocusedSettlementReason::InsufficientItems));

        // Single-item list -> InsufficientItems.
        let single = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: vec![s("a")],
                focused: Some(FocusedSessionContext { focus_id: s("a"), ..Default::default() }),
                ..Default::default()
            },
            Some(1),
        );
        assert_eq!(single.ordered_ids, Vec::<String>::new());
        assert_eq!(single.settlement_reason, Some(FocusedSettlementReason::InsufficientItems));

        // Brand-new list with only 1 calibrated item and 5 uncompared items -> fallback supplements
        // with uncompared items so focus still gets a full cluster.
        let items: Vec<String> = (0..6).map(|i| format!("x{i}")).collect();
        let orderings = vec![vec![vec![s("x0")], vec![s("x1")]]];
        let scores = infer_scores(&items, &orderings);
        let fallback = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items,
                scores,
                orderings,
                max_k: 5,
                focused: Some(FocusedSessionContext {
                    focus_id: s("x2"),
                    session_round: 0,
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(11),
        );
        assert_eq!(fallback.settlement_reason, None);
        assert_eq!(fallback.ordered_ids.len(), 5);
        assert_eq!(fallback.priority_ids[0], "x2");
        assert!(fallback.ordered_ids.contains(&s("x0")));
        assert!(fallback.ordered_ids.contains(&s("x1")));
    }

    #[test]
    fn unfocused_freshness_multiplier_prefers_unfaced_peer_over_recent_peer() {
        let items = vec![s("seed"), s("recent_opp"), s("fresh_opp"), s("anchor")];
        // `seed` just faced `recent_opp`; `fresh_opp` has only faced `anchor`.
        let orderings = vec![
            vec![vec![s("fresh_opp")], vec![s("anchor")]],
            vec![vec![s("seed")], vec![s("recent_opp")]],
            vec![vec![s("recent_opp")], vec![s("anchor")]],
        ];
        // Identical scores for `recent_opp` and `fresh_opp` so confusability is identical!
        let scores = HashMap::from([
            (s("seed"), Score { mean: 0.0, variance: 0.4 }),
            (s("recent_opp"), Score { mean: 0.1, variance: 0.3 }),
            (s("fresh_opp"), Score { mean: 0.1, variance: 0.3 }),
            (s("anchor"), Score { mean: -2.0, variance: 0.2 }),
        ]);

        let mut rng = ClusterRng::from_seed(77);
        for _ in 0..20 {
            let req = RankClusterRequest {
                item_ids: items.clone(),
                scores: scores.clone(),
                orderings: orderings.clone(),
                max_k: 2,
                seed_pool: Some(vec![s("seed")]),
                ..Default::default()
            };
            let sel = select_rank_cluster(&req, &mut rng);
            assert_eq!(sel.priority_ids, vec![s("seed"), s("fresh_opp")]);
        }
    }

    #[test]
    fn explicit_seed_pool_pairs_uncompared_seed_with_spread_calibrated_anchors() {
        let (ranked, orderings) = build_calibrated_ladder(20);
        let mut items = ranked;
        items.push(s("recent_uncompared"));
        items.push(s("other_uncompared"));
        let scores = infer_scores(&items, &orderings);

        let sel = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items,
                scores,
                orderings,
                max_k: 5,
                seed_pool: Some(vec![s("recent_uncompared")]),
                ..Default::default()
            },
            Some(9),
        );
        assert_eq!(sel.ordered_ids.len(), 5);
        assert_eq!(sel.priority_ids[0], "recent_uncompared");
        for opp in &sel.priority_ids[1..] {
            assert!(opp.starts_with('r'), "expected calibrated anchor, got {opp}");
        }
    }

    #[test]
    fn focused_round0_tie_brackets_focus_instead_of_shooting_into_open_tail() {
        let (ranked, mut orderings) = build_calibrated_ladder(30);
        let mut items = ranked;
        items.push(s("focus"));

        // Round 0: focus ties r012 and beats r018, r024, r028 (0 losses, 1 tie, 3 wins).
        orderings.push(vec![
            vec![s("focus"), s("r012")],
            vec![s("r018")],
            vec![s("r024")],
            vec![s("r028")],
        ]);
        let scores = infer_scores(&items, &orderings);
        let sel = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items,
                scores,
                orderings,
                max_k: 5,
                focused: Some(FocusedSessionContext {
                    focus_id: s("focus"),
                    session_round: 1,
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(19),
        );
        assert_eq!(sel.settlement_reason, None);
        assert_eq!(sel.ordered_ids.len(), 5);
        // Because the tie already bracketed focus around r012, Round 1 should refine locally
        // around r012 instead of jumping to #1 (`r000`).
        assert!(
            !sel.ordered_ids.contains(&s("r000")),
            "expected local bracketing after Round 0 tie, but picked #1 extreme: {:?}",
            sel.ordered_ids
        );
    }

    #[test]
    fn focused_k2_on_n100_bisects_open_tail_and_converges_for_interior_extremes_and_rerank() {
        let (ranked, orderings) = build_calibrated_ladder(100);
        let base_scores = infer_scores(&ranked, &orderings);
        let mut sorted_desc = ranked.clone();
        sorted_desc.sort_by(|a, b| {
            base_scores[b].mean.total_cmp(&base_scores[a].mean).then_with(|| a.cmp(b))
        });

        // Verify Round 1 open-tail bisection for k=2: after beating median (#50), next opponent
        // must bisect the upper open tail (~#25), NOT jump directly to #1.
        {
            let mut items = ranked.clone();
            items.push(s("focus"));
            let mut ords = orderings.clone();
            ords.push(vec![vec![s("focus")], vec![sorted_desc[50].clone()]]);
            let scores = infer_scores(&items, &ords);
            let sel = select_rank_cluster_with_seed(
                &RankClusterRequest {
                    item_ids: items,
                    scores,
                    orderings: ords,
                    max_k: 2,
                    focused: Some(FocusedSessionContext {
                        focus_id: s("focus"),
                        session_round: 1,
                        ..Default::default()
                    }),
                    ..Default::default()
                },
                Some(5),
            );
            assert_eq!(sel.settlement_reason, None);
            assert_eq!(sel.priority_ids.len(), 2);
            let opp_rank = sorted_desc.iter().position(|id| id == &sel.priority_ids[1]).unwrap();
            assert!(
                (18..=32).contains(&opp_rank),
                "expected k=2 open-tail bisection near rank 25, got rank {opp_rank}"
            );
        }

        // Interior targets: #5 (idx 4) and #40 (idx 39).
        for (target_pos, max_err) in [(4usize, 5usize), (39, 8)] {
            let mut items = ranked.clone();
            items.push(s("focus"));
            let true_rank = oracle_ranks_inserting(&ranked, &orderings, "focus", target_pos);
            let (rounds, reason, final_rank, _) =
                simulate_focused_session(&items, &orderings, "focus", &true_rank, 2, None, 29);
            assert!(
                matches!(
                    reason,
                    Some(
                        FocusedSettlementReason::SettledLocal
                            | FocusedSettlementReason::NoConfusablePeers
                    )
                ),
                "k=2 N=100 target={target_pos}: unexpected reason={reason:?} rounds={rounds}"
            );
            assert!(
                rounds <= focused_safety_round_cap(2),
                "k=2 N=100 target={target_pos}: took {rounds} rounds"
            );
            assert!(
                final_rank.abs_diff(target_pos) <= max_err,
                "k=2 N=100 target={target_pos}: final_rank={final_rank} (rounds={rounds}, reason={reason:?})"
            );
        }

        // Extremes: #1 (idx 0) and #100 (idx 100).
        for (target_pos, label) in [(0usize, "top"), (100usize, "bottom")] {
            let mut items = ranked.clone();
            items.push(s("focus"));
            let true_rank = oracle_ranks_inserting(&ranked, &orderings, "focus", target_pos);
            let (rounds, reason, final_rank, _) =
                simulate_focused_session(&items, &orderings, "focus", &true_rank, 2, None, 31);
            assert!(
                matches!(
                    reason,
                    Some(
                        FocusedSettlementReason::SettledExtreme
                            | FocusedSettlementReason::NoConfusablePeers
                    )
                ),
                "k=2 N=100 {label}: unexpected reason={reason:?} rounds={rounds} final_rank={final_rank}"
            );
            assert!(rounds <= focused_safety_round_cap(2));
            assert!(
                final_rank.abs_diff(target_pos) <= 2,
                "k=2 N=100 {label}: final_rank={final_rank} vs target={target_pos}"
            );
        }

        // Misplaced existing item re-rank on N=100 at k=2.
        let focus_id = "misplaced_n100";
        let mut items = ranked.clone();
        items.push(s(focus_id));
        let mut rerank_orderings = orderings.clone();
        rerank_orderings.push(vec![vec![sorted_desc[88].clone()], vec![s(focus_id)]]);
        rerank_orderings.push(vec![vec![sorted_desc[92].clone()], vec![s(focus_id)]]);
        let true_rank = oracle_ranks_inserting(&ranked, &orderings, focus_id, 6);
        let (rounds, reason, final_rank, _) =
            simulate_focused_session(&items, &rerank_orderings, focus_id, &true_rank, 2, None, 37);
        assert!(reason.is_some());
        assert!(rounds <= focused_safety_round_cap(2));
        assert!(
            final_rank <= 20,
            "k=2 N=100 misplaced item failed to climb into top band: final_rank={final_rank} (rounds={rounds}, reason={reason:?})"
        );
    }

    #[test]
    fn focused_k3_and_k9_converge_cleanly() {
        let (ranked, orderings) = build_calibrated_ladder(50);

        for (max_k, target_pos, max_rounds, max_err) in
            [(3usize, 10usize, 10usize, 4usize), (3, 0, 8, 1), (9, 15, 6, 4), (9, 50, 5, 1)]
        {
            let mut items = ranked.clone();
            items.push(s("focus"));
            let true_rank = oracle_ranks_inserting(&ranked, &orderings, "focus", target_pos);
            let (rounds, reason, final_rank, final_ords) =
                simulate_focused_session(&items, &orderings, "focus", &true_rank, max_k, None, 43);
            assert!(reason.is_some(), "k={max_k} target={target_pos} failed to settle");
            assert!(
                rounds <= max_rounds,
                "k={max_k} target={target_pos}: expected <= {max_rounds} rounds, got {rounds}"
            );
            assert!(
                final_rank.abs_diff(target_pos) <= max_err,
                "k={max_k} target={target_pos}: final_rank={final_rank} (rounds={rounds}, reason={reason:?})"
            );
            // Round 0 must use the full requested cluster width `max_k`.
            assert_eq!(final_ords[orderings.len()].len(), max_k);
        }
    }

    #[test]
    fn focused_mode_handles_excluded_top_and_excluded_local_neighbors_without_deadlock() {
        let (ranked, orderings) = build_calibrated_ladder(30);
        let base_scores = infer_scores(&ranked, &orderings);
        let mut sorted_desc = ranked.clone();
        sorted_desc.sort_by(|a, b| {
            base_scores[b].mean.total_cmp(&base_scores[a].mean).then_with(|| a.cmp(b))
        });

        // Case 1: #1 is excluded; focus is better than every non-excluded item -> must settle
        // cleanly as `SettledExtreme` instead of deadlocking forever in `UnbracketedUp`.
        {
            let mut items = ranked.clone();
            items.push(s("focus"));
            let excluded = vec![sorted_desc[0].clone()];
            let true_rank = oracle_ranks_inserting(&ranked, &orderings, "focus", 0);
            let (rounds, reason, _, _) = simulate_focused_session_with_excluded(
                &items, &orderings, "focus", &true_rank, 5, None, &excluded, 51,
            );
            assert_eq!(
                reason,
                Some(FocusedSettlementReason::SettledExtreme),
                "expected SettledExtreme when #1 is excluded, got {reason:?} after {rounds} rounds"
            );
            assert!(rounds <= 6, "took {rounds} rounds with excluded #1");
        }

        // Case 2: immediate local neighbors around rank 10 (#9, #10, #11) are excluded -> must
        // settle cleanly as `SettledLocal` (or `NoConfusablePeers`) without deadlocking.
        {
            let mut items = ranked.clone();
            items.push(s("focus"));
            let excluded =
                vec![sorted_desc[8].clone(), sorted_desc[9].clone(), sorted_desc[10].clone()];
            let true_rank = oracle_ranks_inserting(&ranked, &orderings, "focus", 10);
            let (rounds, reason, final_rank, _) = simulate_focused_session_with_excluded(
                &items, &orderings, "focus", &true_rank, 5, None, &excluded, 53,
            );
            assert!(
                matches!(
                    reason,
                    Some(
                        FocusedSettlementReason::SettledLocal
                            | FocusedSettlementReason::NoConfusablePeers
                    )
                ),
                "expected local settlement with excluded neighbors, got {reason:?} after {rounds} rounds"
            );
            assert!(rounds <= 8);
            assert!(final_rank.abs_diff(10) <= 4);
        }

        // Case 3: covered-retry puts already-faced #1 into `excluded_ids` -> `active_cal` keeps
        // already-faced items so `SettledExtreme` still recognizes `beat_top`!
        {
            let mut items = ranked;
            items.push(s("focus"));
            let mut ords = orderings;
            ords.push(vec![vec![s("focus")], vec![sorted_desc[15].clone()]]);
            ords.push(vec![vec![s("focus")], vec![sorted_desc[5].clone()]]);
            ords.push(vec![vec![s("focus")], vec![sorted_desc[1].clone()]]);
            ords.push(vec![vec![s("focus")], vec![sorted_desc[0].clone()]]);
            let mut scores = infer_scores(&items, &ords);
            // Force focus strictly above #1 to test `at_confirmed_extreme` directly.
            let top_mean = scores[&sorted_desc[0]].mean;
            scores.insert(s("focus"), Score { mean: top_mean + 0.5, variance: 0.2 });

            let sel = select_rank_cluster_with_seed(
                &RankClusterRequest {
                    item_ids: items,
                    scores,
                    orderings: ords,
                    max_k: 2,
                    excluded_ids: vec![sorted_desc[0].clone()],
                    focused: Some(FocusedSessionContext {
                        focus_id: s("focus"),
                        session_round: 4,
                        ..Default::default()
                    }),
                    ..Default::default()
                },
                Some(59),
            );
            assert_eq!(sel.settlement_reason, Some(FocusedSettlementReason::SettledExtreme));
        }
    }

    #[test]
    fn focused_k2_beating_top_while_still_ranked_second_does_not_fire_settled_local() {
        let items: Vec<String> = (0..10).map(|i| format!("r{i:02}")).collect();
        let mut all_items = items.clone();
        all_items.push(s("focus"));

        // Baseline comparisons putting all r00..r09 in one connected component.
        let mut orderings: Vec<Vec<Vec<String>>> = vec![
            vec![vec![s("r00")], vec![s("r01")], vec![s("r02")], vec![s("r03")], vec![s("r04")]],
            vec![vec![s("r04")], vec![s("r05")], vec![s("r06")], vec![s("r07")], vec![s("r08")]],
            vec![vec![s("r08")], vec![s("r09")]],
        ];
        // Undefeated k=2 session: focus beat r05, r02, and r00 (#1) — 3 wins, 0 losses, 0 ties!
        orderings.push(vec![vec![s("focus")], vec![s("r05")]]);
        orderings.push(vec![vec![s("focus")], vec![s("r02")]]);
        orderings.push(vec![vec![s("focus")], vec![s("r00")]]);

        // EP still ranks focus at #2 (below r00, above r01), with r00 and r01 confusable with focus.
        let mut scores = HashMap::new();
        for (i, id) in items.iter().enumerate() {
            let mean = 2.0 - 0.4 * usize_to_f64(i);
            scores.insert(id.clone(), Score { mean, variance: 0.25 });
        }
        scores.insert(s("focus"), Score { mean: 1.85, variance: 0.25 });

        let sel = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: all_items.clone(),
                scores: scores.clone(),
                orderings: orderings.clone(),
                max_k: 2,
                focused: Some(FocusedSessionContext {
                    focus_id: s("focus"),
                    session_round: 3,
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(61),
        );
        assert_ne!(
            sel.settlement_reason,
            Some(FocusedSettlementReason::SettledLocal),
            "undefeated focus beating #1 while ranked #2 must not fire SettledLocal"
        );
        assert_eq!(sel.settlement_reason, None);
        assert_eq!(sel.priority_ids, vec![s("focus"), s("r01")]);

        // Mirror case: winless focus lost to #N (r09) while EP still ranks focus at #(N-1).
        let mut loss_orderings = orderings[..3].to_vec();
        loss_orderings.push(vec![vec![s("r05")], vec![s("focus")]]);
        loss_orderings.push(vec![vec![s("r07")], vec![s("focus")]]);
        loss_orderings.push(vec![vec![s("r09")], vec![s("focus")]]);
        scores.insert(s("focus"), Score { mean: -1.45, variance: 0.25 });
        let loss_sel = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: all_items,
                scores,
                orderings: loss_orderings,
                max_k: 2,
                focused: Some(FocusedSessionContext {
                    focus_id: s("focus"),
                    session_round: 3,
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(61),
        );
        assert_ne!(loss_sel.settlement_reason, Some(FocusedSettlementReason::SettledLocal));
        assert_eq!(loss_sel.settlement_reason, None);
        assert_eq!(loss_sel.priority_ids, vec![s("focus"), s("r08")]);
    }

    #[test]
    fn keep_refining_works_when_avail_cal_exhausted_on_n5_k5_and_at_round_zero() {
        // N = 5, k = 5: Round 0 already faced all 4 opponents, and scores are strongly separated
        // (zero confusable peers). Keep Refining (`min_rounds_before_settle > session_round`,
        // `bypass_settlement = false`) must still return a full 5-item cluster.
        let items = vec![s("f"), s("a"), s("b"), s("c"), s("d")];
        let orderings =
            vec![vec![vec![s("f")], vec![s("a")], vec![s("b")], vec![s("c")], vec![s("d")]]];
        let scores = HashMap::from([
            (s("f"), Score { mean: 8.0, variance: 0.05 }),
            (s("a"), Score { mean: 2.0, variance: 0.05 }),
            (s("b"), Score { mean: 0.0, variance: 0.05 }),
            (s("c"), Score { mean: -2.0, variance: 0.05 }),
            (s("d"), Score { mean: -6.0, variance: 0.05 }),
        ]);

        let keep_n5 = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items.clone(),
                scores: scores.clone(),
                orderings: orderings.clone(),
                max_k: 5,
                focused: Some(FocusedSessionContext {
                    focus_id: s("f"),
                    session_round: 1,
                    round_cap: 15,
                    min_rounds_before_settle: 3,
                    bypass_settlement: false,
                    session_faced_ids: Vec::new(),
                }),
                ..Default::default()
            },
            Some(71),
        );
        assert_eq!(keep_n5.settlement_reason, None);
        assert_eq!(keep_n5.ordered_ids.len(), 5);
        assert_eq!(keep_n5.priority_ids[0], "f");

        // Also at `session_round == 0` with `min_rounds_before_settle > 0` and `bypass_settlement = false`
        // (re-rank with 0 confusable peers): must produce a full cluster rather than NoConfusablePeers.
        let keep_round0 = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items,
                scores,
                orderings,
                max_k: 5,
                focused: Some(FocusedSessionContext {
                    focus_id: s("f"),
                    session_round: 0,
                    round_cap: 10,
                    min_rounds_before_settle: 2,
                    bypass_settlement: false,
                    session_faced_ids: Vec::new(),
                }),
                ..Default::default()
            },
            Some(73),
        );
        assert_eq!(keep_round0.settlement_reason, None);
        assert_eq!(keep_round0.ordered_ids.len(), 5);
        assert_eq!(keep_round0.priority_ids[0], "f");

        // Small calibrated subset (< n_need) where all opponents are in `session_faced_ids` still
        // refills calibrated + uncompared opponents during Keep Refining.
        let tiny_items = vec![s("f"), s("c1"), s("c2"), s("u1"), s("u2")];
        let tiny_orderings = vec![vec![vec![s("f")], vec![s("c1")], vec![s("c2")]]];
        let tiny_scores = HashMap::from([
            (s("f"), Score { mean: 6.0, variance: 0.05 }),
            (s("c1"), Score { mean: 0.0, variance: 0.05 }),
            (s("c2"), Score { mean: -6.0, variance: 0.05 }),
            (s("u1"), Score::default()),
            (s("u2"), Score::default()),
        ]);
        let keep_tiny = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: tiny_items,
                scores: tiny_scores,
                orderings: tiny_orderings,
                max_k: 5,
                focused: Some(FocusedSessionContext {
                    focus_id: s("f"),
                    session_round: 1,
                    round_cap: 10,
                    min_rounds_before_settle: 3,
                    bypass_settlement: false,
                    session_faced_ids: vec![s("c1"), s("c2"), s("u1"), s("u2")],
                }),
                ..Default::default()
            },
            Some(79),
        );
        assert_eq!(keep_tiny.settlement_reason, None);
        assert_eq!(keep_tiny.ordered_ids.len(), 5);
        assert_eq!(keep_tiny.priority_ids[0], "f");
    }

    #[test]
    fn unfocused_escapes_post_bootstrap_trap_for_compared_4_and_5() {
        // Case 1: compared.len() == 4 (< cap = 5, == n_need = 4) + 100 uncompared items.
        // Must fill all 5 slots (1 uncompared + 4 calibrated anchors) even on non-backlog round 0
        // and under `force_random_seed = true, unrestricted_random_seed = true`.
        {
            let mut items: Vec<String> = (0..4).map(|i| format!("c{i}")).collect();
            for i in 0..100 {
                items.push(format!("u{i:03}"));
            }
            let orderings = vec![vec![vec![s("c0")], vec![s("c1")], vec![s("c2")], vec![s("c3")]]];
            let scores = infer_scores(&items, &orderings);

            for (force, unrestricted) in [(false, false), (true, true)] {
                let sel = select_rank_cluster_with_seed(
                    &RankClusterRequest {
                        item_ids: items.clone(),
                        scores: scores.clone(),
                        orderings: orderings.clone(),
                        max_k: 5,
                        round_index: 0,
                        force_random_seed: force,
                        unrestricted_random_seed: unrestricted,
                        ..Default::default()
                    },
                    Some(83),
                );
                assert_eq!(sel.ordered_ids.len(), 5);
                assert!(sel.priority_ids[0].starts_with('u'));
                assert_eq!(sel.ordered_ids.iter().filter(|id| id.starts_with('c')).count(), 4);
            }
        }

        // Case 2: compared.len() == 5 (== cap) + 100 uncompared items right after Round 0.
        // With `force_random_seed = true, unrestricted_random_seed = true`, must pick an
        // uncompared seed anchored against 4 calibrated items (never repeating the same 5 or
        // forming a disconnected island).
        {
            let mut items: Vec<String> = (0..5).map(|i| format!("c{i}")).collect();
            for i in 0..100 {
                items.push(format!("u{i:03}"));
            }
            let orderings = vec![vec![
                vec![s("c0")],
                vec![s("c1")],
                vec![s("c2")],
                vec![s("c3")],
                vec![s("c4")],
            ]];
            let scores = infer_scores(&items, &orderings);
            let mut rng = ClusterRng::from_seed(89);
            let mut seen_uncompared = HashSet::new();
            for _ in 0..25 {
                let sel = select_rank_cluster(
                    &RankClusterRequest {
                        item_ids: items.clone(),
                        scores: scores.clone(),
                        orderings: orderings.clone(),
                        max_k: 5,
                        round_index: 1,
                        force_random_seed: true,
                        unrestricted_random_seed: true,
                        ..Default::default()
                    },
                    &mut rng,
                );
                assert_eq!(sel.ordered_ids.len(), 5);
                assert!(sel.priority_ids[0].starts_with('u'));
                assert_eq!(sel.ordered_ids.iter().filter(|id| id.starts_with('c')).count(), 4);
                seen_uncompared.insert(sel.priority_ids[0].clone());
            }
            assert!(seen_uncompared.len() >= 10);
        }
    }

    #[test]
    fn unfocused_unrestricted_random_beyond_cap_and_saturated_calibrated_fallback() {
        // Case 1: compared.len() == 10 (> cap = 5) + 10 uncompared items with
        // `unrestricted_random_seed = true` samples both compared refinement and uncompared
        // anchored backlog clusters, never disconnected multi-uncompared islands.
        {
            let (ranked, orderings) = build_calibrated_ladder(10);
            let mut items = ranked;
            for i in 0..10 {
                items.push(format!("u{i:02}"));
            }
            let scores = infer_scores(&items, &orderings);
            let mut rng = ClusterRng::from_seed(97);
            let mut saw_uncompared_anchored = false;
            let mut saw_calibrated_only = false;
            for _ in 0..60 {
                let sel = select_rank_cluster(
                    &RankClusterRequest {
                        item_ids: items.clone(),
                        scores: scores.clone(),
                        orderings: orderings.clone(),
                        max_k: 5,
                        force_random_seed: true,
                        unrestricted_random_seed: true,
                        ..Default::default()
                    },
                    &mut rng,
                );
                assert!((MIN_K..=5).contains(&sel.ordered_ids.len()));
                let u_count = sel.ordered_ids.iter().filter(|id| id.starts_with('u')).count();
                assert!(u_count <= 1, "unrestricted random seed must never create islands");
                if u_count == 1 {
                    saw_uncompared_anchored = true;
                    assert_eq!(sel.ordered_ids.len(), 5);
                    assert!(sel.priority_ids[0].starts_with('u'));
                } else {
                    saw_calibrated_only = true;
                }
            }
            assert!(saw_uncompared_anchored && saw_calibrated_only);
        }

        // Case 2: saturated `compared` (0 confusable pairs) with uncompared items remaining ->
        // falls back to anchored backlog cluster instead of returning a 1-item cluster!
        {
            let mut items: Vec<String> = (0..8).map(|i| format!("c{i}")).collect();
            for i in 0..20 {
                items.push(format!("u{i:02}"));
            }
            let orderings = vec![
                vec![vec![s("c0")], vec![s("c1")], vec![s("c2")], vec![s("c3")], vec![s("c4")]],
                vec![vec![s("c4")], vec![s("c5")], vec![s("c6")], vec![s("c7")]],
            ];
            let mut scores = HashMap::new();
            for i in 0..8 {
                scores.insert(
                    format!("c{i}"),
                    Score { mean: 20.0 - 5.0 * usize_to_f64(i), variance: 0.01 },
                );
            }
            for i in 0..20 {
                scores.insert(format!("u{i:02}"), Score::default());
            }

            let sel = select_rank_cluster_with_seed(
                &RankClusterRequest {
                    item_ids: items,
                    scores,
                    orderings,
                    max_k: 5,
                    round_index: 0,
                    ..Default::default()
                },
                Some(103),
            );
            assert_eq!(sel.ordered_ids.len(), 5);
            assert!(sel.priority_ids[0].starts_with('u'));
            assert_eq!(sel.ordered_ids.iter().filter(|id| id.starts_with('c')).count(), 4);
        }
    }

    #[test]
    fn recent_uncompared_window_still_explores_beyond_top_eight_and_quantiles_are_symmetric() {
        let uncompared_owned: Vec<String> = (0..20).map(|i| format!("u{i:02}")).collect();
        let uncompared: Vec<&str> = uncompared_owned.iter().map(String::as_str).collect();
        // Every uncompared item is present in `recent_uncompared_ids` (> RECENT_UNCOMPARED_TOP_WINDOW).
        let mut rng = ClusterRng::from_seed(107);
        let mut outside_top_window = 0usize;
        for _ in 0..200 {
            let picked = pick_recent_biased_uncompared(&uncompared, &uncompared_owned, &mut rng);
            let idx = uncompared.iter().position(|&id| id == picked).unwrap();
            if idx >= RECENT_UNCOMPARED_TOP_WINDOW {
                outside_top_window += 1;
            }
        }
        assert!(
            outside_top_window >= 10,
            "expected ~20% exploration beyond top-8 recent window, got {outside_top_window}/200"
        );

        // Symmetric quantile targets for n=10, m_take=4 (indices sum pairwise to n-1 = 9) and n <= 1.
        let ids_owned: Vec<String> = (0..10).map(|i| format!("q{i}")).collect();
        let ids: Vec<&str> = ids_owned.iter().map(String::as_str).collect();
        let empty_scores = HashMap::new();
        let empty_signals = HashMap::new();
        let history = RankingHistory::analyze(&ids_owned, &empty_scores, &[], None);
        let inactive_fam = FamiliarityModel::build(&ids_owned, &empty_signals, 0, false);
        assert_eq!(
            pick_spread_quantile_bands(&[], 4, &empty_scores, &history, &inactive_fam, &mut rng),
            vec![]
        );
        assert_eq!(
            pick_spread_quantile_bands(
                &ids[..1],
                4,
                &empty_scores,
                &history,
                &inactive_fam,
                &mut rng
            ),
            vec![(0, "q0")]
        );
        // With n=10, radius = 10/20 = 0, so picked indices are exact rounded quantile targets:
        // round(0.2*9)=2, round(0.4*9)=4, round(0.6*9)=5, round(0.8*9)=7.
        let picked_indices: Vec<usize> =
            pick_spread_quantile_bands(&ids, 4, &empty_scores, &history, &inactive_fam, &mut rng)
                .into_iter()
                .map(|(idx, _)| idx)
                .collect();
        assert_eq!(picked_indices, vec![2, 4, 5, 7]);
    }

    #[test]
    fn confusability_hardens_non_finite_and_negative_variance_scores() {
        assert!(
            (confusability(
                Score { mean: f64::NAN, variance: 0.5 },
                Score { mean: 0.0, variance: 0.5 }
            ) - 0.0)
                .abs()
                <= f64::EPSILON
        );
        assert!(
            (confusability(
                Score { mean: f64::INFINITY, variance: 0.5 },
                Score { mean: 0.0, variance: 0.5 }
            ) - 0.0)
                .abs()
                <= f64::EPSILON
        );
        assert!(
            (confusability(
                Score { mean: 0.0, variance: f64::NAN },
                Score { mean: 0.0, variance: 0.5 }
            ) - 0.0)
                .abs()
                <= f64::EPSILON
        );
        assert!(
            (confusability(
                Score { mean: 0.0, variance: f64::INFINITY },
                Score { mean: 0.0, variance: 0.5 }
            ) - 0.0)
                .abs()
                <= f64::EPSILON
        );
        assert!(
            (confusability(
                Score { mean: f64::MAX, variance: 1.0 },
                Score { mean: -f64::MAX, variance: 1.0 }
            ) - 0.0)
                .abs()
                <= f64::EPSILON
        );
        // Negative variances clamp to 0.0: equal means -> 0.5, distinct means -> 0.0.
        assert!(
            (confusability(
                Score { mean: 1.0, variance: -2.0 },
                Score { mean: 1.0, variance: -3.0 }
            ) - 0.5)
                .abs()
                <= f64::EPSILON
        );
        assert!(
            (confusability(
                Score { mean: 1.0, variance: -2.0 },
                Score { mean: 2.0, variance: -3.0 }
            ) - 0.0)
                .abs()
                <= f64::EPSILON
        );
    }

    #[test]
    fn select_rank_cluster_hardens_non_finite_scores_extreme_params_and_duplicates() {
        let mut base_items: Vec<String> = (0..70).map(|i| format!("x{i:02}")).collect();
        // Inject duplicate IDs into every request vector.
        base_items.push(s("x00"));
        base_items.push(s("x01"));
        base_items.push(s(""));

        let mut scores = HashMap::new();
        scores.insert(s("x00"), Score { mean: f64::NAN, variance: f64::NAN });
        scores.insert(s("x01"), Score { mean: f64::INFINITY, variance: f64::NEG_INFINITY });
        scores.insert(s("x02"), Score { mean: f64::NEG_INFINITY, variance: -4.0 });
        scores.insert(s("x03"), Score { mean: 0.5, variance: -0.25 });
        for i in 4..70 {
            scores.insert(
                format!("x{i:02}"),
                Score { mean: 1.0 - 0.03 * usize_to_f64(i), variance: 0.4 },
            );
        }

        let orderings = vec![
            vec![vec![s("x03")], vec![s("x04")], vec![s("x05")]],
            // Duplicate ID inside ordering (must be ignored safely).
            vec![vec![s("x04")], vec![s("x04")], vec![s("x05")]],
        ];
        let excluded = vec![s("x10"), s("x10"), s("x11"), s("")];
        let recent = vec![s("x20"), s("x20"), s("x21"), s("x21")];
        let seed_pool = vec![s("x00"), s("x00"), s("x03"), s("x10")];
        let faced = vec![s("x04"), s("x04"), s("x05")];

        let max_k_cases = [0usize, 1, 5, 100, usize::try_from(u32::MAX).unwrap()];
        let min_conf_cases = [f64::NAN, f64::INFINITY, f64::NEG_INFINITY, -0.5, 0.0, 0.6];

        for &max_k in &max_k_cases {
            let expected_cap = max_k.clamp(MIN_K, MAX_COMPARISON_WIDTH);
            for &min_confusability in &min_conf_cases {
                // Unfocused (without and with explicit seed_pool).
                for sp in [None, Some(seed_pool.clone())] {
                    let sel = select_rank_cluster_with_seed(
                        &RankClusterRequest {
                            item_ids: base_items.clone(),
                            scores: scores.clone(),
                            orderings: orderings.clone(),
                            max_k,
                            min_confusability,
                            seed_pool: sp,
                            excluded_ids: excluded.clone(),
                            recent_uncompared_ids: recent.clone(),
                            ..Default::default()
                        },
                        Some(109),
                    );
                    assert!(sel.ordered_ids.len() <= expected_cap);
                    let unique: HashSet<&String> = sel.ordered_ids.iter().collect();
                    assert_eq!(unique.len(), sel.ordered_ids.len());
                    assert!(!sel.ordered_ids.contains(&s("x10")));
                    assert!(!sel.ordered_ids.contains(&s("x11")));
                }

                // Focused.
                let sel = select_rank_cluster_with_seed(
                    &RankClusterRequest {
                        item_ids: base_items.clone(),
                        scores: scores.clone(),
                        orderings: orderings.clone(),
                        max_k,
                        min_confusability,
                        excluded_ids: excluded.clone(),
                        focused: Some(FocusedSessionContext {
                            focus_id: s("x00"),
                            session_round: 1,
                            session_faced_ids: faced.clone(),
                            ..Default::default()
                        }),
                        ..Default::default()
                    },
                    Some(113),
                );
                assert!(sel.ordered_ids.len() <= expected_cap);
                let unique: HashSet<&String> = sel.ordered_ids.iter().collect();
                assert_eq!(unique.len(), sel.ordered_ids.len());
                assert!(!sel.ordered_ids.contains(&s("x10")));
                assert!(!sel.ordered_ids.contains(&s("x11")));
            }
        }
    }

    #[test]
    fn large_scale_9000_items_1000_orderings_is_fast_and_preserves_invariants() {
        let (ranked, mut orderings) = build_calibrated_ladder(30);
        // Pad global orderings to M = 1,000 with out-of-scope comparisons from other lists
        // (matching Roche's global comparison log) so the 30 in-scope ranked items keep realistic
        // calibrated variances while `RankingHistory::analyze` scans all 1,000 orderings.
        while orderings.len() < 1_000 {
            let base = orderings.len();
            orderings.push(vec![
                vec![format!("other_{base}_a")],
                vec![format!("other_{base}_b")],
                vec![format!("other_{base}_c")],
                vec![format!("other_{base}_d")],
                vec![format!("other_{base}_e")],
            ]);
        }
        assert_eq!(orderings.len(), 1_000);

        let mut items = ranked.clone();
        for i in 0..8_970 {
            items.push(format!("u{i:04}"));
        }
        assert_eq!(items.len(), 9_000);

        // Compute scores for the 30 ranked items (unranked default to cold-start prior).
        let scores = infer_scores(&ranked, &orderings);

        let start = std::time::Instant::now();

        // 1. Cold-start focused placement picks ONLY calibrated items from the 30 ranked items.
        let focused = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items.clone(),
                scores: scores.clone(),
                orderings: orderings.clone(),
                max_k: 5,
                focused: Some(FocusedSessionContext {
                    focus_id: s("u0000"),
                    session_round: 0,
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(131),
        );
        assert_eq!(focused.settlement_reason, None);
        assert_eq!(focused.ordered_ids.len(), 5);
        assert_eq!(focused.priority_ids[0], "u0000");
        for opp in &focused.priority_ids[1..] {
            assert!(opp.starts_with('r'), "expected calibrated opponent on N=9000, got {opp}");
        }

        // 2. Unfocused cadence across quality (1/3 backlog) and priority (2/3 backlog) scopes.
        let mut plan_rng = ClusterRng::from_seed(137);
        for is_priority_scope in [false, true] {
            let mut backlog_count = 0usize;
            for round_index in 0..6 {
                let sel = select_rank_cluster(
                    &RankClusterRequest {
                        item_ids: items.clone(),
                        scores: scores.clone(),
                        orderings: orderings.clone(),
                        max_k: 5,
                        round_index,
                        is_priority_scope,
                        ..Default::default()
                    },
                    &mut plan_rng,
                );
                let unranked_n = sel.ordered_ids.iter().filter(|id| id.starts_with('u')).count();
                let expect_backlog =
                    if is_priority_scope { round_index % 3 != 2 } else { round_index % 3 == 2 };
                if expect_backlog {
                    backlog_count += 1;
                    assert_eq!(sel.ordered_ids.len(), 5);
                    assert_eq!(unranked_n, 1);
                } else {
                    assert!((MIN_K..=5).contains(&sel.ordered_ids.len()));
                    assert_eq!(unranked_n, 0);
                }
            }
            assert_eq!(backlog_count, if is_priority_scope { 4 } else { 2 });
        }

        let elapsed = start.elapsed();
        assert!(
            elapsed < std::time::Duration::from_secs(5),
            "13 planning calls on N=9,000 / M=1,000 took too long: {elapsed:?}"
        );
    }

    #[test]
    fn heavily_compared_misplaced_item_recovers_briskly_with_sweep_sd_floor() {
        // Direct check of both `SWEEP_UPSET_MIN_SD` (0.35) floor triggers when `sd = 0.10`:
        // (a) `total_prior_comparisons > session_round`, and (b) `last_round_fresh_upset`.
        let items: Vec<String> = (0..12).map(|i| format!("c{i:02}")).collect();
        let mut all_items = items.clone();
        all_items.push(s("focus"));
        let base_ords = vec![
            vec![vec![s("c00")], vec![s("c01")], vec![s("c02")], vec![s("c03")], vec![s("c04")]],
            vec![vec![s("c04")], vec![s("c05")], vec![s("c06")], vec![s("c07")], vec![s("c08")]],
            vec![vec![s("c08")], vec![s("c09")], vec![s("c10")], vec![s("c11")]],
        ];
        let mut scores = HashMap::new();
        for (i, id) in items.iter().enumerate() {
            scores.insert(id.clone(), Score { mean: 1.1 - 0.2 * usize_to_f64(i), variance: 0.2 });
        }
        scores.insert(s("focus"), Score { mean: 0.0, variance: 0.01 }); // sd = 0.10 < 0.35

        let mut prior_ords = base_ords.clone();
        prior_ords.push(vec![vec![s("c10")], vec![s("focus")]]);
        prior_ords.push(vec![vec![s("c00")], vec![s("focus")], vec![s("c11")]]);
        prior_ords.push(vec![vec![s("focus")], vec![s("c07")], vec![s("c08")], vec![s("c09")]]);

        let mut upset_ords = base_ords;
        upset_ords.push(vec![vec![s("c00")], vec![s("focus")], vec![s("c11")]]);
        upset_ords.push(vec![vec![s("focus")], vec![s("c04")], vec![s("c07")], vec![s("c08")]]);

        for (label, ords) in [("prior_comparisons", prior_ords), ("fresh_upset", upset_ords)] {
            let sel = select_rank_cluster_with_seed(
                &RankClusterRequest {
                    item_ids: all_items.clone(),
                    scores: scores.clone(),
                    orderings: ords,
                    max_k: 5,
                    min_confusability: 0.0,
                    focused: Some(FocusedSessionContext {
                        focus_id: s("focus"),
                        session_round: 2,
                        ..Default::default()
                    }),
                    ..Default::default()
                },
                Some(139),
            );
            assert_eq!(sel.settlement_reason, None);
            let max_opp_mean = sel.priority_ids[1..]
                .iter()
                .map(|id| scores[id].mean)
                .fold(f64::NEG_INFINITY, f64::max);
            assert!(
                max_opp_mean >= 0.4,
                "{label}: expected sweep floor 0.35 to reach >= 0.4, got {max_opp_mean}"
            );
        }

        // End-to-end EP simulation: heavily compared misplaced item climbs into top third.
        let (ranked, mut orderings) = build_calibrated_ladder(30);
        let focus_id = "heavy_misplaced";
        let mut sim_items = ranked.clone();
        sim_items.push(s(focus_id));
        for round in 0..4 {
            let hi1 = format!("r{:03}", 19 + (round % 3));
            let hi2 = format!("r{:03}", 22 + (round % 2));
            let lo1 = format!("r{:03}", 25 + (round % 2));
            let lo2 = format!("r{:03}", 27 + (round % 3));
            orderings.push(vec![vec![hi1], vec![hi2], vec![s(focus_id)], vec![lo1], vec![lo2]]);
        }
        let true_rank = oracle_ranks_inserting(&ranked, &orderings, focus_id, 4);
        let (rounds, reason, final_rank, _) =
            simulate_focused_session(&sim_items, &orderings, focus_id, &true_rank, 5, None, 139);
        assert!(reason.is_some());
        assert!(rounds <= 10, "heavy misplaced item took {rounds} rounds");
        assert!(
            final_rank <= 10,
            "heavy misplaced item failed to climb into top third: final_rank={final_rank} (rounds={rounds}, reason={reason:?})"
        );
    }

    #[test]
    fn familiarity_backlog_selects_high_play_classics_and_recent_listens_with_exploration_floor() {
        const DAY_MS: i64 = 86_400_000;
        const NOW_MS: i64 = 1_800_000_000_000;

        let (ranked, orderings) = build_calibrated_ladder(20);
        let mut items = ranked;
        let mut signals: HashMap<String, EntryFamiliarity> = HashMap::new();

        // 4 heavily played classics from 2 years ago, 4 recent 1-play listens from this week,
        // and 500 forgotten 1-play items from 3 years ago.
        let mut classics = HashSet::new();
        let mut recents = HashSet::new();
        let mut forgotten = HashSet::new();
        for i in 0..4usize {
            let id = format!("u_classic_{i}");
            items.push(id.clone());
            classics.insert(id.clone());
            signals.insert(
                id,
                EntryFamiliarity { play_count: 30, last_consumed_ms: Some(NOW_MS - 730 * DAY_MS) },
            );
        }
        for i in 0..4usize {
            let id = format!("u_recent_{i}");
            items.push(id.clone());
            recents.insert(id.clone());
            signals.insert(
                id,
                EntryFamiliarity {
                    play_count: 1,
                    last_consumed_ms: Some(NOW_MS - i64::try_from(i + 1).unwrap() * DAY_MS),
                },
            );
        }
        for i in 0..500usize {
            let id = format!("u_old_{i:03}");
            items.push(id.clone());
            forgotten.insert(id.clone());
            signals.insert(
                id,
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW_MS - 1_100 * DAY_MS) },
            );
        }

        let scores = infer_scores(&items, &orderings);
        let mut rng = ClusterRng::from_seed(2027);
        let mut classic_hits = 0usize;
        let mut recent_hits = 0usize;
        let mut forgotten_hits = 0usize;

        for trial in 0..300usize {
            // `round_index = 2 + 3 * trial` hits backlog rounds every time.
            let req = RankClusterRequest {
                item_ids: items.clone(),
                scores: scores.clone(),
                orderings: orderings.clone(),
                max_k: 5,
                round_index: 2 + 3 * trial,
                is_priority_scope: false,
                familiarity_signals: signals.clone(),
                now_ms: Some(NOW_MS),
                ..Default::default()
            };
            let sel = select_rank_cluster(&req, &mut rng);
            let seed = &sel.priority_ids[0];
            if classics.contains(seed) {
                classic_hits += 1;
            } else if recents.contains(seed) {
                recent_hits += 1;
            } else if forgotten.contains(seed) {
                forgotten_hits += 1;
            }
        }

        // Despite 500 forgotten items outnumbering the 8 familiar items 62:1, ~85% of backlog
        // rounds should pick classics or recents, BOTH classics and recents should be well
        // represented, and the ~15% exploration floor should still surface some forgotten items.
        assert!(
            classic_hits + recent_hits >= 220,
            "expected familiar seeds to dominate backlog (>=220/300), got classic={classic_hits} recent={recent_hits} forgotten={forgotten_hits}"
        );
        assert!(classic_hits >= 60, "expected classics to be sampled heavily, got {classic_hits}");
        assert!(
            recent_hits >= 60,
            "expected recent listens to be sampled heavily, got {recent_hits}"
        );
        assert!(
            forgotten_hits >= 15,
            "expected 15% exploration floor to sample forgotten items, got {forgotten_hits}"
        );
    }

    #[test]
    fn familiarity_favors_iconic_landmarks_as_focused_cold_start_anchors() {
        const DAY_MS: i64 = 86_400_000;
        const NOW_MS: i64 = 1_800_000_000_000;

        let (ranked, orderings) = build_calibrated_ladder(40);
        let mut items = ranked.clone();
        items.push(s("new_album"));
        let scores = infer_scores(&items, &orderings);

        let mut sorted_cal = ranked;
        sorted_cal.sort_by(|a, b| scores[a].mean.total_cmp(&scores[b].mean).then_with(|| a.cmp(b)));
        let landmark_indices = [8usize, 16, 24, 32];
        let landmarks: HashSet<String> =
            landmark_indices.iter().map(|&idx| sorted_cal[idx].clone()).collect();
        let mut signals: HashMap<String, EntryFamiliarity> = HashMap::new();
        for id in &sorted_cal {
            let sig = if landmarks.contains(id) {
                EntryFamiliarity { play_count: 40, last_consumed_ms: Some(NOW_MS - 5 * DAY_MS) }
            } else {
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW_MS - 1_000 * DAY_MS) }
            };
            signals.insert(id.clone(), sig);
        }

        let focused_sel = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items,
                scores,
                orderings,
                max_k: 5,
                familiarity_signals: signals,
                now_ms: Some(NOW_MS),
                focused: Some(FocusedSessionContext {
                    focus_id: s("new_album"),
                    session_round: 0,
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(99),
        );
        let landmark_hits =
            focused_sel.priority_ids[1..].iter().filter(|id| landmarks.contains(*id)).count();
        assert!(
            landmark_hits >= 3,
            "expected familiar landmarks as focused cold-start anchors, got {:?} (landmarks={landmarks:?})",
            &focused_sel.priority_ids[1..]
        );
    }

    #[test]
    fn familiarity_boosts_refinement_seeds_on_global_scope_and_is_ignored_on_priority_scope() {
        const DAY_MS: i64 = 86_400_000;
        const NOW_MS: i64 = 1_800_000_000_000;

        let pair_items = vec![s("fam"), s("obscure"), s("peer")];
        let pair_orderings =
            vec![vec![vec![s("fam")], vec![s("peer")]], vec![vec![s("obscure")], vec![s("peer")]]];
        let pair_scores = HashMap::from([
            (s("fam"), Score { mean: 0.2, variance: 0.8 }),
            (s("obscure"), Score { mean: 0.2, variance: 0.8 }),
            (s("peer"), Score { mean: 0.1, variance: 0.5 }),
        ]);
        let pair_signals = HashMap::from([
            (
                s("fam"),
                EntryFamiliarity { play_count: 50, last_consumed_ms: Some(NOW_MS - DAY_MS) },
            ),
            (
                s("obscure"),
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW_MS - 900 * DAY_MS) },
            ),
        ]);
        let mut fam_wins = 0usize;
        let mut rng = ClusterRng::from_seed(77);
        for _ in 0..40 {
            let sel = select_rank_cluster(
                &RankClusterRequest {
                    item_ids: pair_items.clone(),
                    scores: pair_scores.clone(),
                    orderings: pair_orderings.clone(),
                    max_k: 2,
                    round_index: 0,
                    is_priority_scope: false,
                    familiarity_signals: pair_signals.clone(),
                    now_ms: Some(NOW_MS),
                    ..Default::default()
                },
                &mut rng,
            );
            if sel.priority_ids.first().map(String::as_str) == Some("fam") {
                fam_wins += 1;
            }
        }
        assert_eq!(
            fam_wins, 40,
            "familiar uncertain item should dominate calibrated refinement seed"
        );

        let with_sig = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: pair_items.clone(),
                scores: pair_scores.clone(),
                orderings: pair_orderings.clone(),
                max_k: 2,
                round_index: 0,
                is_priority_scope: true,
                familiarity_signals: pair_signals,
                now_ms: Some(NOW_MS),
                ..Default::default()
            },
            Some(555),
        );
        let without_sig = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: pair_items,
                scores: pair_scores,
                orderings: pair_orderings,
                max_k: 2,
                round_index: 0,
                is_priority_scope: true,
                ..Default::default()
            },
            Some(555),
        );
        assert_eq!(with_sig, without_sig);
    }

    #[test]
    fn bootstrap_cluster_prefers_familiar_uncompared_items_on_cold_list() {
        const DAY_MS: i64 = 86_400_000;
        const NOW_MS: i64 = 1_800_000_000_000;

        let mut items = Vec::new();
        let mut signals = HashMap::new();
        let mut familiar = HashSet::new();
        for i in 0..8usize {
            let id = format!("fav_{i}");
            items.push(id.clone());
            familiar.insert(id.clone());
            signals.insert(
                id,
                EntryFamiliarity { play_count: 25, last_consumed_ms: Some(NOW_MS - 3 * DAY_MS) },
            );
        }
        for i in 0..200usize {
            items.push(format!("obscure_{i:03}"));
        }

        let sel = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items,
                max_k: 5,
                familiarity_signals: signals,
                now_ms: Some(NOW_MS),
                ..Default::default()
            },
            Some(1234),
        );
        assert_eq!(sel.ordered_ids.len(), 5);
        let fam_count = sel.ordered_ids.iter().filter(|id| familiar.contains(*id)).count();
        assert_eq!(
            fam_count, 5,
            "cold bootstrap cluster should pick 5 familiar items out of 208, got {:?}",
            sel.ordered_ids
        );
    }

    #[test]
    fn small_list_preserves_exploration_floor_and_recent_pool_share() {
        const DAY_MS: i64 = 86_400_000;
        const NOW_MS: i64 = 1_800_000_000_000;

        // 20 uncompared items (<= 24 window): 1 fresh + 19 old 1-plays -> old items must still
        // receive the ~15% uniform exploration floor.
        let mut items = vec![s("cal0"), s("cal1"), s("cal2"), s("cal3"), s("cal4"), s("fresh")];
        let mut signals = HashMap::from([(
            s("fresh"),
            EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW_MS - DAY_MS) },
        )]);
        let mut old_ids = HashSet::new();
        for i in 0..19usize {
            let id = format!("old_{i:02}");
            items.push(id.clone());
            old_ids.insert(id.clone());
            signals.insert(
                id,
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW_MS - 730 * DAY_MS) },
            );
        }
        let orderings = vec![vec![
            vec![s("cal0")],
            vec![s("cal1")],
            vec![s("cal2")],
            vec![s("cal3")],
            vec![s("cal4")],
        ]];
        let scores = infer_scores(&items, &orderings);
        let mut old_hits = 0usize;
        let mut rng = ClusterRng::from_seed(31415);
        for round in 0..300usize {
            let sel = select_rank_cluster(
                &RankClusterRequest {
                    item_ids: items.clone(),
                    scores: scores.clone(),
                    orderings: orderings.clone(),
                    max_k: 5,
                    round_index: 2 + round * 3,
                    familiarity_signals: signals.clone(),
                    now_ms: Some(NOW_MS),
                    ..Default::default()
                },
                &mut rng,
            );
            if sel.priority_ids.first().is_some_and(|id| old_ids.contains(id)) {
                old_hits += 1;
            }
        }
        assert!(
            old_hits >= 25,
            "small list (<=24) must still explore old items via 15% floor, got {old_hits}/300"
        );

        // 20 high-play classics vs 4 modestly recent 1-play items (45 days old): explicit 25%
        // recent-pool share keeps recent items well-sampled instead of crushed by raw^4.
        let mut mix_items = vec![s("cal0"), s("cal1"), s("cal2"), s("cal3"), s("cal4")];
        let mut mix_signals = HashMap::new();
        let mut recent_set = HashSet::new();
        for i in 0..20usize {
            let id = format!("cls_{i:02}");
            mix_items.push(id.clone());
            mix_signals.insert(
                id,
                EntryFamiliarity { play_count: 100, last_consumed_ms: Some(NOW_MS - 500 * DAY_MS) },
            );
        }
        for i in 0..4usize {
            let id = format!("rec_{i}");
            mix_items.push(id.clone());
            recent_set.insert(id.clone());
            mix_signals.insert(
                id,
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW_MS - 45 * DAY_MS) },
            );
        }
        let mix_scores = infer_scores(&mix_items, &orderings);
        let mut rec_hits = 0usize;
        for round in 0..300usize {
            let sel = select_rank_cluster(
                &RankClusterRequest {
                    item_ids: mix_items.clone(),
                    scores: mix_scores.clone(),
                    orderings: orderings.clone(),
                    max_k: 5,
                    round_index: 2 + round * 3,
                    familiarity_signals: mix_signals.clone(),
                    now_ms: Some(NOW_MS),
                    ..Default::default()
                },
                &mut rng,
            );
            if sel.priority_ids.first().is_some_and(|id| recent_set.contains(id)) {
                rec_hits += 1;
            }
        }
        assert!(
            rec_hits >= 40,
            "recent 1-play items should keep a meaningful share against 100-play classics, got {rec_hits}/300"
        );
    }

    #[test]
    fn recent_pool_avoids_ancient_filler_dilution_and_tapers_on_all_ancient_pools() {
        const DAY_MS: i64 = 86_400_000;
        const NOW_MS: i64 = 1_800_000_000_000;

        let orderings = vec![vec![
            vec![s("cal0")],
            vec![s("cal1")],
            vec![s("cal2")],
            vec![s("cal3")],
            vec![s("cal4")],
        ]];
        let mut rng = ClusterRng::from_seed(31415);

        // 1 fresh listen (1d) + 20 classics (3y, 30 plays) + 200 forgotten 1-plays (2y):
        // linear recency weighting prevents the 7 ancient filler slots in `top_recent` from
        // diluting the single fresh listen or inflating forgotten draws.
        let mut dilute_items =
            vec![s("cal0"), s("cal1"), s("cal2"), s("cal3"), s("cal4"), s("fresh_1d")];
        let mut dilute_signals = HashMap::from([(
            s("fresh_1d"),
            EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW_MS - DAY_MS) },
        )]);
        let mut classics_3y = HashSet::new();
        let mut forgotten_2y = HashSet::new();
        for i in 0..20usize {
            let id = format!("cls3y_{i:02}");
            dilute_items.push(id.clone());
            classics_3y.insert(id.clone());
            dilute_signals.insert(
                id,
                EntryFamiliarity {
                    play_count: 30,
                    last_consumed_ms: Some(NOW_MS - 1_095 * DAY_MS),
                },
            );
        }
        for i in 0..200usize {
            let id = format!("fg2y_{i:03}");
            dilute_items.push(id.clone());
            forgotten_2y.insert(id.clone());
            dilute_signals.insert(
                id,
                EntryFamiliarity { play_count: 1, last_consumed_ms: Some(NOW_MS - 730 * DAY_MS) },
            );
        }
        let dilute_scores = infer_scores(&dilute_items, &orderings);
        let (mut fresh_hits, mut fg_hits) = (0usize, 0usize);
        for round in 0..300usize {
            let sel = select_rank_cluster(
                &RankClusterRequest {
                    item_ids: dilute_items.clone(),
                    scores: dilute_scores.clone(),
                    orderings: orderings.clone(),
                    max_k: 5,
                    round_index: 2 + round * 3,
                    familiarity_signals: dilute_signals.clone(),
                    now_ms: Some(NOW_MS),
                    ..Default::default()
                },
                &mut rng,
            );
            let seed = sel.priority_ids[0].as_str();
            if seed == "fresh_1d" {
                fresh_hits += 1;
            } else if forgotten_2y.contains(seed) {
                fg_hits += 1;
            }
        }
        assert!(
            fresh_hits >= 45,
            "single fresh item should not be diluted by 7 ancient filler slots, got {fresh_hits}/300"
        );
        assert!(
            fg_hits <= 90,
            "ancient 2y filler should stay near the ~15% exploration rate, got {fg_hits}/300"
        );

        // All-ancient uncompared pool (20 classics from 3y ago + 200 forgotten 1-plays from 2y ago):
        // tapering recent-pool probability ensures 3y classics dominate (~75%+) instead of losing
        // 25% to 2y forgotten 1-plays.
        let ancient_items: Vec<String> =
            dilute_items.into_iter().filter(|id| id != "fresh_1d").collect();
        dilute_signals.remove("fresh_1d");
        let ancient_scores = infer_scores(&ancient_items, &orderings);
        let mut classic_ancient_hits = 0usize;
        for round in 0..300usize {
            let sel = select_rank_cluster(
                &RankClusterRequest {
                    item_ids: ancient_items.clone(),
                    scores: ancient_scores.clone(),
                    orderings: orderings.clone(),
                    max_k: 5,
                    round_index: 2 + round * 3,
                    familiarity_signals: dilute_signals.clone(),
                    now_ms: Some(NOW_MS),
                    ..Default::default()
                },
                &mut rng,
            );
            if classics_3y.contains(&sel.priority_ids[0]) {
                classic_ancient_hits += 1;
            }
        }
        assert!(
            classic_ancient_hits >= 200,
            "all-ancient pool should taper recent share so 3y classics dominate (>=200/300), got {classic_ancient_hits}/300"
        );
    }

    #[test]
    fn anchors_rotate_across_rounds_and_cold_skip_varies_opponents() {
        const DAY_MS: i64 = 86_400_000;
        const NOW_MS: i64 = 1_800_000_000_000;

        // 1. Anchor rotation: two equally familiar landmarks in each band must rotate once one is
        //    used in the latest comparison instead of locking onto the exact same 4 items forever.
        let (ranked, mut orderings) = build_calibrated_ladder(40);
        let mut items = ranked.clone();
        items.push(s("new_1"));
        items.push(s("new_2"));
        let mut signals = HashMap::new();
        for id in &ranked {
            signals.insert(
                id.clone(),
                EntryFamiliarity { play_count: 25, last_consumed_ms: Some(NOW_MS - 10 * DAY_MS) },
            );
        }
        let scores1 = infer_scores(&items, &orderings);
        let first = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items.clone(),
                scores: scores1,
                orderings: orderings.clone(),
                max_k: 5,
                familiarity_signals: signals.clone(),
                now_ms: Some(NOW_MS),
                focused: Some(FocusedSessionContext {
                    focus_id: s("new_1"),
                    session_round: 0,
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(42),
        );
        // Record that round so the chosen anchors become fresh (staleness = 0).
        orderings.push(first.ordered_ids.iter().map(|id| vec![id.clone()]).collect());
        let scores2 = infer_scores(&items, &orderings);
        let second = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: items,
                scores: scores2,
                orderings,
                max_k: 5,
                familiarity_signals: signals,
                now_ms: Some(NOW_MS),
                focused: Some(FocusedSessionContext {
                    focus_id: s("new_2"),
                    session_round: 0,
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(42),
        );
        let first_anchors: HashSet<&String> = first.priority_ids[1..].iter().collect();
        let second_anchors: HashSet<&String> = second.priority_ids[1..].iter().collect();
        assert_ne!(
            first_anchors, second_anchors,
            "anchors should rotate after being used in the prior round"
        );

        // 2. Cold-list Skip (`force_random_seed = true`) must not freeze the top 4 familiar items.
        let mut cold_items = Vec::new();
        let mut cold_signals = HashMap::new();
        for i in 0..80usize {
            let id = format!("cold_{i:02}");
            cold_items.push(id.clone());
            cold_signals.insert(
                id,
                EntryFamiliarity {
                    play_count: u32::try_from(100 - i).unwrap_or(1),
                    last_consumed_ms: Some(NOW_MS - i64::try_from(i).unwrap_or(0) * DAY_MS),
                },
            );
        }
        let mut skip_opponents: HashSet<String> = HashSet::new();
        for seed in 1..=10u64 {
            let sel = select_rank_cluster_with_seed(
                &RankClusterRequest {
                    item_ids: cold_items.clone(),
                    max_k: 5,
                    force_random_seed: true,
                    familiarity_signals: cold_signals.clone(),
                    now_ms: Some(NOW_MS),
                    ..Default::default()
                },
                Some(seed),
            );
            for opp in &sel.priority_ids[1..] {
                skip_opponents.insert(opp.clone());
            }
        }
        assert!(
            skip_opponents.len() >= 15,
            "cold-list Skip should vary opponents broadly, got only {} distinct opponents",
            skip_opponents.len()
        );
    }

    #[test]
    fn familiarity_falls_back_to_recent_uncompared_ids_and_guides_focused_cold_list() {
        const DAY_MS: i64 = 86_400_000;
        const NOW_MS: i64 = 1_800_000_000_000;

        // Compared items have signals (activating FamiliarityModel), while uncompared items have
        // no familiarity signals yet but DO appear in `recent_uncompared_ids`.
        let mut items = vec![s("c0"), s("c1"), s("c2"), s("c3"), s("c4"), s("recent_uncomp")];
        for i in 0..100usize {
            items.push(format!("other_{i:03}"));
        }
        let orderings =
            vec![vec![vec![s("c0")], vec![s("c1")], vec![s("c2")], vec![s("c3")], vec![s("c4")]]];
        let scores = infer_scores(&items, &orderings);
        let signals = HashMap::from([(
            s("c0"),
            EntryFamiliarity { play_count: 10, last_consumed_ms: Some(NOW_MS - DAY_MS) },
        )]);

        let mut recent_hits = 0usize;
        let mut rng = ClusterRng::from_seed(9001);
        for r in 0..100usize {
            let sel = select_rank_cluster(
                &RankClusterRequest {
                    item_ids: items.clone(),
                    scores: scores.clone(),
                    orderings: orderings.clone(),
                    max_k: 5,
                    round_index: 2 + r * 3,
                    recent_uncompared_ids: vec![s("recent_uncomp")],
                    familiarity_signals: signals.clone(),
                    now_ms: Some(NOW_MS),
                    ..Default::default()
                },
                &mut rng,
            );
            if sel.priority_ids.first().map(String::as_str) == Some("recent_uncomp") {
                recent_hits += 1;
            }
        }
        assert!(
            recent_hits >= 60,
            "when no uncompared items have familiarity signals, must fall back to recent_uncompared_ids, got {recent_hits}/100"
        );

        // Focused cold-list fallback prefers familiar uncompared opponents over obscure ones.
        let mut cold_items = vec![s("focus")];
        let mut cold_signals = HashMap::new();
        let mut fam_set = HashSet::new();
        for i in 0..8usize {
            let id = format!("fam_{i}");
            cold_items.push(id.clone());
            fam_set.insert(id.clone());
            cold_signals.insert(
                id,
                EntryFamiliarity { play_count: 20, last_consumed_ms: Some(NOW_MS - 2 * DAY_MS) },
            );
        }
        for i in 0..150usize {
            cold_items.push(format!("obs_{i:03}"));
        }
        let focused_cold = select_rank_cluster_with_seed(
            &RankClusterRequest {
                item_ids: cold_items,
                max_k: 5,
                familiarity_signals: cold_signals,
                now_ms: Some(NOW_MS),
                focused: Some(FocusedSessionContext {
                    focus_id: s("focus"),
                    session_round: 0,
                    ..Default::default()
                }),
                ..Default::default()
            },
            Some(77),
        );
        let fam_opps =
            focused_cold.priority_ids[1..].iter().filter(|id| fam_set.contains(*id)).count();
        assert_eq!(
            fam_opps,
            4,
            "focused cold-list fallback should fill with familiar opponents, got {:?}",
            &focused_cold.priority_ids[1..]
        );
    }
}
