use std::{
    cmp::Ordering,
    collections::{HashMap, HashSet, VecDeque},
    hash::BuildHasher,
};

use super::{COLD_START_VARIANCE, MAX_COMPARISON_WIDTH, MIN_K, Score, sanitize_score};

const RECENT_OPPONENTS_WINDOW: usize = 20;
const FRESH_UPSET_SD_MULTIPLIER: f64 = 0.7;
const DISAGREEMENT_LAPLACE_PRIOR: f64 = 2.0;
const FALLBACK_VARIANCE_EPSILON: f64 = 1e-9;
const FALLBACK_MEAN_EPSILON: f64 = 1e-12;

#[allow(clippy::cast_precision_loss)]
const fn usize_to_f64(value: usize) -> f64 {
    value as f64
}

/// Per-item comparison history summary derived from chronological orderings and posterior scores.
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub(super) struct ItemHistoryStats {
    pub(super) comparison_count: usize,
    pub(super) last_comparison_idx: usize,
    pub(super) disagreement_score: f64,
}

#[derive(Default)]
struct ItemHistoryAcc {
    comparison_count: usize,
    last_comparison_idx: usize,
    strict_edge_count: usize,
    upset_surprise_sum: f64,
}

/// Disjoint-set union structure for linear-time connected-component extraction across orderings.
struct UnionFind<'a> {
    node_ids: HashMap<&'a str, usize>,
    parent: Vec<usize>,
    size: Vec<usize>,
}

impl<'a> UnionFind<'a> {
    fn new() -> Self {
        Self { node_ids: HashMap::new(), parent: Vec::new(), size: Vec::new() }
    }

    fn intern(&mut self, id: &'a str) -> usize {
        if let Some(&idx) = self.node_ids.get(id) {
            return idx;
        }
        let idx = self.parent.len();
        self.node_ids.insert(id, idx);
        self.parent.push(idx);
        self.size.push(1);
        idx
    }

    fn find(&mut self, mut x: usize) -> usize {
        while self.parent[x] != x {
            let grand = self.parent[self.parent[x]];
            self.parent[x] = grand;
            x = grand;
        }
        x
    }

    fn union(&mut self, a: usize, b: usize) {
        let ra = self.find(a);
        let rb = self.find(b);
        if ra == rb {
            return;
        }
        if self.size[ra] < self.size[rb] {
            self.parent[ra] = rb;
            self.size[rb] += self.size[ra];
        } else {
            self.parent[rb] = ra;
            self.size[ra] += self.size[rb];
        }
    }
}

/// Extracts distinct non-empty item IDs from an ordering if it is valid for EP comparison
/// (`MIN_K <= width <= MAX_COMPARISON_WIDTH`, non-empty tie groups, no empty or duplicate IDs).
fn extract_valid_ordering_ids<'a>(ord: &'a [Vec<String>], out: &mut Vec<&'a str>) -> bool {
    out.clear();
    let width: usize = ord.iter().map(Vec::len).sum();
    if !(MIN_K..=MAX_COMPARISON_WIDTH).contains(&width) {
        return false;
    }
    for group in ord {
        if group.is_empty() {
            return false;
        }
        for raw_id in group {
            let id = raw_id.as_str();
            if id.trim().is_empty() || out.contains(&id) {
                return false;
            }
            out.push(id);
        }
    }
    out.len() >= MIN_K
}

/// Lightweight single-pass comparison history statistics for cluster selection.
#[derive(Debug, Clone)]
pub(super) struct RankingHistory<'a> {
    stats: HashMap<&'a str, ItemHistoryStats>,
    main_component: HashSet<&'a str>,
    total_scope_orderings: usize,
    recent_scope_orderings: Vec<&'a [Vec<String>]>,
    focus_comps: Vec<&'a [Vec<String>]>,
    used_score_fallback: bool,
}

