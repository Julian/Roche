// Standard IEEE-754 floating-point evaluation order (without hardware FMA fusion) is preserved
// intentionally so EP inference matches Python (`choix`) and Kotlin (`EpRankingEngine`) to 1e-12.
#![expect(clippy::similar_names, clippy::suboptimal_flops, clippy::suspicious_operation_groupings)]

mod bands;
mod board;
mod cache;
mod cluster;
mod ep;
mod familiarity;
mod history;
mod math;
mod quantiles;

use serde::{Deserialize, Serialize};

pub use self::{
    bands::{
        RankableItemRef, SplitBandIndices, ZeroSplitBands, cmp_title_id_ascii,
        sort_item_indices_by_score_and_title, split_compared_band_indices,
        split_compared_bands_around_zero_by,
    },
    board::{RankBoard, RankBoardRow, RankDropZone},
    cache::{
        EpComponentDigest, decode_ep_component_scores, encode_ep_component_scores,
        ep_component_digest, partition_ep_lpt_buckets, should_offload_ep_components,
    },
    cluster::{
        ClusterRng, FocusedSessionContext, FocusedSettlementReason, RankClusterRequest,
        SelectedCluster, select_rank_cluster, select_rank_cluster_with_seed,
    },
    ep::{EpComponent, extract_ep_components, infer_scores, solve_ep_component, validate_ordering},
    familiarity::{EntryFamiliarity, FAMILIARITY_CACHE_VERSION},
    quantiles::{
        QuantilesWithUncompared, rescale_to_quantiles, rescale_to_quantiles_with_uncompared,
        sort_by_score_with_ties,
    },
};
pub use crate::domain::{
    FOCUSED_REFINE_EXTENSION_ROUNDS, FOCUSED_REFINE_MIN_EXTRA_ROUNDS, MAX_FOCUSED_CUSTOM_ROUNDS,
    focused_safety_round_cap,
};

const EP_SOLVER_VERSION: u32 = 1;
const PRIOR_ALPHA: f64 = 1.0;
const COLD_START_VARIANCE: f64 = 1.0 / PRIOR_ALPHA;
pub const MIN_K: usize = 2;
pub const MAX_K_DEFAULT: usize = 5;
pub(crate) const MAX_COMPARISON_WIDTH: usize = 64;
pub const MIN_CONFUSABILITY: f64 = 0.15;
pub const RANDOM_SEED_EVERY: usize = 5;
pub const N_QUANTILES: usize = 5;
const TIER_LETTERS: [char; N_QUANTILES] = ['D', 'C', 'B', 'A', 'S'];
pub(crate) const MEAN_TIE_EPSILON: f64 = 1e-5;

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS), ts(rename = "RankingScore"))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct Score {
    pub mean: f64,
    pub variance: f64,
}

impl Default for Score {
    fn default() -> Self {
        Self { mean: 0.0, variance: COLD_START_VARIANCE }
    }
}

/// Sanitizes an untrusted [`Score`]: non-finite `mean` maps to `0.0`, non-finite `variance` maps
/// to [`COLD_START_VARIANCE`], and negative `variance` clamps to `0.0`.
#[must_use]
pub(super) const fn sanitize_score(score: Score) -> Score {
    Score {
        mean: if score.mean.is_finite() { score.mean } else { 0.0 },
        variance: if score.variance.is_finite() {
            score.variance.max(0.0)
        } else {
            COLD_START_VARIANCE
        },
    }
}

#[expect(clippy::cast_precision_loss)]
pub(super) const fn usize_to_f64(value: usize) -> f64 {
    value as f64
}

