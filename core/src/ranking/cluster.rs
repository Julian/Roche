use std::{
    collections::{HashMap, HashSet},
    hash::BuildHasher,
};

use rand::{Rng, RngExt};

use super::{
    MAX_K_DEFAULT, MIN_CONFUSABILITY, MIN_K, Score,
    math::{SQRT2, cody_erfc},
};

/// Posterior probability that the apparently-worse item is actually better (`0.5` = uncertain, `0` = separated).
#[must_use]
pub fn confusability(a: Score, b: Score) -> f64 {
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
pub struct SelectedCluster {
    pub ordered_ids: Vec<String>,
    pub priority_ids: Vec<String>,
}

/// Selects a cluster of up to `max_k` items to compare next, returning `< 2` items when settled.
pub fn select_cluster<R: Rng + ?Sized, S: BuildHasher>(
    scores: &HashMap<String, Score, S>,
    item_ids: &[String],
    max_k: usize,
    force_random_seed: bool,
    seed_pool: Option<&[String]>,
    rng: &mut R,
) -> Vec<String> {
    select_cluster_prioritized(scores, item_ids, max_k, force_random_seed, seed_pool, rng)
        .ordered_ids
}

/// Selects a cluster of up to `max_k` items along with its selection-priority order
/// (`[seed, highest confusability neighbor, ...]`).
pub fn select_cluster_prioritized<R: Rng + ?Sized, S: BuildHasher>(
    scores: &HashMap<String, Score, S>,
    item_ids: &[String],
    max_k: usize,
    force_random_seed: bool,
    seed_pool: Option<&[String]>,
    rng: &mut R,
) -> SelectedCluster {
    select_cluster_prioritized_generic(scores, item_ids, max_k, force_random_seed, seed_pool, rng)
}

/// Zero-copy slice variant of [`select_cluster_prioritized`] accepting `&[&str]` candidate pools
/// so filtered/retry pools avoid cloning thousands of item ID strings.
pub fn select_cluster_prioritized_refs<R: Rng + ?Sized, S: BuildHasher>(
    scores: &HashMap<String, Score, S>,
    item_ids: &[&str],
    max_k: usize,
    force_random_seed: bool,
    seed_pool: Option<&[String]>,
    rng: &mut R,
) -> SelectedCluster {
    select_cluster_prioritized_generic(scores, item_ids, max_k, force_random_seed, seed_pool, rng)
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

fn select_cluster_prioritized_generic<T: AsRef<str>, R: Rng + ?Sized, S: BuildHasher>(
    scores: &HashMap<String, Score, S>,
    item_ids: &[T],
    max_k: usize,
    force_random_seed: bool,
    seed_pool: Option<&[String]>,
    rng: &mut R,
) -> SelectedCluster {
    let cap = max_k.max(MIN_K);
    if item_ids.is_empty() {
        return SelectedCluster { ordered_ids: Vec::new(), priority_ids: Vec::new() };
    }

    let pool_set: Option<HashSet<&str>> =
        seed_pool.map(|pool| pool.iter().map(String::as_str).collect());

    let seed_id: &str = if force_random_seed {
        let top_k = cap.max(MAX_K_DEFAULT);
        let mut top: Vec<(f64, f64, &str)> = Vec::with_capacity(top_k);
        for raw_id in item_ids {
            let id = raw_id.as_ref();
            if pool_set.as_ref().is_some_and(|set| !set.contains(id)) {
                continue;
            }
            let var = scores.get(id).copied().unwrap_or_default().variance;
            insert_top_k_desc(&mut top, top_k, (var, rng.random::<f64>(), id));
        }
        if top.is_empty() {
            return SelectedCluster { ordered_ids: Vec::new(), priority_ids: Vec::new() };
        }
        let pick = rng.random_range(0..top.len());
        top[pick].2
    } else {
        let mut best: Option<(f64, f64, &str)> = None;
        for raw_id in item_ids {
            let id = raw_id.as_ref();
            if pool_set.as_ref().is_some_and(|set| !set.contains(id)) {
                continue;
            }
            let var = scores.get(id).copied().unwrap_or_default().variance;
            let tie = rng.random::<f64>();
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
            if conf < MIN_CONFUSABILITY {
                continue;
            }
            insert_top_k_desc(&mut top_neighbors, needed, (conf, rng.random::<f64>(), id));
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