impl<'a> RankingHistory<'a> {
    #[must_use]
    pub(super) fn analyze<S: BuildHasher>(
        item_ids: &'a [String],
        scores: &'a HashMap<String, Score, S>,
        orderings: &'a [Vec<Vec<String>>],
        focus_id: Option<&str>,
    ) -> Self {
        let item_set: HashSet<&'a str> =
            item_ids.iter().map(String::as_str).filter(|id| !id.is_empty()).collect();
        let mut uf = UnionFind::new();
        let mut acc: HashMap<&'a str, ItemHistoryAcc> = HashMap::new();
        let mut recent_ring: VecDeque<&'a [Vec<String>]> =
            VecDeque::with_capacity(RECENT_OPPONENTS_WINDOW);
        let mut focus_comps: Vec<&'a [Vec<String>]> = Vec::new();
        let mut scratch_ids: Vec<&'a str> = Vec::with_capacity(MAX_COMPARISON_WIDTH);
        let mut valid_orderings_count = 0usize;
        let mut scope_orderings_count = 0usize;

        for ord in orderings {
            if !extract_valid_ordering_ids(ord, &mut scratch_ids) {
                continue;
            }
            valid_orderings_count += 1;

            if let Some(fid) = focus_id
                && scratch_ids.contains(&fid)
            {
                focus_comps.push(ord.as_slice());
            }

            let touches_scope = scratch_ids.iter().any(|id| item_set.contains(id));

            // Keep Union-Find global across all valid orderings so transitive bridges through
            // out-of-scope items still connect in-scope components.
            let first_node = uf.intern(scratch_ids[0]);
            for &id in &scratch_ids[1..] {
                let node = uf.intern(id);
                uf.union(first_node, node);
            }

            if touches_scope {
                let s_idx = scope_orderings_count;
                scope_orderings_count += 1;
                if recent_ring.len() == RECENT_OPPONENTS_WINDOW {
                    recent_ring.pop_front();
                }
                recent_ring.push_back(ord.as_slice());

                for &id in &scratch_ids {
                    if item_set.contains(id) {
                        let entry = acc.entry(id).or_default();
                        entry.comparison_count += 1;
                        entry.last_comparison_idx = s_idx;
                    }
                }
                record_strict_edge_upsets(ord, &item_set, scores, &mut acc);
            }
        }

        if valid_orderings_count == 0 {
            return Self::from_score_fallback(&item_set, scores);
        }

        let stats: HashMap<&'a str, ItemHistoryStats> = acc
            .into_iter()
            .map(|(id, entry)| {
                let disagreement_score = if entry.strict_edge_count == 0 {
                    0.0
                } else {
                    let denom = usize_to_f64(entry.strict_edge_count) + DISAGREEMENT_LAPLACE_PRIOR;
                    entry.upset_surprise_sum / denom
                };
                (
                    id,
                    ItemHistoryStats {
                        comparison_count: entry.comparison_count,
                        last_comparison_idx: entry.last_comparison_idx,
                        disagreement_score,
                    },
                )
            })
            .collect();

        let main_component = compute_main_component(&item_set, &stats, &mut uf);

        Self {
            stats,
            main_component,
            total_scope_orderings: scope_orderings_count,
            recent_scope_orderings: recent_ring.into_iter().collect(),
            focus_comps,
            used_score_fallback: false,
        }
    }

    fn from_score_fallback<S: BuildHasher>(
        item_set: &HashSet<&'a str>,
        scores: &'a HashMap<String, Score, S>,
    ) -> Self {
        let mut stats = HashMap::new();
        let mut main_component = HashSet::new();
        for &key in item_set {
            let Some(&raw_score) = scores.get(key) else {
                continue;
            };
            let score = sanitize_score(raw_score);
            let var_moved = score.variance < COLD_START_VARIANCE - FALLBACK_VARIANCE_EPSILON;
            let mean_moved = score.mean.abs() > FALLBACK_MEAN_EPSILON;
            if var_moved || mean_moved {
                stats.insert(
                    key,
                    ItemHistoryStats {
                        comparison_count: 1,
                        last_comparison_idx: 0,
                        disagreement_score: 0.0,
                    },
                );
                main_component.insert(key);
            }
        }
        Self {
            stats,
            main_component,
            total_scope_orderings: 0,
            recent_scope_orderings: Vec::new(),
            focus_comps: Vec::new(),
            used_score_fallback: true,
        }
    }

    #[must_use]
    pub(super) fn focus_comps(&self) -> &[&'a [Vec<String>]] {
        &self.focus_comps
    }

    #[must_use]
    pub(super) fn is_compared(&self, id: &str) -> bool {
        self.stats.contains_key(id)
    }

