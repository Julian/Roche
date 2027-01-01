// UniFFI `#[uniffi::export]` cannot export generic `HashMap` hasher parameters across FFI.
#![expect(clippy::implicit_hasher)]

use std::collections::HashMap;

use roche_core::{
    album_completion::{
        AlbumCompletionConfig, AlbumTrackPlay, AlbumTracklistSpec, InferredAlbumCompletion,
        infer_album_completions,
    },
    ranking::{
        EntryFamiliarity, EpComponent, FAMILIARITY_CACHE_VERSION, FOCUSED_REFINE_EXTENSION_ROUNDS,
        FOCUSED_REFINE_MIN_EXTRA_ROUNDS, FocusedSessionContext, MAX_FOCUSED_CUSTOM_ROUNDS,
        RankBoard, RankBoardRow, RankClusterRequest, RankDropZone, RankableItemRef, Score,
        SelectedCluster, SplitBandIndices, decode_ep_component_scores, encode_ep_component_scores,
        ep_component_digest, extract_ep_components, focused_safety_round_cap, infer_scores,
        partition_ep_lpt_buckets, rescale_to_quantiles, rescale_to_quantiles_with_uncompared,
        select_rank_cluster_with_seed, should_offload_ep_components, solve_ep_component,
        sort_item_indices_by_score_and_title, split_compared_band_indices, validate_ordering,
    },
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

fn to_usize_saturating(value: u32) -> usize {
    to_usize(value).unwrap_or(usize::MAX)
}

impl From<FfiEpComponentDims> for (usize, usize) {
    fn from(dims: FfiEpComponentDims) -> Self {
        (to_usize_saturating(dims.item_count), to_usize_saturating(dims.pair_count))
    }
}

impl From<EpComponent> for FfiEpComponent {
    fn from(comp: EpComponent) -> Self {
        Self {
            items: comp.items,
            pairs: comp
                .pairs
                .into_iter()
                .map(|(winner_idx, loser_idx)| FfiEpPair {
                    winner_idx: to_u32_saturating(winner_idx),
                    loser_idx: to_u32_saturating(loser_idx),
                })
                .collect(),
        }
    }
}

impl From<FfiEpComponent> for EpComponent {
    fn from(component: FfiEpComponent) -> Self {
        Self {
            items: component.items,
            pairs: component
                .pairs
                .into_iter()
                .map(|pair| {
                    (to_usize_saturating(pair.winner_idx), to_usize_saturating(pair.loser_idx))
                })
                .collect(),
        }
    }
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
    extract_ep_components(&item_ids, &orderings).into_iter().map(FfiEpComponent::from).collect()
}

#[uniffi::export]
#[must_use]
pub fn ranking_solve_ep_component(component: FfiEpComponent) -> Option<Vec<Score>> {
    solve_ep_component(&EpComponent::from(component))
}

#[uniffi::export]
#[must_use]
pub fn ranking_ep_component_digest(component: FfiEpComponent) -> Vec<u8> {
    ep_component_digest(&EpComponent::from(component)).to_vec()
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
    should_offload_ep_components(components.into_iter().map(Into::into))
}

#[uniffi::export]
#[must_use]
pub fn ranking_partition_ep_lpt_buckets(
    components: Vec<FfiEpComponentDims>,
    worker_count: u32,
) -> Vec<Vec<u32>> {
    let dims: Vec<(usize, usize)> = components.into_iter().map(Into::into).collect();
    partition_ep_lpt_buckets(&dims, to_usize_saturating(worker_count))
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

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiFocusedSessionContext {
    pub focus_id: String,
    pub session_round: u32,
    pub round_cap: u32,
    pub min_rounds_before_settle: u32,
    pub bypass_settlement: bool,
    pub session_faced_ids: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct FfiRankClusterRequest {
    pub item_ids: Vec<String>,
    pub scores: HashMap<String, Score>,
    pub orderings: Vec<Vec<Vec<String>>>,
    pub max_k: u32,
    pub round_index: u32,
    pub is_priority_scope: bool,
    pub force_random_seed: bool,
    pub unrestricted_random_seed: bool,
    pub min_confusability: f64,
    pub seed_pool: Option<Vec<String>>,
    pub excluded_ids: Vec<String>,
    pub recent_uncompared_ids: Vec<String>,
    pub familiarity_signals: HashMap<String, EntryFamiliarity>,
    pub now_ms: Option<i64>,
    pub focused: Option<FfiFocusedSessionContext>,
}

impl From<FfiFocusedSessionContext> for FocusedSessionContext {
    fn from(ctx: FfiFocusedSessionContext) -> Self {
        Self {
            focus_id: ctx.focus_id,
            session_round: to_usize_saturating(ctx.session_round),
            round_cap: to_usize_saturating(ctx.round_cap),
            min_rounds_before_settle: to_usize_saturating(ctx.min_rounds_before_settle),
            bypass_settlement: ctx.bypass_settlement,
            session_faced_ids: ctx.session_faced_ids,
        }
    }
}

impl From<FfiRankClusterRequest> for RankClusterRequest {
    fn from(req: FfiRankClusterRequest) -> Self {
        Self {
            item_ids: req.item_ids,
            scores: req.scores,
            orderings: req.orderings,
            max_k: to_usize_saturating(req.max_k),
            round_index: to_usize_saturating(req.round_index),
            is_priority_scope: req.is_priority_scope,
            force_random_seed: req.force_random_seed,
            unrestricted_random_seed: req.unrestricted_random_seed,
            min_confusability: req.min_confusability,
            seed_pool: req.seed_pool,
            excluded_ids: req.excluded_ids,
            recent_uncompared_ids: req.recent_uncompared_ids,
            familiarity_signals: req.familiarity_signals,
            now_ms: req.now_ms,
            focused: req.focused.map(FocusedSessionContext::from),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiAlbumCompletionInput {
    pub album_id: String,
    pub title: String,
    pub metadata_json: String,
    pub linked_child_song_count: u32,
    pub track_plays: Vec<AlbumTrackPlay>,
    pub direct_completion_ts_ms: Vec<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FfiAlbumConsumptionSummary {
    pub album_id: String,
    pub completion_count: u32,
    pub last_completion_ms: Option<i64>,
    pub completions: Vec<InferredAlbumCompletion>,
}

#[uniffi::export]
#[must_use]
pub const fn ranking_familiarity_cache_version() -> i64 {
    FAMILIARITY_CACHE_VERSION
}

#[uniffi::export]
#[must_use]
pub fn album_infer_completions(input: FfiAlbumCompletionInput) -> FfiAlbumConsumptionSummary {
    let cfg = AlbumCompletionConfig::default();
    let spec = AlbumTracklistSpec::from_entry_metadata(
        &input.title,
        &input.metadata_json,
        to_usize_saturating(input.linked_child_song_count),
    );
    let summary =
        infer_album_completions(&spec, &input.track_plays, &input.direct_completion_ts_ms, &cfg);
    FfiAlbumConsumptionSummary {
        album_id: input.album_id,
        completion_count: summary.completion_count,
        last_completion_ms: summary.last_completion_ms,
        completions: summary.completions,
    }
}

#[uniffi::export]
#[must_use]
pub fn album_infer_completions_batch(
    inputs: Vec<FfiAlbumCompletionInput>,
) -> Vec<FfiAlbumConsumptionSummary> {
    inputs.into_iter().map(album_infer_completions).collect()
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct FfiFocusedConstants {
    pub refine_extension_rounds: u32,
    pub refine_min_extra_rounds: u32,
    pub max_custom_rounds: u32,
}

#[uniffi::export]
#[must_use]
pub fn ranking_focused_constants() -> FfiFocusedConstants {
    FfiFocusedConstants {
        refine_extension_rounds: to_u32_saturating(FOCUSED_REFINE_EXTENSION_ROUNDS),
        refine_min_extra_rounds: to_u32_saturating(FOCUSED_REFINE_MIN_EXTRA_ROUNDS),
        max_custom_rounds: to_u32_saturating(MAX_FOCUSED_CUSTOM_ROUNDS),
    }
}

#[uniffi::export]
#[must_use]
pub fn ranking_focused_safety_round_cap(max_k: u32) -> u32 {
    to_u32_saturating(focused_safety_round_cap(to_usize_saturating(max_k)))
}

#[uniffi::export]
#[must_use]
pub fn ranking_select_rank_cluster(
    request: FfiRankClusterRequest,
    seed: Option<u64>,
) -> SelectedCluster {
    let core_req = RankClusterRequest::from(request);
    select_rank_cluster_with_seed(&core_req, seed)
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

fn mutate_selected_board_entry(
    buckets: Vec<Vec<String>>,
    entry_id: &str,
    op: impl FnOnce(&mut RankBoard),
) -> Vec<Vec<String>> {
    let mut board = RankBoard::from_buckets(buckets);
    if board.select_entry_id(entry_id) {
        op(&mut board);
    }
    board.to_ordering()
}

#[uniffi::export]
#[must_use]
pub fn rank_board_move_up(buckets: Vec<Vec<String>>, entry_id: String) -> Vec<Vec<String>> {
    mutate_selected_board_entry(buckets, &entry_id, RankBoard::move_up)
}

#[uniffi::export]
#[must_use]
pub fn rank_board_move_down(buckets: Vec<Vec<String>>, entry_id: String) -> Vec<Vec<String>> {
    mutate_selected_board_entry(buckets, &entry_id, RankBoard::move_down)
}

#[uniffi::export]
#[must_use]
pub fn rank_board_toggle_tie_with_above(
    buckets: Vec<Vec<String>>,
    entry_id: String,
) -> Vec<Vec<String>> {
    mutate_selected_board_entry(buckets, &entry_id, RankBoard::toggle_tie_with_above)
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
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    fn s(value: &str) -> String {
        value.to_owned()
    }

    #[test]
    fn ffi_ranking_roundtrip_and_board_ops() {
        assert!(ranking_validate_ordering(vec![vec![s("a")], vec![s("b")]]).is_ok());
        assert!(ranking_validate_ordering(vec![vec![s("a")]]).is_err());

        let items = vec![s("a"), s("b"), s("c")];
        let orderings = vec![vec![vec![s("a")], vec![s("b")], vec![s("c")]]];
        let scores = ranking_infer_scores(items.clone(), orderings.clone());
        assert!(scores["a"].mean > scores["b"].mean);
        assert!(scores["b"].mean > scores["c"].mean);

        let comps = ranking_extract_ep_components(items, orderings);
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

        let q_uncomp = ranking_rescale_to_quantiles_with_uncompared(scores, 4, 5);
        assert!(q_uncomp.uncompared.is_some());
        assert_eq!(q_uncomp.compared.len(), 3);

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

    #[test]
    fn ffi_ranking_select_rank_cluster_and_safety_cap() {
        assert_eq!(ranking_focused_safety_round_cap(2), 14);
        assert_eq!(ranking_focused_safety_round_cap(3), 12);
        assert_eq!(ranking_focused_safety_round_cap(5), 10);
        assert_eq!(
            ranking_focused_constants(),
            FfiFocusedConstants {
                refine_extension_rounds: to_u32_saturating(FOCUSED_REFINE_EXTENSION_ROUNDS),
                refine_min_extra_rounds: to_u32_saturating(FOCUSED_REFINE_MIN_EXTRA_ROUNDS),
                max_custom_rounds: to_u32_saturating(MAX_FOCUSED_CUSTOM_ROUNDS),
            }
        );

        let items = vec![s("a"), s("b"), s("c")];
        let orderings = vec![vec![vec![s("a")], vec![s("b")], vec![s("c")]]];
        let scores = ranking_infer_scores(items.clone(), orderings.clone());

        let req = FfiRankClusterRequest {
            item_ids: items.clone(),
            scores: scores.clone(),
            orderings: orderings.clone(),
            max_k: 3,
            round_index: 0,
            is_priority_scope: false,
            force_random_seed: false,
            unrestricted_random_seed: false,
            min_confusability: 0.15,
            seed_pool: None,
            excluded_ids: Vec::new(),
            recent_uncompared_ids: Vec::new(),
            familiarity_signals: HashMap::new(),
            now_ms: None,
            focused: None,
        };
        let cluster_a = ranking_select_rank_cluster(req.clone(), Some(42));
        let cluster_b = ranking_select_rank_cluster(req, Some(42));
        assert_eq!(cluster_a, cluster_b);
        assert_eq!(cluster_a.settlement_reason, None);
        assert_eq!(cluster_a.ordered_ids.len(), 3);

        let settled_req = FfiRankClusterRequest {
            item_ids: items,
            scores,
            orderings,
            max_k: 3,
            round_index: 0,
            is_priority_scope: false,
            force_random_seed: false,
            unrestricted_random_seed: false,
            min_confusability: 0.15,
            seed_pool: None,
            excluded_ids: Vec::new(),
            recent_uncompared_ids: Vec::new(),
            familiarity_signals: HashMap::new(),
            now_ms: None,
            focused: Some(FfiFocusedSessionContext {
                focus_id: s("a"),
                session_round: 12,
                round_cap: 0,
                min_rounds_before_settle: 0,
                bypass_settlement: false,
                session_faced_ids: Vec::new(),
            }),
        };
        let settled = ranking_select_rank_cluster(settled_req, Some(42));
        assert_eq!(settled.ordered_ids, Vec::<String>::new());
        assert_eq!(
            settled.settlement_reason,
            Some(roche_core::ranking::FocusedSettlementReason::SafetyCap)
        );

        // Extreme / malformed FFI inputs (`u32::MAX`, `NaN`, non-finite scores) must never panic
        // or over-allocate.
        let extreme_req = FfiRankClusterRequest {
            item_ids: vec![s("a"), s("b"), s("c")],
            scores: HashMap::from([
                (s("a"), Score { mean: f64::NAN, variance: f64::INFINITY }),
                (s("b"), Score { mean: f64::NEG_INFINITY, variance: -2.0 }),
                (s("c"), Score { mean: 0.2, variance: 0.5 }),
            ]),
            orderings: Vec::new(),
            max_k: u32::MAX,
            round_index: 0,
            is_priority_scope: false,
            force_random_seed: false,
            unrestricted_random_seed: false,
            min_confusability: f64::NAN,
            seed_pool: None,
            excluded_ids: Vec::new(),
            recent_uncompared_ids: Vec::new(),
            familiarity_signals: HashMap::new(),
            now_ms: None,
            focused: None,
        };
        let extreme = ranking_select_rank_cluster(extreme_req, Some(7));
        assert_eq!(extreme.ordered_ids.len(), 3);
    }

    #[test]
    fn ffi_album_infer_completions_batch_and_cache_version() {
        assert_eq!(ranking_familiarity_cache_version(), FAMILIARITY_CACHE_VERSION);
        let batch = album_infer_completions_batch(vec![FfiAlbumCompletionInput {
            album_id: s("alb-1"),
            title: s("Test Album"),
            metadata_json: s(
                r#"{"tracks":[{"title":"1"},{"title":"2"},{"title":"3"},{"title":"4"}]}"#,
            ),
            linked_child_song_count: 4,
            track_plays: vec![
                AlbumTrackPlay { track_id: s("t1"), ts_ms: 1_000 },
                AlbumTrackPlay { track_id: s("t2"), ts_ms: 2_000 },
                AlbumTrackPlay { track_id: s("t3"), ts_ms: 3_000 },
            ],
            direct_completion_ts_ms: Vec::new(),
        }]);
        assert_eq!(batch.len(), 1);
        assert_eq!(batch[0].album_id, "alb-1");
        assert_eq!(batch[0].completion_count, 1);
        assert_eq!(batch[0].last_completion_ms, Some(3_000));

        // Direct single-album call with direct completion, malformed metadata, and u32::MAX count.
        let single = album_infer_completions(FfiAlbumCompletionInput {
            album_id: s("alb-2"),
            title: s("Broken Meta"),
            metadata_json: s("{invalid"),
            linked_child_song_count: u32::MAX,
            track_plays: Vec::new(),
            direct_completion_ts_ms: vec![5_000],
        });
        assert_eq!(single.completion_count, 1);
        assert_eq!(single.last_completion_ms, Some(5_000));
        assert!(single.completions[0].is_direct_log);

        // FFI rank cluster with non-empty familiarity signals and extreme play_count.
        let fam_req = FfiRankClusterRequest {
            item_ids: vec![s("fav"), s("obscure"), s("peer")],
            scores: HashMap::from([
                (s("fav"), Score { mean: 0.2, variance: 0.8 }),
                (s("obscure"), Score { mean: 0.2, variance: 0.8 }),
                (s("peer"), Score { mean: 0.1, variance: 0.5 }),
            ]),
            orderings: vec![
                vec![vec![s("fav")], vec![s("peer")]],
                vec![vec![s("obscure")], vec![s("peer")]],
            ],
            max_k: 2,
            round_index: 0,
            is_priority_scope: false,
            force_random_seed: false,
            unrestricted_random_seed: false,
            min_confusability: 0.15,
            seed_pool: None,
            excluded_ids: Vec::new(),
            recent_uncompared_ids: Vec::new(),
            familiarity_signals: HashMap::from([(
                s("fav"),
                EntryFamiliarity {
                    play_count: u32::MAX,
                    last_consumed_ms: Some(1_700_000_000_000),
                },
            )]),
            now_ms: Some(1_700_000_100_000),
            focused: None,
        };
        let fam_sel = ranking_select_rank_cluster(fam_req, Some(13));
        assert_eq!(fam_sel.priority_ids.first().map(String::as_str), Some("fav"));
    }
}
