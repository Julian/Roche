// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `HashMap`, `String`)
// and cannot export generic hasher parameters across the FFI boundary.
#![allow(clippy::implicit_hasher, clippy::needless_pass_by_value)]

use std::collections::HashMap;

use rand::SeedableRng as _;
use roche_core::ranking::{
    ClusterSelectOptions, EpComponent, RankBoard, RankDropZone, Score, confusability,
    extract_ep_components, infer_scores, rescale_to_quantiles,
    rescale_to_quantiles_with_uncompared, select_cluster_prioritized_with_options,
    solve_ep_component, tier_label, validate_ordering,
};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum RankingError {
    #[error("{reason}")]
    InvalidOrdering { reason: String },
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiScore {
    pub mean: f64,
    pub variance: f64,
}

impl From<Score> for FfiScore {
    fn from(value: Score) -> Self {
        Self { mean: value.mean, variance: value.variance }
    }
}

impl From<FfiScore> for Score {
    fn from(value: FfiScore) -> Self {
        Self { mean: value.mean, variance: value.variance }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiEpPair {
    pub winner_idx: u32,
    pub loser_idx: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiEpComponent {
    pub items: Vec<String>,
    pub pairs: Vec<FfiEpPair>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiSelectedCluster {
    pub ordered_ids: Vec<String>,
    pub priority_ids: Vec<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct FfiClusterSelectOptions {
    pub min_confusability: f64,
    pub unrestricted_random_seed: bool,
    pub seed: Option<u64>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiQuantilesWithUncompared {
    pub compared: HashMap<String, u32>,
    pub uncompared: Option<u32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FfiRankDropZone {
    Before,
    Tie,
    After,
}

impl From<FfiRankDropZone> for RankDropZone {
    fn from(value: FfiRankDropZone) -> Self {
        match value {
            FfiRankDropZone::Before => Self::Before,
            FfiRankDropZone::Tie => Self::Tie,
            FfiRankDropZone::After => Self::After,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiRankBoardRow {
    pub entry_id: String,
    pub flat_index: u32,
    pub display_rank: u32,
    pub bucket_index: u32,
    pub index_in_bucket: u32,
    pub bucket_size: u32,
    pub is_tied_with_above: bool,
    pub can_move_up: bool,
    pub can_move_down: bool,
}

fn to_u32_saturating(value: usize) -> u32 {
    u32::try_from(value).unwrap_or(u32::MAX)
}

fn to_usize(value: u32) -> Option<usize> {
    usize::try_from(value).ok()
}

fn to_core_scores(scores: HashMap<String, FfiScore>) -> HashMap<String, Score> {
    scores.into_iter().map(|(id, score)| (id, score.into())).collect()
}

#[uniffi::export]
#[must_use]
pub fn ranking_tier_label(quantile: u32) -> String {
    let label = to_usize(quantile).map_or('S', tier_label);
    label.to_string()
}

#[uniffi::export]
pub fn ranking_validate_ordering(ordering: Vec<Vec<String>>) -> Result<(), RankingError> {
    validate_ordering(&ordering).map_err(|reason| RankingError::InvalidOrdering { reason })
}

#[uniffi::export]
#[must_use]
pub fn ranking_extract_ep_components(
    item_ids: Vec<String>,
    orderings: Vec<Vec<Vec<String>>>,
) -> Vec<FfiEpComponent> {
    extract_ep_components(&item_ids, &orderings)
        .into_iter()
        .map(|comp| FfiEpComponent {
            items: comp.items,
            pairs: comp
                .pairs
                .into_iter()
                .map(|(winner_idx, loser_idx)| FfiEpPair {
                    winner_idx: to_u32_saturating(winner_idx),
                    loser_idx: to_u32_saturating(loser_idx),
                })
                .collect(),
        })
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn ranking_solve_ep_component(component: FfiEpComponent) -> Option<Vec<FfiScore>> {
    let mut pairs = Vec::with_capacity(component.pairs.len());
    for pair in component.pairs {
        pairs.push((to_usize(pair.winner_idx)?, to_usize(pair.loser_idx)?));
    }
    let core_component = EpComponent { items: component.items, pairs };
    solve_ep_component(&core_component)
        .map(|scores| scores.into_iter().map(FfiScore::from).collect())
}

#[uniffi::export]
#[must_use]
pub fn ranking_infer_scores(
    item_ids: Vec<String>,
    orderings: Vec<Vec<Vec<String>>>,
) -> HashMap<String, FfiScore> {
    infer_scores(&item_ids, &orderings)
        .into_iter()
        .map(|(id, score)| (id, FfiScore::from(score)))
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn ranking_confusability(a: FfiScore, b: FfiScore) -> f64 {
    confusability(a.into(), b.into())
}

#[uniffi::export]
#[must_use]
pub fn ranking_rescale_to_quantiles(
    scores: HashMap<String, FfiScore>,
    n_quantiles: u32,
) -> HashMap<String, u32> {
    let Some(n_q) = to_usize(n_quantiles) else {
        return HashMap::new();
    };
    let core_scores = to_core_scores(scores);
    rescale_to_quantiles(&core_scores, n_q)
        .into_iter()
        .map(|(id, bucket)| (id, to_u32_saturating(bucket)))
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn ranking_rescale_to_quantiles_with_uncompared(
    compared_scores: HashMap<String, FfiScore>,
    uncompared_count: u32,
    n_quantiles: u32,
) -> FfiQuantilesWithUncompared {
    let (Some(uncompared), Some(n_q)) = (to_usize(uncompared_count), to_usize(n_quantiles)) else {
        return FfiQuantilesWithUncompared { compared: HashMap::new(), uncompared: None };
    };
    let core_scores = to_core_scores(compared_scores);
    let result = rescale_to_quantiles_with_uncompared(&core_scores, uncompared, n_q);
    FfiQuantilesWithUncompared {
        compared: result
            .compared
            .into_iter()
            .map(|(id, bucket)| (id, to_u32_saturating(bucket)))
            .collect(),
        uncompared: result.uncompared.map(to_u32_saturating),
    }
}

#[uniffi::export]
#[must_use]
pub fn ranking_select_cluster_prioritized(
    scores: HashMap<String, FfiScore>,
    item_ids: Vec<String>,
    max_k: u32,
    force_random_seed: bool,
    seed_pool: Option<Vec<String>>,
    options: FfiClusterSelectOptions,
) -> FfiSelectedCluster {
    let core_scores = to_core_scores(scores);
    let cap = to_usize(max_k).unwrap_or(usize::MAX);
    let core_opts = ClusterSelectOptions {
        min_confusability: options.min_confusability,
        unrestricted_random_seed: options.unrestricted_random_seed,
    };
    let selected = options.seed.map_or_else(
        || {
            let mut rng = rand::rng();
            select_cluster_prioritized_with_options(
                &core_scores,
                &item_ids,
                cap,
                force_random_seed,
                seed_pool.as_deref(),
                core_opts,
                &mut rng,
            )
        },
        |seed| {
            let mut rng = rand::rngs::StdRng::seed_from_u64(seed);
            select_cluster_prioritized_with_options(
                &core_scores,
                &item_ids,
                cap,
                force_random_seed,
                seed_pool.as_deref(),
                core_opts,
                &mut rng,
            )
        },
    );
    FfiSelectedCluster { ordered_ids: selected.ordered_ids, priority_ids: selected.priority_ids }
}

#[uniffi::export]
#[must_use]
pub fn rank_board_rows(buckets: Vec<Vec<String>>) -> Vec<FfiRankBoardRow> {
    let board = RankBoard::from_buckets(buckets);
    let total_buckets = board.bucket_count();
    board
        .flat_rows()
        .into_iter()
        .map(|row| FfiRankBoardRow {
            entry_id: row.entry_id,
            flat_index: to_u32_saturating(row.flat_index),
            display_rank: to_u32_saturating(row.display_rank),
            bucket_index: to_u32_saturating(row.bucket_index),
            index_in_bucket: to_u32_saturating(row.index_in_bucket),
            bucket_size: to_u32_saturating(row.bucket_size),
            is_tied_with_above: row.is_tied_with_above,
            can_move_up: row.bucket_size > 1 || row.bucket_index > 0,
            can_move_down: row.bucket_size > 1 || row.bucket_index + 1 < total_buckets,
        })
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn rank_board_move_up(buckets: Vec<Vec<String>>, entry_id: String) -> Vec<Vec<String>> {
    let mut board = RankBoard::from_buckets(buckets);
    if board.select_entry_id(&entry_id) {
        board.move_up();
    }
    board.to_ordering()
}

#[uniffi::export]
#[must_use]
pub fn rank_board_move_down(buckets: Vec<Vec<String>>, entry_id: String) -> Vec<Vec<String>> {
    let mut board = RankBoard::from_buckets(buckets);
    if board.select_entry_id(&entry_id) {
        board.move_down();
    }
    board.to_ordering()
}

#[uniffi::export]
#[must_use]
pub fn rank_board_move_to_rank_slot(
    buckets: Vec<Vec<String>>,
    entry_id: String,
    target_zero_based: u32,
) -> Vec<Vec<String>> {
    let mut board = RankBoard::from_buckets(buckets);
    if let Some(target) = to_usize(target_zero_based)
        && board.select_entry_id(&entry_id)
    {
        board.move_to_rank_slot(target);
    }
    board.to_ordering()
}

#[uniffi::export]
#[must_use]
pub fn rank_board_toggle_tie_with_above(
    buckets: Vec<Vec<String>>,
    entry_id: String,
) -> Vec<Vec<String>> {
    let mut board = RankBoard::from_buckets(buckets);
    if board.select_entry_id(&entry_id) {
        board.toggle_tie_with_above();
    }
    board.to_ordering()
}

#[uniffi::export]
#[must_use]
pub fn rank_board_tie_all(buckets: Vec<Vec<String>>) -> Vec<Vec<String>> {
    let mut board = RankBoard::from_buckets(buckets);
    board.tie_all();
    board.to_ordering()
}

#[uniffi::export]
#[must_use]
pub fn rank_board_toggle_tie_all(buckets: Vec<Vec<String>>) -> Vec<Vec<String>> {
    let mut board = RankBoard::from_buckets(buckets);
    board.toggle_tie_all();
    board.to_ordering()
}

#[uniffi::export]
#[must_use]
pub fn rank_board_drop_onto(
    buckets: Vec<Vec<String>>,
    entry_id: String,
    target_bucket_index: u32,
    zone: FfiRankDropZone,
) -> Vec<Vec<String>> {
    let mut board = RankBoard::from_buckets(buckets);
    if let Some(idx) = to_usize(target_bucket_index) {
        board.drop_onto(&entry_id, idx, zone.into());
    }
    board.to_ordering()
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn s(value: &str) -> String {
        value.to_owned()
    }

    #[test]
    fn ffi_ranking_roundtrip_and_board_ops() {
        assert_eq!(ranking_tier_label(0), "D");
        assert_eq!(ranking_tier_label(4), "S");
        assert_eq!(ranking_tier_label(99), "S");

        assert!(ranking_validate_ordering(vec![vec![s("a")], vec![s("b")]]).is_ok());
        assert!(ranking_validate_ordering(vec![vec![s("a")]]).is_err());

        let items = vec![s("a"), s("b"), s("c")];
        let orderings = vec![vec![vec![s("a")], vec![s("b")], vec![s("c")]]];
        let scores = ranking_infer_scores(items.clone(), orderings.clone());
        assert!(scores["a"].mean > scores["b"].mean);
        assert!(scores["b"].mean > scores["c"].mean);

        let comps = ranking_extract_ep_components(items.clone(), orderings);
        assert_eq!(comps.len(), 1);
        let solved = ranking_solve_ep_component(comps[0].clone()).unwrap();
        assert_eq!(solved.len(), 3);

        let invalid_comp = FfiEpComponent {
            items: vec![s("a"), s("b")],
            pairs: vec![FfiEpPair { winner_idx: 0, loser_idx: 5 }],
        };
        assert!(ranking_solve_ep_component(invalid_comp).is_none());

        let q = ranking_rescale_to_quantiles(scores.clone(), 5);
        assert_eq!(q["a"], 4);
        assert_eq!(q["c"], 0);

        let q_uncomp = ranking_rescale_to_quantiles_with_uncompared(scores.clone(), 4, 5);
        assert!(q_uncomp.uncompared.is_some());
        assert_eq!(q_uncomp.compared.len(), 3);

        assert!(ranking_confusability(scores["a"], scores["b"]) > 0.0);

        let opts = FfiClusterSelectOptions {
            min_confusability: 0.15,
            unrestricted_random_seed: false,
            seed: Some(42),
        };
        let cluster_a =
            ranking_select_cluster_prioritized(scores.clone(), items.clone(), 3, false, None, opts);
        let cluster_b = ranking_select_cluster_prioritized(scores, items, 3, false, None, opts);
        assert_eq!(cluster_a, cluster_b);

        let buckets = vec![vec![s("a")], vec![s("b")], vec![s("c")]];
        let tied = rank_board_toggle_tie_with_above(buckets, s("b"));
        assert_eq!(tied, vec![vec![s("a"), s("b")], vec![s("c")]]);
        let unchanged = rank_board_move_up(tied.clone(), s("missing"));
        assert_eq!(unchanged, tied);
        let dropped = rank_board_drop_onto(tied, s("c"), 0, FfiRankDropZone::Before);
        assert_eq!(dropped, vec![vec![s("c")], vec![s("a"), s("b")]]);
        let rows = rank_board_rows(dropped);
        assert_eq!(rows.len(), 3);
        assert_eq!(rows[0].display_rank, 1);
        assert!(!rows[0].can_move_up);
        assert!(rows[0].can_move_down);
        assert_eq!(rows[1].display_rank, 2);
        assert_eq!(rows[2].display_rank, 2);
        assert!(rows[2].is_tied_with_above);
        assert!(rows[2].can_move_down);
    }
}