    #[cfg(test)]
    #[must_use]
    pub(super) fn stats(&self, id: &str) -> Option<ItemHistoryStats> {
        self.stats.get(id).copied()
    }

    #[must_use]
    pub(super) fn disagreement_score(&self, id: &str) -> f64 {
        self.stats.get(id).map_or(0.0, |s| s.disagreement_score)
    }

    /// Normalized staleness in `0.0..=1.0` (`0.0` = most recent comparison, `1.0` = oldest).
    #[must_use]
    pub(super) fn staleness(&self, id: &str) -> f64 {
        if self.total_scope_orderings <= 1 {
            return 0.0;
        }
        let Some(entry) = self.stats.get(id) else {
            return 0.0;
        };
        let last_possible = self.total_scope_orderings - 1;
        let age = last_possible.saturating_sub(entry.last_comparison_idx);
        (usize_to_f64(age) / usize_to_f64(last_possible)).clamp(0.0, 1.0)
    }

    #[must_use]
    pub(super) fn in_main_component(&self, id: &str) -> bool {
        self.main_component.contains(id)
    }

    #[must_use]
    pub(super) fn main_component_len(&self) -> usize {
        self.main_component.len()
    }

    /// Opponents directly compared with `seed_id` within the most recent `RECENT_OPPONENTS_WINDOW`
    /// scope-relevant comparisons.
    #[must_use]
    pub(super) fn recent_opponents_of(&self, seed_id: &str) -> HashSet<&'a str> {
        let mut recent = HashSet::new();
        for &ord in &self.recent_scope_orderings {
            let contains_seed =
                ord.iter().any(|group| group.iter().any(|id| id.as_str() == seed_id));
            if !contains_seed {
                continue;
            }
            for group in ord {
                for raw_id in group {
                    let id = raw_id.as_str();
                    if !id.is_empty() && id != seed_id {
                        recent.insert(id);
                    }
                }
            }
        }
        recent
    }
}

