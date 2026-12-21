// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `HashMap`, `String`)
// and cannot export generic hasher parameters across the FFI boundary.
#![allow(clippy::implicit_hasher, clippy::needless_pass_by_value)]

use std::collections::HashMap;

use roche_core::ranking::{
    ClusterSelectOptions, EpComponent, RankBoard, RankBoardRow, RankDropZone, RankableItemRef,
    Score, SelectedCluster, SplitBandIndices, decode_ep_component_scores,
    encode_ep_component_scores, ep_component_digest, extract_ep_components, infer_scores,
    partition_ep_lpt_buckets, rescale_to_quantiles, rescale_to_quantiles_with_uncompared,
    select_cluster_with_seed, should_offload_ep_components, solve_ep_component,
    sort_item_indices_by_score_and_title, split_compared_band_indices, tier_label,
    validate_ordering,
};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum RankingError {
    #[error("{reason}")]
    InvalidOrdering { reason: String },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiEpPair {
    pub winner_idx: u32,
    pub loser_idx: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiEpComponentDims {
    pub item_count: u32,
    pub pair_count: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiEpComponent {
    pub items: Vec<String>,
    pub pairs: Vec<FfiEpPair>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiQuantilesWithUncompared {
    pub compared: HashMap<String, u32>,
    pub uncompared: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiRankBoardRow {
    pub entry_id: String,
    pub flat_index: u32,
    pub display_rank: u32,
    pub bucket_index: u32,
    pub bucket_size: u32,
    pub is_tied_with_above: bool,
    pub can_move_up: bool,
    pub can_move_down: bool,
}

impl From<RankBoardRow> for FfiRankBoardRow {
    fn from(row: RankBoardRow) -> Self {
        let can_move_up = row.can_move_up();
        let can_move_down = row.can_move_down();
        Self {
            entry_id: row.entry_id,
            flat_index: to_u32_saturating(row.flat_index),
            display_rank: to_u32_saturating(row.display_rank),
            bucket_index: to_u32_saturating(row.bucket_index),
            bucket_size: to_u32_saturating(row.bucket_size),
            is_tied_with_above: row.is_tied_with_above,
            can_move_up,
            can_move_down,
        }
    }
}

fn to_u32_saturating(value: usize) -> u32 {
    u32::try_from(value).unwrap_or(u32::MAX)
}

fn to_usize(value: u32) -> Option<usize> {
    usize::try_from(value).ok()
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

fn ffi_component_to_core(component: FfiEpComponent) -> Option<EpComponent> {
    let mut pairs = Vec::with_capacity(component.pairs.len());
    for pair in component.pairs {
        pairs.push((to_usize(pair.winner_idx)?, to_usize(pair.loser_idx)?));
    }
    Some(EpComponent { items: component.items, pairs })
}

#[uniffi::export]
#[must_use]
pub fn ranking_solve_ep_component(component: FfiEpComponent) -> Option<Vec<Score>> {
    let core_component = ffi_component_to_core(component)?;
    solve_ep_component(&core_component)
}

#[uniffi::export]
#[must_use]
pub fn ranking_ep_component_digest(component: FfiEpComponent) -> Vec<u8> {
    let pairs = component
        .pairs
        .into_iter()
        .map(|pair| {
            (
                to_usize(pair.winner_idx).unwrap_or(usize::MAX),
                to_usize(pair.loser_idx).unwrap_or(usize::MAX),
            )
        })
        .collect();
    let core_component = EpComponent { items: component.items, pairs };
    ep_component_digest(&core_component).to_vec()
}

#[uniffi::export]
#[must_use]
pub fn ranking_encode_ep_component_scores(scores: Vec<Score>) -> Vec<u8> {
    encode_ep_component_scores(&scores)
}

#[uniffi::export]
#[must_use]
pub fn ranking_decode_ep_component_scores(
    blob: Vec<u8>,
    stored_item_count: u32,
    expected_item_count: u32,
) -> Option<Vec<Score>> {
    decode_ep_component_scores(&blob, to_usize(stored_item_count)?, to_usize(expected_item_count)?)
}

#[uniffi::export]
#[must_use]
pub fn ranking_should_offload_ep_components(components: Vec<FfiEpComponentDims>) -> bool {
    let dims = components.into_iter().map(|c| {
        (to_usize(c.item_count).unwrap_or(usize::MAX), to_usize(c.pair_count).unwrap_or(usize::MAX))
    });
    should_offload_ep_components(dims)
}

#[uniffi::export]
#[must_use]
pub fn ranking_partition_ep_lpt_buckets(
    components: Vec<FfiEpComponentDims>,
    worker_count: u32,
) -> Vec<Vec<u32>> {
    let dims: Vec<(usize, usize)> = components
        .into_iter()
        .map(|c| {
            (
                to_usize(c.item_count).unwrap_or(usize::MAX),
                to_usize(c.pair_count).unwrap_or(usize::MAX),
            )
        })
        .collect();
    let workers = to_usize(worker_count).unwrap_or(usize::MAX);
    partition_ep_lpt_buckets(&dims, workers)
        .into_iter()
        .map(|bucket| bucket.into_iter().map(to_u32_saturating).collect())
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn ranking_infer_scores(
    item_ids: Vec<String>,
    orderings: Vec<Vec<Vec<String>>>,
) -> HashMap<String, Score> {
    infer_scores(&item_ids, &orderings)
}

#[uniffi::export]
#[must_use]
pub fn ranking_rescale_to_quantiles(
    scores: HashMap<String, Score>,
    n_quantiles: u32,
) -> HashMap<String, u32> {
    let Some(n_q) = to_usize(n_quantiles) else {
        return HashMap::new();
    };
    rescale_to_quantiles(&scores, n_q)
        .into_iter()
        .map(|(id, bucket)| (id, to_u32_saturating(bucket)))
        .collect()
}

#[uniffi::export]
#[must_use]
pub fn ranking_rescale_to_quantiles_with_uncompared(
    compared_scores: HashMap<String, Score>,
    uncompared_count: u32,
    n_quantiles: u32,
) -> FfiQuantilesWithUncompared {
    let (Some(uncompared), Some(n_q)) = (to_usize(uncompared_count), to_usize(n_quantiles)) else {
        return FfiQuantilesWithUncompared { compared: HashMap::new(), uncompared: None };
    };
    let result = rescale_to_quantiles_with_uncompared(&compared_scores, uncompared, n_q);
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
    scores: HashMap<String, Score>,
    item_ids: Vec<String>,
    max_k: u32,
    force_random_seed: bool,
    seed_pool: Option<Vec<String>>,
    options: ClusterSelectOptions,
    seed: Option<u64>,
) -> SelectedCluster {
    let cap = to_usize(max_k).unwrap_or(usize::MAX);
    select_cluster_with_seed(
        &scores,
        &item_ids,
        cap,
        force_random_seed,
        seed_pool.as_deref(),
        options,
        seed,
    )
}

#[uniffi::export]
#[must_use]
pub fn ranking_sort_item_indices_by_score_and_title(items: Vec<RankableItemRef>) -> Vec<u32> {
    sort_item_indices_by_score_and_title(&items)
}

#[uniffi::export]
#[must_use]
pub fn ranking_split_compared_band_indices(
    items: Vec<RankableItemRef>,
    has_uncompared: bool,
) -> SplitBandIndices {
    split_compared_band_indices(&items, has_uncompared)
}

#[uniffi::export]
#[must_use]
pub fn rank_board_rows(buckets: Vec<Vec<String>>) -> Vec<FfiRankBoardRow> {
    RankBoard::from_buckets(buckets).flat_rows().into_iter().map(FfiRankBoardRow::from).collect()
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
    zone: RankDropZone,
) -> Vec<Vec<String>> {
    let mut board = RankBoard::from_buckets(buckets);
    if let Some(idx) = to_usize(target_bucket_index) {
        board.drop_onto(&entry_id, idx, zone);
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
        let digest = ranking_ep_component_digest(comps[0].clone());
        assert_eq!(digest.len(), 32);
        let solved = ranking_solve_ep_component(comps[0].clone()).unwrap();
        assert_eq!(solved.len(), 3);
        let blob = ranking_encode_ep_component_scores(solved.clone());
        assert_eq!(ranking_decode_ep_component_scores(blob, 3, 3), Some(solved));
        assert!(!ranking_should_offload_ep_components(vec![FfiEpComponentDims {
            item_count: 3,
            pair_count: 3,
        }]));
        assert!(ranking_should_offload_ep_components(vec![FfiEpComponentDims {
            item_count: 40,
            pair_count: 1,
        }]));
        assert_eq!(
            ranking_partition_ep_lpt_buckets(
                vec![
                    FfiEpComponentDims { item_count: 10, pair_count: 0 },
                    FfiEpComponentDims { item_count: 20, pair_count: 0 },
                    FfiEpComponentDims { item_count: 30, pair_count: 0 },
                    FfiEpComponentDims { item_count: 20, pair_count: 0 },
                ],
                2,
            ),
            vec![vec![2], vec![1, 3, 0]]
        );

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

        let opts =
            ClusterSelectOptions { min_confusability: 0.15, unrestricted_random_seed: false };
        let cluster_a = ranking_select_cluster_prioritized(
            scores.clone(),
            items.clone(),
            3,
            false,
            None,
            opts,
            Some(42),
        );
        let cluster_b =
            ranking_select_cluster_prioritized(scores, items, 3, false, None, opts, Some(42));
        assert_eq!(cluster_a, cluster_b);

        let buckets = vec![vec![s("a")], vec![s("b")], vec![s("c")]];
        let tied = rank_board_toggle_tie_with_above(buckets, s("b"));
        assert_eq!(tied, vec![vec![s("a"), s("b")], vec![s("c")]]);
        let unchanged = rank_board_move_up(tied.clone(), s("missing"));
        assert_eq!(unchanged, tied);
        let dropped = rank_board_drop_onto(tied, s("c"), 0, RankDropZone::Before);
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

        let refs = vec![
            RankableItemRef { id: s("c00"), title: s("<i>Alpha</i>"), mean: 0.0 },
            RankableItemRef { id: s("c01"), title: s("Beta"), mean: 5.77e-6 },
            RankableItemRef { id: s("c02"), title: s("<i>Gamma</i>"), mean: -9.30e-6 },
        ];
        let sorted_indices = ranking_sort_item_indices_by_score_and_title(refs.clone());
        assert_eq!(sorted_indices, vec![0, 1, 2]);
        let split = ranking_split_compared_band_indices(refs, true);
        assert_eq!(split.above, vec![1]);
        assert_eq!(split.zero_compared, vec![0, 2]);
        assert_eq!(split.below, Vec::<u32>::new());

        let article_refs = vec![
            RankableItemRef { id: s("tb"), title: s("The Beatles"), mean: 0.0 },
            RankableItemRef { id: s("b"), title: s("Beatles"), mean: 0.0 },
            RankableItemRef { id: s("ac"), title: s("<i>A Clockwork Orange</i>"), mean: 0.0 },
            RankableItemRef { id: s("aa"), title: s("An American Tail"), mean: 0.0 },
        ];
        assert_eq!(ranking_sort_item_indices_by_score_and_title(article_refs), vec![3, 1, 0, 2]);
    }
}
