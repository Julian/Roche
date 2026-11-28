use std::{cmp::Ordering, collections::HashMap, hash::BuildHasher};

use super::{MEAN_TIE_EPSILON, Score};

/// Quantile bucket result separating compared items from uncompared items (which all share `mean = 0.0`).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct QuantilesWithUncompared {
    pub compared: HashMap<String, usize>,
    pub uncompared: Option<usize>,
}

enum WeightedQuantileRun<'a> {
    Compared(&'a str, f64),
    Uncompared(usize),
}

impl WeightedQuantileRun<'_> {
    const fn mean(&self) -> f64 {
        match *self {
            Self::Compared(_, m) => m,
            Self::Uncompared(_) => 0.0,
        }
    }

    const fn weight(&self) -> usize {
        match *self {
            Self::Compared(_, _) => 1,
            Self::Uncompared(w) => w,
        }
    }
}

/// Maps posterior means into `n_quantiles` monotonic buckets (`0..n_quantiles - 1`) without
/// materializing `uncompared_count` zero-mean entries, producing bit-for-bit identical buckets to
/// [`rescale_to_quantiles`].
#[must_use]
#[allow(clippy::cast_precision_loss, clippy::cast_possible_truncation, clippy::cast_sign_loss)]
pub fn rescale_to_quantiles_with_uncompared<S: BuildHasher>(
    compared_scores: &HashMap<String, Score, S>,
    uncompared_count: usize,
    n_quantiles: usize,
) -> QuantilesWithUncompared {
    let total = compared_scores.len().saturating_add(uncompared_count);
    if total == 0 || n_quantiles == 0 {
        return QuantilesWithUncompared::default();
    }
    if total == 1 {
        let top = n_quantiles - 1;
        return compared_scores.keys().next().map_or_else(
            || QuantilesWithUncompared { compared: HashMap::new(), uncompared: Some(top) },
            |only_id| {
                let mut compared = HashMap::with_capacity(1);
                compared.insert(only_id.clone(), top);
                QuantilesWithUncompared { compared, uncompared: None }
            },
        );
    }

    let mut sorted: Vec<(&str, f64)> =
        compared_scores.iter().map(|(id, sc)| (id.as_str(), sc.mean)).collect();
    sorted.sort_by(|a, b| a.1.total_cmp(&b.1).then_with(|| a.0.cmp(b.0)));

    let mut runs: Vec<WeightedQuantileRun<'_>> =
        Vec::with_capacity(sorted.len() + usize::from(uncompared_count > 0));
    let mut inserted_uncompared = uncompared_count == 0;
    for (id, mean) in sorted {
        if !inserted_uncompared && mean.total_cmp(&0.0) != Ordering::Less {
            runs.push(WeightedQuantileRun::Uncompared(uncompared_count));
            inserted_uncompared = true;
        }
        runs.push(WeightedQuantileRun::Compared(id, mean));
    }
    if !inserted_uncompared {
        runs.push(WeightedQuantileRun::Uncompared(uncompared_count));
    }

    let mut compared_buckets = HashMap::with_capacity(compared_scores.len());
    let mut uncompared_bucket = None;
    let mut idx = 0usize;
    let mut offset = 0usize;
    while idx < runs.len() {
        let base_mean = runs[idx].mean();
        let mut end = idx + 1;
        let mut group_weight = runs[idx].weight();
        while end < runs.len() && (runs[end].mean() - base_mean).abs() <= MEAN_TIE_EPSILON {
            group_weight += runs[end].weight();
            end += 1;
        }
        let midpoint = (offset + offset + group_weight - 1) as f64 / 2.0;
        let raw_bucket = (midpoint / (total - 1) as f64 * n_quantiles as f64).floor() as usize;
        let bucket = raw_bucket.min(n_quantiles - 1);
        for run in &runs[idx..end] {
            match *run {
                WeightedQuantileRun::Compared(id, _) => {
                    compared_buckets.insert(id.to_owned(), bucket);
                }
                WeightedQuantileRun::Uncompared(_) => {
                    uncompared_bucket = Some(bucket);
                }
            }
        }
        offset += group_weight;
        idx = end;
    }

    QuantilesWithUncompared { compared: compared_buckets, uncompared: uncompared_bucket }
}

/// Maps posterior means into `n_quantiles` monotonic buckets (`0..n_quantiles - 1`).
#[must_use]
#[allow(clippy::cast_precision_loss, clippy::cast_possible_truncation, clippy::cast_sign_loss)]
pub fn rescale_to_quantiles<S: BuildHasher>(
    scores: &HashMap<String, Score, S>,
    n_quantiles: usize,
) -> HashMap<String, usize> {
    if scores.is_empty() || n_quantiles == 0 {
        return HashMap::new();
    }
    let mut sorted_ids: Vec<&String> = scores.keys().collect();
    sorted_ids.sort_by(|a, b| {
        let ma = scores[*a].mean;
        let mb = scores[*b].mean;
        ma.total_cmp(&mb).then_with(|| a.cmp(b))
    });

    let n = sorted_ids.len();
    if n == 1 {
        let mut single = HashMap::with_capacity(1);
        single.insert(sorted_ids[0].clone(), n_quantiles - 1);
        return single;
    }

    let mut buckets = HashMap::with_capacity(n);
    let mut i = 0usize;
    while i < n {
        let base_mean = scores[sorted_ids[i]].mean;
        let mut j = i + 1;
        while j < n && (scores[sorted_ids[j]].mean - base_mean).abs() <= MEAN_TIE_EPSILON {
            j += 1;
        }
        let midpoint = (i + j - 1) as f64 / 2.0;
        let raw_bucket = (midpoint / (n - 1) as f64 * n_quantiles as f64).floor() as usize;
        let bucket = raw_bucket.min(n_quantiles - 1);
        for &id in &sorted_ids[i..j] {
            buckets.insert(id.clone(), bucket);
        }
        i = j;
    }
    buckets
}

/// Sorts `items` in place from highest posterior mean to lowest, grouping items whose means
/// differ by at most [`MEAN_TIE_EPSILON`] and ordering each tie band with `tie_cmp`.
pub fn sort_by_score_with_ties<T, S, IdFn, TieCmp>(
    items: &mut [T],
    scores: &HashMap<String, Score, S>,
    id_of: IdFn,
    mut tie_cmp: TieCmp,
) where
    S: BuildHasher,
    IdFn: Fn(&T) -> &str,
    TieCmp: FnMut(&T, &T) -> Ordering,
{
    let mean_of = |item: &T| scores.get(id_of(item)).copied().unwrap_or_default().mean;
    items.sort_by(|a, b| mean_of(b).total_cmp(&mean_of(a)).then_with(|| tie_cmp(a, b)));
    let mut tie_start = 0usize;
    while tie_start < items.len() {
        let base_mean = mean_of(&items[tie_start]);
        let mut tie_end = tie_start + 1;
        while tie_end < items.len()
            && (mean_of(&items[tie_end]) - base_mean).abs() <= MEAN_TIE_EPSILON
        {
            tie_end += 1;
        }
        if tie_end - tie_start > 1 {
            items[tie_start..tie_end].sort_by(&mut tie_cmp);
        }
        tie_start = tie_end;
    }
}