fn record_strict_edge_upsets<'a, S: BuildHasher>(
    ord: &'a [Vec<String>],
    item_set: &HashSet<&'a str>,
    scores: &HashMap<String, Score, S>,
    acc: &mut HashMap<&'a str, ItemHistoryAcc>,
) {
    for (gi, winners) in ord.iter().enumerate() {
        for losers in &ord[gi + 1..] {
            for raw_w in winners {
                let w = raw_w.as_str();
                let w_in_scope = item_set.contains(w);
                let Some(&raw_w_score) = scores.get(w) else {
                    continue;
                };
                if !raw_w_score.mean.is_finite() {
                    continue;
                }
                let w_score = sanitize_score(raw_w_score);
                for raw_l in losers {
                    let l = raw_l.as_str();
                    if w == l {
                        continue;
                    }
                    let l_in_scope = item_set.contains(l);
                    if !w_in_scope && !l_in_scope {
                        continue;
                    }
                    let Some(&raw_l_score) = scores.get(l) else {
                        continue;
                    };
                    if !raw_l_score.mean.is_finite() {
                        continue;
                    }
                    let l_score = sanitize_score(raw_l_score);
                    if w_in_scope {
                        acc.entry(w).or_default().strict_edge_count += 1;
                    }
                    if l_in_scope {
                        acc.entry(l).or_default().strict_edge_count += 1;
                    }
                    if w_score.mean < l_score.mean {
                        let diff = l_score.mean - w_score.mean;
                        if diff.is_finite() {
                            // Numerically stable `ln(1 + exp(diff)) - ln(2)` for `diff > 0`.
                            let surprise =
                                (diff + (-diff).exp().ln_1p() - std::f64::consts::LN_2).max(0.0);
                            if surprise.is_finite() {
                                if w_in_scope {
                                    acc.entry(w).or_default().upset_surprise_sum += surprise;
                                }
                                if l_in_scope {
                                    acc.entry(l).or_default().upset_surprise_sum += surprise;
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

fn compute_main_component<'a>(
    item_set: &HashSet<&'a str>,
    stats: &HashMap<&'a str, ItemHistoryStats>,
    uf: &mut UnionFind<'a>,
) -> HashSet<&'a str> {
    let mut components: HashMap<usize, Vec<&'a str>> = HashMap::new();
    for &id in item_set {
        if !stats.contains_key(id) {
            continue;
        }
        if let Some(&node) = uf.node_ids.get(id) {
            let root = uf.find(node);
            components.entry(root).or_default().push(id);
        }
    }

    let mut best_members: Option<(usize, &'a str, Vec<&'a str>)> = None;
    for members in components.into_values() {
        let Some(&min_id) = members.iter().min() else {
            continue;
        };
        let len = members.len();
        let replace = match &best_members {
            None => true,
            Some((best_len, best_min, _)) => {
                len > *best_len || (len == *best_len && min_id < *best_min)
            }
        };
        if replace {
            best_members = Some((len, min_id, members));
        }
    }

    best_members.map_or_else(HashSet::new, |(_, _, members)| members.into_iter().collect())
}

/// Stateless focused-session history reconstructed from the trailing comparisons of `focus_id`.
#[derive(Debug, Clone)]
pub(super) struct FocusedSessionHistory<'a> {
    pub(super) faced_in_session: HashSet<&'a str>,
    pub(super) total_prior_comparisons: usize,
    pub(super) session_wins: usize,
    pub(super) session_losses: usize,
    pub(super) session_ties: usize,
    pub(super) last_round_sweep: i8,
    pub(super) last_round_opponents: Vec<&'a str>,
    pub(super) last_round_fresh_upset: bool,
    latest_outcomes: HashMap<&'a str, Ordering>,
}

impl<'a> FocusedSessionHistory<'a> {
    #[must_use]
    pub(super) fn build<S: BuildHasher>(
        focus_id: &'a str,
        session_round: usize,
        session_faced_ids: &'a [String],
        scores: &HashMap<String, Score, S>,
        history: &RankingHistory<'a>,
    ) -> Self {
        let focus_comps = history.focus_comps();

        let total_prior_comparisons = if history.used_score_fallback {
            usize::from(history.is_compared(focus_id))
        } else {
            focus_comps.len()
        };

        let session_len = session_round.min(focus_comps.len());
        let session_comps = &focus_comps[focus_comps.len() - session_len..];

        let mut faced_in_session: HashSet<&'a str> = session_faced_ids
            .iter()
            .map(String::as_str)
            .filter(|&id| !id.is_empty() && id != focus_id)
            .collect();
        let mut latest_outcomes: HashMap<&'a str, Ordering> = HashMap::new();

        for &ord in session_comps {
            let Some(focus_group_idx) =
                ord.iter().position(|group| group.iter().any(|id| id.as_str() == focus_id))
            else {
                continue;
            };
            for (gi, group) in ord.iter().enumerate() {
                let rel = match focus_group_idx.cmp(&gi) {
                    Ordering::Less => Ordering::Greater,
                    Ordering::Greater => Ordering::Less,
                    Ordering::Equal => Ordering::Equal,
                };
                for raw_opp in group {
                    let opp = raw_opp.as_str();
                    if opp.is_empty() || opp == focus_id {
                        continue;
                    }
                    faced_in_session.insert(opp);
                    latest_outcomes.insert(opp, rel);
                }
            }
        }

        let mut session_wins = 0usize;
        let mut session_losses = 0usize;
        let mut session_ties = 0usize;
        for &outcome in latest_outcomes.values() {
            match outcome {
                Ordering::Greater => session_wins += 1,
                Ordering::Less => session_losses += 1,
                Ordering::Equal => session_ties += 1,
            }
        }

        let (last_round_sweep, last_round_opponents, last_round_fresh_upset) =
            session_comps.last().map_or_else(
                || (0, Vec::new(), false),
                |&last_ord| analyze_last_round(focus_id, last_ord, scores),
            );

        Self {
            faced_in_session,
            total_prior_comparisons,
            session_wins,
            session_losses,
            session_ties,
            last_round_sweep,
            last_round_opponents,
            last_round_fresh_upset,
            latest_outcomes,
        }
    }

    #[must_use]
    pub(super) fn beat_top_in_session(&self, top_id: &str) -> bool {
        self.latest_outcomes.get(top_id) == Some(&Ordering::Greater)
    }

    #[must_use]
    pub(super) fn lost_bottom_in_session(&self, bottom_id: &str) -> bool {
        self.latest_outcomes.get(bottom_id) == Some(&Ordering::Less)
    }

    pub(super) fn beaten_opponents(&self) -> impl Iterator<Item = &'a str> + '_ {
        self.latest_outcomes
            .iter()
            .filter_map(|(&opp, &rel)| (rel == Ordering::Greater).then_some(opp))
    }

    pub(super) fn lost_opponents(&self) -> impl Iterator<Item = &'a str> + '_ {
        self.latest_outcomes
            .iter()
            .filter_map(|(&opp, &rel)| (rel == Ordering::Less).then_some(opp))
    }
}

fn analyze_last_round<'a, S: BuildHasher>(
    focus_id: &'a str,
    last_ord: &'a [Vec<String>],
    scores: &HashMap<String, Score, S>,
) -> (i8, Vec<&'a str>, bool) {
    let Some(focus_group_idx) =
        last_ord.iter().position(|group| group.iter().any(|id| id.as_str() == focus_id))
    else {
        return (0, Vec::new(), false);
    };

    let raw_focus = scores.get(focus_id).copied().unwrap_or_default();
    let focus_mean_finite = raw_focus.mean.is_finite();
    let focus_score = sanitize_score(raw_focus);
    let focus_mean = focus_score.mean;
    let focus_sd = focus_score.variance.sqrt();
    let upset_margin = FRESH_UPSET_SD_MULTIPLIER * focus_sd;

    let mut opponents: Vec<&'a str> = Vec::new();
    let mut wins = 0usize;
    let mut losses = 0usize;
    let mut ties = 0usize;
    let mut fresh_upset = false;

    for (gi, group) in last_ord.iter().enumerate() {
        let rel = match focus_group_idx.cmp(&gi) {
            Ordering::Less => Ordering::Greater,
            Ordering::Greater => Ordering::Less,
            Ordering::Equal => Ordering::Equal,
        };
        for raw_opp in group {
            let opp = raw_opp.as_str();
            if opp.is_empty() || opp == focus_id || opponents.contains(&opp) {
                continue;
            }
            opponents.push(opp);
            match rel {
                Ordering::Greater => wins += 1,
                Ordering::Less => losses += 1,
                Ordering::Equal => ties += 1,
            }
            if focus_mean_finite
                && let Some(&raw_opp_score) = scores.get(opp)
                && raw_opp_score.mean.is_finite()
            {
                let opp_score = sanitize_score(raw_opp_score);
                if (rel == Ordering::Greater && opp_score.mean > focus_mean + upset_margin)
                    || (rel == Ordering::Less && opp_score.mean < focus_mean - upset_margin)
                {
                    fresh_upset = true;
                }
            }
        }
    }

    let sweep = if wins > 0 && losses == 0 && ties == 0 {
        1
    } else if losses > 0 && wins == 0 && ties == 0 {
        -1
    } else {
        0
    };
    (sweep, opponents, fresh_upset)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use crate::ranking::infer_scores;

    fn s(v: &str) -> String {
        v.to_owned()
    }

    #[test]
    fn history_detects_compared_even_when_mean_is_zero_and_computes_staleness() {
        let items = vec![s("a"), s("b"), s("c"), s("d"), s("unranked")];
        // Round 0: a ties b (both mean == 0.0!); Round 1: b > c; Round 2: c > d.
        let orderings = vec![
            vec![vec![s("a"), s("b")]],
            vec![vec![s("b")], vec![s("c")]],
            vec![vec![s("c")], vec![s("d")]],
        ];
        let scores = infer_scores(&items, &orderings);
        let hist = RankingHistory::analyze(&items, &scores, &orderings, None);

        assert!(hist.is_compared("a"));
        assert!(hist.is_compared("b"));
        assert!(hist.is_compared("c"));
        assert!(hist.is_compared("d"));
        assert!(!hist.is_compared("unranked"));

        assert_eq!(hist.stats("a").unwrap().comparison_count, 1);
        assert_eq!(hist.stats("b").unwrap().comparison_count, 2);
        assert!((hist.staleness("a") - 1.0).abs() <= 1e-12);
        assert!((hist.staleness("b") - 0.5).abs() <= 1e-12);
        assert!((hist.staleness("d") - 0.0).abs() <= 1e-12);
        assert_eq!(hist.main_component_len(), 4);
    }

    #[test]
    fn history_score_fallback_when_orderings_empty() {
        let items = vec![s("zero_compared"), s("pos_compared"), s("uncompared")];
        let scores = HashMap::from([
            (s("zero_compared"), Score { mean: 0.0, variance: 0.6 }),
            (s("pos_compared"), Score { mean: 0.5, variance: 1.0 }),
            (s("uncompared"), Score::default()),
        ]);
        let hist = RankingHistory::analyze(&items, &scores, &[], None);
        assert!(hist.is_compared("zero_compared"));
        assert!(hist.is_compared("pos_compared"));
        assert!(!hist.is_compared("uncompared"));
        assert_eq!(hist.main_component_len(), 2);
    }

    #[test]
    fn history_disagreement_scores_upsets_above_consistent_edges() {
        let items = vec![s("top"), s("mid"), s("bot"), s("clean_a"), s("clean_b")];
        let mut orderings = Vec::new();
        // Establish strong ordering: top > mid > bot, clean_a > clean_b.
        for _ in 0..4 {
            orderings.push(vec![vec![s("top")], vec![s("mid")], vec![s("bot")]]);
            orderings.push(vec![vec![s("clean_a")], vec![s("clean_b")]]);
        }
        // Contradictory upset: bot > top!
        orderings.push(vec![vec![s("bot")], vec![s("top")]]);

        let scores = infer_scores(&items, &orderings);
        let hist = RankingHistory::analyze(&items, &scores, &orderings, None);

        assert!(scores["top"].mean > scores["bot"].mean);
        assert!(hist.disagreement_score("top") > 0.05);
        assert!(hist.disagreement_score("bot") > 0.05);
        assert!((hist.disagreement_score("clean_a") - 0.0).abs() <= 1e-12);
        assert!((hist.disagreement_score("clean_b") - 0.0).abs() <= 1e-12);
    }

    #[test]
    fn history_identifies_main_component_and_isolated_island() {
        let items = vec![s("m1"), s("m2"), s("m3"), s("m4"), s("i1"), s("i2")];
        let orderings = vec![
            vec![vec![s("m1")], vec![s("m2")], vec![s("m3")]],
            vec![vec![s("m3")], vec![s("m4")]],
            vec![vec![s("i1")], vec![s("i2")]],
        ];
        let scores = infer_scores(&items, &orderings);
        let hist = RankingHistory::analyze(&items, &scores, &orderings, None);

        assert_eq!(hist.main_component_len(), 4);
        for id in ["m1", "m2", "m3", "m4"] {
            assert!(hist.in_main_component(id));
        }
        assert!(!hist.in_main_component("i1"));
        assert!(!hist.in_main_component("i2"));
    }

    #[test]
    fn focused_session_history_tracks_stateless_session_window_sweep_and_upset() {
        let items = vec![s("f"), s("a"), s("b"), s("c"), s("old")];
        let orderings = vec![
            // Prior comparison outside session window.
            vec![vec![s("f")], vec![s("old")]],
            // Session round 1: f sweeps a, b.
            vec![vec![s("f")], vec![s("a")], vec![s("b")]],
            // Session round 2: f beats c (which has much higher posterior mean -> fresh upset!).
            vec![vec![s("f")], vec![s("c")]],
        ];
        let scores = HashMap::from([
            (s("f"), Score { mean: 0.0, variance: 0.25 }), // sd = 0.5, 0.7*sd = 0.35
            (s("a"), Score { mean: -0.5, variance: 0.2 }),
            (s("b"), Score { mean: -1.0, variance: 0.2 }),
            (s("c"), Score { mean: 1.2, variance: 0.2 }), // > 0.0 + 0.35 => fresh upset
            (s("old"), Score { mean: -2.0, variance: 0.2 }),
        ]);
        let hist = RankingHistory::analyze(&items, &scores, &orderings, Some("f"));
        let extra_faced = [s("extra")];
        let sess = FocusedSessionHistory::build("f", 2, &extra_faced, &scores, &hist);

        assert_eq!(sess.total_prior_comparisons, 3);
        assert!(sess.faced_in_session.contains("a"));
        assert!(sess.faced_in_session.contains("b"));
        assert!(sess.faced_in_session.contains("c"));
        assert!(sess.faced_in_session.contains("extra"));
        assert!(!sess.faced_in_session.contains("old"));
        assert_eq!(sess.session_wins, 3);
        assert_eq!(sess.session_losses, 0);
        assert_eq!(sess.session_ties, 0);
        assert_eq!(sess.last_round_sweep, 1);
        assert_eq!(sess.last_round_opponents, vec!["c"]);
        assert!(sess.last_round_fresh_upset);
        assert!(sess.beat_top_in_session("c"));
        assert!(!sess.lost_bottom_in_session("b"));
    }

    #[test]
    fn history_rejects_duplicate_ids_and_keeps_stats_scoped_while_preserving_uf_bridges() {
        let items = vec![s("a"), s("b"), s("c")];
        let orderings = vec![
            // Transitive bridge through out-of-scope item `bridge`: a > bridge and bridge > b.
            vec![vec![s("a")], vec![s("bridge")]],
            vec![vec![s("bridge")], vec![s("b")]],
            // Completely out-of-scope ordering must not pollute `stats`.
            vec![vec![s("other_x")], vec![s("other_y")]],
            // Malformed ordering with duplicate IDs must be rejected completely.
            vec![vec![s("b")], vec![s("a")], vec![s("a")]],
            vec![vec![s("c"), s("c")]],
        ];
        let scores = HashMap::from([
            (s("a"), Score { mean: 1.5, variance: 0.2 }),
            (s("b"), Score { mean: -1.5, variance: 0.2 }),
            (s("bridge"), Score { mean: 0.0, variance: 0.2 }),
            (s("c"), Score::default()),
        ]);

        let hist = RankingHistory::analyze(&items, &scores, &orderings, Some("a"));
        assert!(hist.is_compared("a"));
        assert!(hist.is_compared("b"));
        // Duplicate-only ordering for `c` was rejected.
        assert!(!hist.is_compared("c"));
        // Out-of-scope items are not accumulated in `stats`.
        assert!(!hist.is_compared("bridge"));
        assert!(!hist.is_compared("other_x"));
        // Global UF preserves the transitive bridge between `a` and `b`.
        assert_eq!(hist.main_component_len(), 2);
        assert!(hist.in_main_component("a"));
        assert!(hist.in_main_component("b"));
        // Duplicate upset `[b] > [a] > [a]` was ignored so disagreement remains 0.
        assert!((hist.disagreement_score("a") - 0.0).abs() <= 1e-12);
        assert_eq!(hist.stats("a").unwrap().comparison_count, 1);
        assert_eq!(hist.focus_comps().len(), 1);
    }

    #[test]
    fn history_sanitizes_non_finite_scores_and_negative_variance() {
        let items = vec![s("nan_item"), s("inf_item"), s("neg_var"), s("focus"), s("opp")];
        let scores = HashMap::from([
            (s("nan_item"), Score { mean: f64::NAN, variance: f64::NAN }),
            (s("inf_item"), Score { mean: f64::INFINITY, variance: f64::NEG_INFINITY }),
            (s("neg_var"), Score { mean: 0.0, variance: -0.5 }),
            (s("focus"), Score { mean: 0.0, variance: f64::INFINITY }),
            (s("opp"), Score { mean: 2.0, variance: -1.0 }),
        ]);

        // Fallback mode: NaN/inf sanitize back to cold-start default (uncompared), while negative
        // variance sanitizes to 0.0 (< COLD_START_VARIANCE -> compared).
        let fallback = RankingHistory::analyze(&items, &scores, &[], None);
        assert!(!fallback.is_compared("nan_item"));
        assert!(!fallback.is_compared("inf_item"));
        assert!(fallback.is_compared("neg_var"));

        // Non-finite focus variance sanitizes to COLD_START_VARIANCE (sd=1.0), so beating a +2.0
        // opponent (> 0.7) still cleanly detects a fresh upset without NaN/inf poisoning.
        let orderings = vec![vec![vec![s("focus")], vec![s("opp")]]];
        let hist = RankingHistory::analyze(&items, &scores, &orderings, Some("focus"));
        let sess = FocusedSessionHistory::build("focus", 1, &[], &scores, &hist);
        assert!(sess.last_round_fresh_upset);
    }
}