#[must_use]
pub const fn tier_label(quantile: usize) -> char {
    if quantile < N_QUANTILES { TIER_LETTERS[quantile] } else { 'S' }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use std::collections::{HashMap, HashSet};

    use super::{
        cluster::confusability,
        math::{match_moments_logit, max_finite_site_delta},
        *,
    };

    #[derive(Debug, Deserialize)]
    struct EpVectorCase {
        name: String,
        items: Vec<String>,
        orderings: Vec<Vec<Vec<String>>>,
        expected_scores: HashMap<String, Score>,
        expected_quantiles: HashMap<String, usize>,
        expected_first_pair_confusability: f64,
    }

    #[derive(Debug, Deserialize)]
    struct EpGoldenFile {
        ep_cases: Vec<EpVectorCase>,
    }

    #[test]
    fn test_ep_ranking_matches_golden_vectors() {
        let raw = include_str!("../../../testdata/ep_ranking_vectors.json");
        let parsed: EpGoldenFile = serde_json::from_str(raw).unwrap();
        assert!(parsed.ep_cases.len() >= 9);

        for case in parsed.ep_cases {
            let scores = infer_scores(&case.items, &case.orderings);
            for (id, expected) in &case.expected_scores {
                let actual = scores.get(id).unwrap();
                assert!(
                    actual.mean.is_finite()
                        && actual.variance.is_finite()
                        && actual.variance >= 0.0,
                    "case '{}' item '{}' produced non-finite or negative variance: {:?}",
                    case.name,
                    id,
                    actual
                );
                assert!(
                    (actual.mean - expected.mean).abs() <= 1e-6,
                    "case '{}' item '{}' mean mismatch: actual={} expected={}",
                    case.name,
                    id,
                    actual.mean,
                    expected.mean
                );
                assert!(
                    (actual.variance - expected.variance).abs() <= 1e-6,
                    "case '{}' item '{}' variance mismatch: actual={} expected={}",
                    case.name,
                    id,
                    actual.variance,
                    expected.variance
                );
            }

            let quantiles = rescale_to_quantiles(&scores, N_QUANTILES);
            assert_eq!(
                quantiles, case.expected_quantiles,
                "case '{}' quantile mismatch",
                case.name
            );

            let first = scores[&case.items[0]];
            let second = scores[&case.items[1]];
            let conf = confusability(first, second);
            assert!(
                (conf - case.expected_first_pair_confusability).abs() <= 1e-6,
                "case '{}' confusability mismatch: actual={} expected={}",
                case.name,
                conf,
                case.expected_first_pair_confusability
            );
        }
    }

    #[test]
    fn test_select_cluster_focus_terminates_when_settled() {
        let items = vec!["a".to_owned(), "b".to_owned(), "c".to_owned()];
        let mut scores = HashMap::new();
        scores.insert("a".to_owned(), Score { mean: 5.0, variance: 0.1 });
        scores.insert("b".to_owned(), Score { mean: 0.0, variance: 0.1 });
        scores.insert("c".to_owned(), Score { mean: -5.0, variance: 0.1 });

        let mut rng = ClusterRng::from_system_time();
        let req = RankClusterRequest {
            item_ids: items,
            scores,
            max_k: 5,
            focused: Some(FocusedSessionContext {
                focus_id: "a".to_owned(),
                session_round: 0,
                ..Default::default()
            }),
            ..Default::default()
        };
        let sel = select_rank_cluster(&req, &mut rng);
        assert!(sel.ordered_ids.len() < MIN_K);
        assert_eq!(sel.settlement_reason, Some(FocusedSettlementReason::NoConfusablePeers));
    }

    #[test]
    fn test_sort_by_score_with_ties_groups_epsilon_bands() {
        let mut items = vec![
            ("id-z", "Zebra"),
            ("id-low", "Aardvark"),
            ("id-a", "alpha"),
            ("id-unscored-b", "Beta"),
            ("id-unscored-a", "Alpha"),
        ];
        let scores = HashMap::from([
            ("id-z".to_owned(), Score { mean: 1.0, variance: 0.2 }),
            ("id-a".to_owned(), Score { mean: 1.0 - MEAN_TIE_EPSILON * 0.5, variance: 0.2 }),
            ("id-low".to_owned(), Score { mean: -1.0, variance: 0.2 }),
        ]);

        sort_by_score_with_ties(
            &mut items,
            &scores,
            |&(id, _)| id,
            |a, b| a.1.to_lowercase().cmp(&b.1.to_lowercase()).then_with(|| a.0.cmp(b.0)),
        );

        let ordered_ids: Vec<&str> = items.iter().map(|&(id, _)| id).collect();
        assert_eq!(ordered_ids, vec!["id-a", "id-z", "id-unscored-a", "id-unscored-b", "id-low"]);
    }

    #[test]
    fn test_validate_ordering_caps_comparison_width() {
        let ok: Vec<Vec<String>> =
            (0..MAX_COMPARISON_WIDTH).map(|i| vec![format!("e{i}")]).collect();
        assert!(validate_ordering(&ok).is_ok());

        let too_wide: Vec<Vec<String>> =
            (0..=MAX_COMPARISON_WIDTH).map(|i| vec![format!("e{i}")]).collect();
        assert!(validate_ordering(&too_wide).is_err());
    }

    #[test]
    fn test_match_moments_logit_and_site_delta_resist_nan_poisoning() {
        for mean_cav in [-1000.0, -50.0, 50.0, 1000.0] {
            let (lp, dlp, d2lp) = match_moments_logit(mean_cav, 1.0);
            assert!(lp.is_finite(), "logpart non-finite for mean_cav={mean_cav}: {lp}");
            assert!(dlp.is_finite(), "dlogpart non-finite for mean_cav={mean_cav}: {dlp}");
            assert!(d2lp.is_finite(), "d2logpart non-finite for mean_cav={mean_cav}: {d2lp}");
        }

        assert!(max_finite_site_delta(&[f64::NAN], &[0.0], &[0.0], &[0.0]).is_none());
        assert!(max_finite_site_delta(&[0.0], &[0.0], &[f64::INFINITY], &[0.0]).is_none());
        assert_eq!(max_finite_site_delta(&[0.1], &[0.0], &[0.0], &[0.2]), Some(0.2));
    }

    #[test]
    fn test_confusability_zero_variance_parity() {
        let base = Score { mean: 1.0, variance: 0.0 };
        let within_eps = Score { mean: 1.0 + f64::EPSILON * 0.5, variance: 0.0 };
        let outside_eps = Score { mean: 1.0 + 1e-12, variance: 0.0 };
        assert!((confusability(base, within_eps) - 0.5).abs() <= f64::EPSILON);
        assert!((confusability(base, outside_eps) - 0.0).abs() <= f64::EPSILON);
    }

    #[test]
    fn test_select_cluster_prioritized_preserves_seed_and_confusability_order() {
        let items: Vec<String> =
            ["focus", "hi", "near1", "near2", "far"].into_iter().map(ToOwned::to_owned).collect();
        let scores = HashMap::from([
            ("focus".to_owned(), Score { mean: -0.4, variance: 0.8 }),
            ("hi".to_owned(), Score { mean: 0.45, variance: 0.3 }),
            ("near1".to_owned(), Score { mean: -0.35, variance: 0.4 }),
            ("near2".to_owned(), Score { mean: 0.1, variance: 0.4 }),
            ("far".to_owned(), Score { mean: 0.3, variance: 0.2 }),
        ]);

        let mut rng = ClusterRng::from_seed(7);
        let req = RankClusterRequest {
            item_ids: items,
            scores,
            max_k: 5,
            focused: Some(FocusedSessionContext {
                focus_id: "focus".to_owned(),
                session_round: 0,
                ..Default::default()
            }),
            ..Default::default()
        };
        let sel = select_rank_cluster(&req, &mut rng);

        // Display order sorts descending by posterior mean, placing `focus` near the bottom...
        assert_eq!(sel.ordered_ids.first().map(String::as_str), Some("hi"));
        assert_eq!(sel.ordered_ids.last().map(String::as_str), Some("focus"));
        // ...while selection-priority order always keeps `focus` at index 0 and orders neighbors
        // by descending confusability so shrinking to k=2 or k=3 drops least-informative items.
        assert_eq!(sel.priority_ids[0], "focus");
        assert_eq!(sel.priority_ids[1], "near1");
        assert_eq!(sel.priority_ids[2], "near2");
    }

    #[test]
    fn test_select_cluster_force_random_seed_explores_beyond_k2() {
        let items: Vec<String> = (0..6).map(|i| format!("i{i}")).collect();
        let scores: HashMap<String, Score> = (0..6)
            .map(|i| (format!("i{i}"), Score { mean: 0.0, variance: 1.0 - f64::from(i) * 0.05 }))
            .collect();

        let mut rng = ClusterRng::from_seed(42);
        let mut seen_seeds = HashSet::new();
        for _ in 0..80 {
            let req = RankClusterRequest {
                item_ids: items.clone(),
                scores: scores.clone(),
                max_k: 2,
                force_random_seed: true,
                ..Default::default()
            };
            let sel = select_rank_cluster(&req, &mut rng);
            assert_eq!(sel.ordered_ids.len(), 2);
            seen_seeds.insert(sel.priority_ids[0].clone());
        }
        assert!(
            seen_seeds.len() >= 4,
            "expected force_random_seed to explore across all compared items, saw {seen_seeds:?}"
        );
    }

    #[test]
    fn test_rescale_to_quantiles_with_uncompared_matches_full_rescale_bit_for_bit() {
        let cases: Vec<(Vec<(&str, f64)>, usize)> = vec![
            (vec![], 0),
            (vec![], 1),
            (vec![], 50),
            (vec![("a", 0.5)], 0),
            (vec![("a", 0.5)], 10),
            (vec![("a", -0.5)], 10),
            (vec![("a", 1.2), ("b", 0.4), ("c", 0.0), ("d", -0.3), ("e", -1.1)], 100),
            // Tie-chaining right around `0.0` within and outside `MEAN_TIE_EPSILON`.
            (vec![("neg_near", -MEAN_TIE_EPSILON * 0.5), ("pos_near", MEAN_TIE_EPSILON * 0.6)], 25),
            (vec![("neg_far", -MEAN_TIE_EPSILON * 2.0), ("pos_near", MEAN_TIE_EPSILON * 0.5)], 25),
        ];
        for (compared_list, uncompared_count) in cases {
            let compared_scores: HashMap<String, Score> = compared_list
                .iter()
                .map(|&(id, mean)| (id.to_owned(), Score { mean, variance: 0.5 }))
                .collect();
            let mut full_scores = compared_scores.clone();
            for i in 0..uncompared_count {
                full_scores.insert(format!("uncompared-{i:04}"), Score::default());
            }
            let expected = rescale_to_quantiles(&full_scores, N_QUANTILES);
            let actual = rescale_to_quantiles_with_uncompared(
                &compared_scores,
                uncompared_count,
                N_QUANTILES,
            );
            for id in compared_scores.keys() {
                assert_eq!(
                    actual.compared.get(id),
                    expected.get(id),
                    "mismatch for compared id {id} with uncompared={uncompared_count}"
                );
            }
            for i in 0..uncompared_count {
                let uid = format!("uncompared-{i:04}");
                assert_eq!(
                    actual.uncompared,
                    expected.get(&uid).copied(),
                    "mismatch for uncompared {uid} with uncompared={uncompared_count}"
                );
            }
            if uncompared_count == 0 {
                assert_eq!(actual.uncompared, None);
            }
        }
    }

    #[test]
    fn test_extract_ep_components_isolates_unrelated_components_and_preserves_bridges() {
        let orderings = vec![
            vec![
                vec!["album_a".to_owned()],
                vec!["album_b".to_owned()],
                vec!["album_c".to_owned()],
            ],
            vec![vec!["artist_1".to_owned()], vec!["artist_2".to_owned()]],
            vec![vec!["artist_3".to_owned()], vec!["bridge_work".to_owned()]],
            vec![vec!["bridge_work".to_owned()], vec!["artist_4".to_owned()]],
        ];

        // Querying only artist IDs must skip the unrelated album component while retaining
        // transitive bridges through `bridge_work`.
        let artist_targets = vec![
            "artist_1".to_owned(),
            "artist_2".to_owned(),
            "artist_3".to_owned(),
            "artist_4".to_owned(),
        ];
        let comps = extract_ep_components(&artist_targets, &orderings);
        assert_eq!(comps.len(), 2);
        assert_eq!(comps[0].items, vec!["artist_1", "artist_2"]);
        assert_eq!(comps[1].items, vec!["artist_3", "artist_4", "bridge_work"]);

        // Component-by-component solve matches `infer_scores` bit-for-bit.
        let direct = infer_scores(&artist_targets, &orderings);
        let mut from_comps = HashMap::new();
        for comp in &comps {
            let solved = solve_ep_component(comp).unwrap();
            for (id, score) in comp.items.iter().zip(solved) {
                from_comps.insert(id.clone(), score);
            }
        }
        for id in &artist_targets {
            assert_eq!(from_comps.get(id), direct.get(id));
        }

        // Unrelated album component key stays identical when a new artist comparison is appended.
        let album_before = extract_ep_components(&["album_a".to_owned()], &orderings);
        let mut with_extra_artist = orderings;
        with_extra_artist.push(vec![vec!["artist_5".to_owned()], vec!["artist_6".to_owned()]]);
        let album_after = extract_ep_components(&["album_a".to_owned()], &with_extra_artist);
        assert_eq!(album_before, album_after);

        // Out-of-bounds or self-loop pair indices in manually constructed components fail gracefully with None.
        let invalid =
            EpComponent { items: vec!["a".to_owned(), "b".to_owned()], pairs: vec![(0, 2)] };
        assert!(solve_ep_component(&invalid).is_none());
        let self_loop =
            EpComponent { items: vec!["a".to_owned(), "b".to_owned()], pairs: vec![(0, 0)] };
        assert!(solve_ep_component(&self_loop).is_none());
    }
}
