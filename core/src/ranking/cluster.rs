use std::{
    collections::{HashMap, HashSet},
    hash::BuildHasher,
    sync::atomic::{AtomicU64, Ordering},
    time::{SystemTime, UNIX_EPOCH},
};

use super::{
    MAX_K_DEFAULT, MIN_CONFUSABILITY, MIN_K, Score,
    math::{SQRT2, cody_erfc},
};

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

    #[allow(clippy::cast_precision_loss)]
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
    let diff_var = a.variance + b.variance;
    if diff_var <= 0.0 {
        return if (a.mean - b.mean).abs() <= f64::EPSILON { 0.5 } else { 0.0 };
    }
    let z = (a.mean - b.mean).abs() / diff_var.sqrt();
    0.5 * cody_erfc(z / SQRT2)
}

/// Selected comparison cluster in both display order and selection-priority order.
///
/// `ordered_ids` is sorted by descending posterior mean, while `priority_ids` preserves
/// `[seed, most_confusable, ...]` so UIs can safely shrink cluster width without dropping
/// the seed/focus item or biasing against lower-ranked items.
#[derive(Debug, Clone, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct SelectedCluster {
    pub ordered_ids: Vec<String>,
    pub priority_ids: Vec<String>,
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

/// Options governing cluster seed selection and neighbor confusability filtering.
#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ClusterSelectOptions {
    /// Minimum pairwise confusability required to include a neighbor in the cluster.
    pub min_confusability: f64,
    /// When `true` alongside `force_random_seed`, pick uniformly across all eligible candidates
    /// instead of restricting the random seed pool to the highest-variance `max(cap, MAX_K_DEFAULT)` items.
    pub unrestricted_random_seed: bool,
}

impl Default for ClusterSelectOptions {
    fn default() -> Self {
        Self { min_confusability: MIN_CONFUSABILITY, unrestricted_random_seed: false }
    }
}

/// Selects a cluster of up to `max_k` items along with its selection-priority order
/// (`[seed, highest confusability neighbor, ...]`), returning `< 2` items when settled.
pub fn select_cluster_prioritized<T: AsRef<str>, S: BuildHasher>(
    scores: &HashMap<String, Score, S>,
    item_ids: &[T],
    max_k: usize,
    force_random_seed: bool,
    seed_pool: Option<&[String]>,
    rng: &mut ClusterRng,
) -> SelectedCluster {
    select_cluster_prioritized_with_options(
        scores,
        item_ids,
        max_k,
        force_random_seed,
        seed_pool,
        ClusterSelectOptions::default(),
        rng,
    )
}

/// Selects a cluster with explicit [`ClusterSelectOptions`] (e.g. relaxed confusability floor
/// or unrestricted random seeding during skip retries).
fn select_cluster_prioritized_with_options<T: AsRef<str>, S: BuildHasher>(
    scores: &HashMap<String, Score, S>,
    item_ids: &[T],
    max_k: usize,
    force_random_seed: bool,
    seed_pool: Option<&[String]>,
    options: ClusterSelectOptions,
    rng: &mut ClusterRng,
) -> SelectedCluster {
    let cap = max_k.max(MIN_K);
    if item_ids.is_empty() {
        return SelectedCluster { ordered_ids: Vec::new(), priority_ids: Vec::new() };
    }

    let pool_set: Option<HashSet<&str>> =
        seed_pool.map(|pool| pool.iter().map(String::as_str).collect());

    let seed_id: &str = if force_random_seed {
        if options.unrestricted_random_seed {
            let candidates: Vec<&str> = item_ids
                .iter()
                .map(AsRef::as_ref)
                .filter(|id| pool_set.as_ref().is_none_or(|set| set.contains(id)))
                .collect();
            if candidates.is_empty() {
                return SelectedCluster { ordered_ids: Vec::new(), priority_ids: Vec::new() };
            }
            let pick = rng.next_index(candidates.len());
            candidates[pick]
        } else {
            let top_k = cap.max(MAX_K_DEFAULT);
            let mut top: Vec<(f64, f64, &str)> = Vec::with_capacity(top_k);
            for raw_id in item_ids {
                let id = raw_id.as_ref();
                if pool_set.as_ref().is_some_and(|set| !set.contains(id)) {
                    continue;
                }
                let var = scores.get(id).copied().unwrap_or_default().variance;
                insert_top_k_desc(&mut top, top_k, (var, rng.next_f64(), id));
            }
            if top.is_empty() {
                return SelectedCluster { ordered_ids: Vec::new(), priority_ids: Vec::new() };
            }
            let pick = rng.next_index(top.len());
            top[pick].2
        }
    } else {
        let mut best: Option<(f64, f64, &str)> = None;
        for raw_id in item_ids {
            let id = raw_id.as_ref();
            if pool_set.as_ref().is_some_and(|set| !set.contains(id)) {
                continue;
            }
            let var = scores.get(id).copied().unwrap_or_default().variance;
            let tie = rng.next_f64();
            if best.is_none_or(|b| var.total_cmp(&b.0).then_with(|| tie.total_cmp(&b.1)).is_gt()) {
                best = Some((var, tie, id));
            }
        }
        match best {
            Some((_, _, id)) => id,
            None => return SelectedCluster { ordered_ids: Vec::new(), priority_ids: Vec::new() },
        }
    };

    let seed_score = scores.get(seed_id).copied().unwrap_or_default();
    let default_conf = confusability(seed_score, Score::default());
    let needed = cap.saturating_sub(1);
    let mut top_neighbors: Vec<(f64, f64, &str)> = Vec::with_capacity(needed);
    if needed > 0 {
        for raw_id in item_ids {
            let id = raw_id.as_ref();
            if id == seed_id {
                continue;
            }
            let conf = match scores.get(id) {
                Some(&cand_score) => confusability(seed_score, cand_score),
                None => default_conf,
            };
            if conf < options.min_confusability {
                continue;
            }
            insert_top_k_desc(&mut top_neighbors, needed, (conf, rng.next_f64(), id));
        }
    }

    let mut priority_ids = Vec::with_capacity(1 + top_neighbors.len());
    priority_ids.push(seed_id.to_owned());
    for (_, _, cand_id) in top_neighbors {
        priority_ids.push(cand_id.to_owned());
    }

    let mut ordered_ids = priority_ids.clone();
    ordered_ids.sort_by(|a, b| {
        let sa = scores.get(a).copied().unwrap_or_default().mean;
        let sb = scores.get(b).copied().unwrap_or_default().mean;
        sb.total_cmp(&sa).then_with(|| a.cmp(b))
    });
    SelectedCluster { ordered_ids, priority_ids }
}

/// Selects a cluster with explicit [`ClusterSelectOptions`], seeding a deterministic [`ClusterRng`]
/// when `seed` is `Some` or using system-time entropy when `None`.
#[must_use]
pub fn select_cluster_with_seed<T: AsRef<str>, S: BuildHasher>(
    scores: &HashMap<String, Score, S>,
    item_ids: &[T],
    max_k: usize,
    force_random_seed: bool,
    seed_pool: Option<&[String]>,
    options: ClusterSelectOptions,
    seed: Option<u64>,
) -> SelectedCluster {
    let mut rng = seed.map_or_else(ClusterRng::from_system_time, ClusterRng::from_seed);
    select_cluster_prioritized_with_options(
        scores,
        item_ids,
        max_k,
        force_random_seed,
        seed_pool,
        options,
        &mut rng,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn options_support_relaxed_confusability_and_unrestricted_random_seed() {
        let items: Vec<String> = (0..8).map(|i| format!("i{i}")).collect();
        let mut scores = HashMap::new();
        for (idx, id) in items.iter().enumerate() {
            let mean = if idx == 0 { 10.0 } else { -10.0 };
            let variance = 0.05 + f64::from(u32::try_from(idx).unwrap_or(0)) * 0.1;
            scores.insert(id.clone(), Score { mean, variance });
        }

        let mut rng = ClusterRng::from_seed(11);
        let focus = vec!["i0".to_owned()];
        let strict = select_cluster_prioritized(&scores, &items, 3, false, Some(&focus), &mut rng);
        assert_eq!(strict.ordered_ids, vec!["i0".to_owned()]);

        let relaxed = select_cluster_prioritized_with_options(
            &scores,
            &items,
            3,
            false,
            Some(&focus),
            ClusterSelectOptions { min_confusability: 0.0, unrestricted_random_seed: false },
            &mut rng,
        );
        assert_eq!(relaxed.ordered_ids.len(), 3);
        assert_eq!(relaxed.priority_ids[0], "i0");

        let mut seen = HashSet::new();
        for _ in 0..120 {
            let sel = select_cluster_prioritized_with_options(
                &scores,
                &items,
                2,
                true,
                None,
                ClusterSelectOptions { min_confusability: 0.0, unrestricted_random_seed: true },
                &mut rng,
            );
            seen.insert(sel.priority_ids[0].clone());
        }
        assert!(seen.contains("i0"), "unrestricted random seed should sample lowest-variance item");
    }

    #[test]
    fn select_cluster_with_seed_matches_cluster_rng_deterministically() {
        let items: Vec<String> = (0..6).map(|i| format!("i{i}")).collect();
        let scores: HashMap<String, Score> =
            items.iter().map(|id| (id.clone(), Score::default())).collect();
        let opts = ClusterSelectOptions::default();

        let seeded_a = select_cluster_with_seed(&scores, &items, 3, true, None, opts, Some(42));
        let seeded_b = select_cluster_with_seed(&scores, &items, 3, true, None, opts, Some(42));
        let mut expected_rng = ClusterRng::from_seed(42);
        let expected = select_cluster_prioritized_with_options(
            &scores,
            &items,
            3,
            true,
            None,
            opts,
            &mut expected_rng,
        );
        assert_eq!(seeded_a, expected);
        assert_eq!(seeded_a, seeded_b);

        let unseeded = select_cluster_with_seed(&scores, &items, 3, false, None, opts, None);
        assert_eq!(unseeded.ordered_ids.len(), 3);
    }
}
