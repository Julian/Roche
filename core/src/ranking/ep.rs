use std::collections::{HashMap, HashSet};

use super::{
    MAX_COMPARISON_WIDTH, MIN_K, PRIOR_ALPHA, Score,
    math::{cholesky_invert, mat_vec_mul, match_moments_logit, max_finite_site_delta},
};

const THRESHOLD: f64 = 1e-6;

/// Validates a k-way comparison ordering (list of non-empty tie groups with distinct IDs,
/// `MIN_K <= total <= MAX_COMPARISON_WIDTH`).
pub fn validate_ordering(ordering: &[Vec<String>]) -> Result<(), String> {
    let mut seen = HashSet::new();
    let mut total = 0usize;
    for group in ordering {
        if group.is_empty() {
            return Err("tie groups must be non-empty".to_owned());
        }
        for raw_id in group {
            let trimmed = raw_id.trim();
            if trimmed.is_empty() {
                return Err("entry IDs in ordering cannot be empty".to_owned());
            }
            if !seen.insert(trimmed) {
                return Err(format!("ordering must not repeat entry ID '{trimmed}'"));
            }
            total += 1;
            if total > MAX_COMPARISON_WIDTH {
                return Err(format!(
                    "a comparison cannot include more than {MAX_COMPARISON_WIDTH} entries"
                ));
            }
        }
    }
    if total < MIN_K {
        return Err(format!("a comparison needs at least {MIN_K} entries"));
    }
    Ok(())
}

/// Decomposes a k-way ordering into `(winner, loser)` pairs; ties emit both directions.
#[must_use]
pub fn to_pairs(ordering: &[Vec<String>]) -> Vec<(String, String)> {
    let mut pairs = Vec::new();
    for (gi, winners) in ordering.iter().enumerate() {
        for losers in &ordering[gi + 1..] {
            for w in winners {
                for l in losers {
                    if w != l {
                        pairs.push((w.clone(), l.clone()));
                    }
                }
            }
        }
    }
    for group in ordering {
        for (i, a) in group.iter().enumerate() {
            for b in &group[i + 1..] {
                if a != b {
                    pairs.push((a.clone(), b.clone()));
                    pairs.push((b.clone(), a.clone()));
                }
            }
        }
    }
    pairs
}

/// Canonical connected component extracted from comparison orderings for EP inference.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct EpComponent {
    /// Lexicographically sorted item IDs belonging to this connected component.
    pub items: Vec<String>,
    /// Directed `(winner_idx, loser_idx)` pairs in canonical ordering-traversal order.
    pub pairs: Vec<(usize, usize)>,
}

/// Extracts the independent connected components intersecting `item_ids` from global `orderings`.
///
/// Each returned [`EpComponent`] is self-contained and canonically ordered, so callers can cache
/// solved component scores across comparison revisions without re-solving unrelated components.
#[must_use]
pub fn extract_ep_components(
    item_ids: &[String],
    orderings: &[Vec<Vec<String>>],
) -> Vec<EpComponent> {
    if item_ids.is_empty() || orderings.is_empty() {
        return Vec::new();
    }

    let mut raw_pairs: Vec<(&str, &str)> = Vec::new();
    for ord in orderings {
        let width: usize = ord.iter().map(Vec::len).sum();
        if width > MAX_COMPARISON_WIDTH {
            tracing::warn!(
                width,
                max_width = MAX_COMPARISON_WIDTH,
                "Ignoring oversized comparison ordering during EP inference"
            );
            continue;
        }
        for (gi, winners) in ord.iter().enumerate() {
            for losers in &ord[gi + 1..] {
                for w in winners {
                    for l in losers {
                        if w != l {
                            raw_pairs.push((w.as_str(), l.as_str()));
                        }
                    }
                }
            }
        }
        for group in ord {
            for (i, a) in group.iter().enumerate() {
                for b in &group[i + 1..] {
                    if a != b {
                        raw_pairs.push((a.as_str(), b.as_str()));
                        raw_pairs.push((b.as_str(), a.as_str()));
                    }
                }
            }
        }
    }
    if raw_pairs.is_empty() {
        return Vec::new();
    }

    let mut adj: HashMap<&str, Vec<&str>> = HashMap::new();
    for &(w, l) in &raw_pairs {
        adj.entry(w).or_default().push(l);
        adj.entry(l).or_default().push(w);
    }

    let target_set: HashSet<&str> = item_ids.iter().map(String::as_str).collect();
    let mut sorted_targets: Vec<&str> = target_set.into_iter().collect();
    sorted_targets.sort_unstable();

    let mut visited: HashSet<&str> = HashSet::new();
    let mut comp_items: Vec<Vec<&str>> = Vec::new();
    let mut node_loc: HashMap<&str, (usize, usize)> = HashMap::new();

    for seed in sorted_targets {
        if visited.contains(seed) || !adj.contains_key(seed) {
            continue;
        }
        let mut comp: Vec<&str> = Vec::new();
        let mut stack = vec![seed];
        visited.insert(seed);
        while let Some(cur) = stack.pop() {
            comp.push(cur);
            if let Some(neighbors) = adj.get(cur) {
                for &nb in neighbors {
                    if visited.insert(nb) {
                        stack.push(nb);
                    }
                }
            }
        }
        comp.sort_unstable();
        let comp_idx = comp_items.len();
        for (local_idx, &id) in comp.iter().enumerate() {
            node_loc.insert(id, (comp_idx, local_idx));
        }
        comp_items.push(comp);
    }

    if comp_items.is_empty() {
        return Vec::new();
    }

    let mut comp_pairs_list: Vec<Vec<(usize, usize)>> = vec![Vec::new(); comp_items.len()];
    for &(w, l) in &raw_pairs {
        if let (Some(&(c_w, wi)), Some(&(c_l, li))) = (node_loc.get(w), node_loc.get(l))
            && c_w == c_l
            && wi != li
        {
            comp_pairs_list[c_w].push((wi, li));
        }
    }

    comp_items
        .into_iter()
        .zip(comp_pairs_list)
        .filter(|(_, pairs)| !pairs.is_empty())
        .map(|(items, pairs)| EpComponent {
            items: items.into_iter().map(ToOwned::to_owned).collect(),
            pairs,
        })
        .collect()
}

/// Runs Expectation Propagation on a single extracted [`EpComponent`], returning posterior
/// [`Score`]s aligned 1-to-1 with `component.items` (or `None` if EP aborts/fails to converge).
#[must_use]
pub fn solve_ep_component(component: &EpComponent) -> Option<Vec<Score>> {
    let n = component.items.len();
    if n == 0
        || component.pairs.is_empty()
        || component.pairs.iter().any(|&(a, b)| a == b || a >= n || b >= n)
    {
        return None;
    }
    let (means, variances) = ep_pairwise_component(n, &component.pairs, PRIOR_ALPHA, 100)?;
    Some(
        means
            .into_iter()
            .zip(variances)
            .map(|(m, variance)| {
                let mean = if m.abs() < 1e-12 { 0.0 } else { m };
                Score { mean, variance }
            })
            .collect(),
    )
}

/// Runs Expectation Propagation over the connected components intersecting `item_ids`.
///
/// Passing all global quality `orderings` allows transitive calibration across items outside
/// `item_ids`, while disconnected components solve independently in `O(sum n_c^3)`.
#[must_use]
pub fn infer_scores(item_ids: &[String], orderings: &[Vec<Vec<String>>]) -> HashMap<String, Score> {
    let mut scores: HashMap<String, Score> =
        item_ids.iter().map(|id| (id.clone(), Score::default())).collect();
    if item_ids.is_empty() || orderings.is_empty() {
        return scores;
    }

    let target_set: HashSet<&str> = item_ids.iter().map(String::as_str).collect();
    for component in extract_ep_components(item_ids, orderings) {
        if let Some(comp_scores) = solve_ep_component(&component) {
            for (id, score) in component.items.into_iter().zip(comp_scores) {
                if target_set.contains(id.as_str()) {
                    scores.insert(id, score);
                }
            }
        }
    }

    scores
}

#[allow(clippy::too_many_lines, clippy::needless_range_loop)]
fn ep_pairwise_component(
    n_items: usize,
    pairs: &[(usize, usize)],
    alpha: f64,
    max_iter: usize,
) -> Option<(Vec<f64>, Vec<f64>)> {
    let m = pairs.len();
    let mut mean = vec![0.0; n_items];
    // During each inner sweep we maintain only the upper triangle (`r <= c`) of the symmetric
    // covariance matrix `cov`; `cholesky_invert` refreshes the full symmetric matrix after each sweep.
    let mut cov = vec![0.0; n_items * n_items];
    for i in 0..n_items {
        cov[i * n_items + i] = 1.0 / alpha;
    }
    let mut tau = vec![0.0; m];
    let mut nu = vec![0.0; m];
    let mut prec = vec![0.0; n_items * n_items];
    let mut xs = vec![0.0; n_items];
    let mut diff_col = vec![0.0; n_items];

    for _ in 0..max_iter {
        let tau_old = tau.clone();
        let nu_old = nu.clone();

        for (i, &(a, b)) in pairs.iter().enumerate() {
            let (lo, hi) = if a <= b { (a, b) } else { (b, a) };
            let f_var = cov[a * n_items + a] + cov[b * n_items + b] - 2.0 * cov[lo * n_items + hi];
            let f_mean = mean[a] - mean[b];
            if f_var <= 0.0 || !f_var.is_finite() {
                tracing::warn!(
                    n_items,
                    n_pairs = pairs.len(),
                    f_var,
                    "EP pairwise inference aborted due to non-positive or non-finite cavity variance"
                );
                return None;
            }
            let tau_tot = 1.0 / f_var;
            let nu_tot = tau_tot * f_mean;
            let tau_cav = tau_tot - tau[i];
            if tau_cav <= 0.0 || !tau_cav.is_finite() {
                tracing::warn!(
                    n_items,
                    n_pairs = pairs.len(),
                    tau_cav,
                    "EP pairwise inference aborted due to non-positive or non-finite cavity precision"
                );
                return None;
            }
            let nu_cav = nu_tot - nu[i];
            let cov_cav = 1.0 / tau_cav;
            let mean_cav = cov_cav * nu_cav;

            let (_, dlogpart, d2logpart) = match_moments_logit(mean_cav, cov_cav);
            if !dlogpart.is_finite() || !d2logpart.is_finite() {
                tracing::warn!(
                    n_items,
                    n_pairs = pairs.len(),
                    dlogpart,
                    d2logpart,
                    "EP pairwise inference aborted due to non-finite moment derivatives"
                );
                return None;
            }
            let denom = 1.0 + d2logpart / tau_cav;
            if !denom.is_finite() || denom.abs() <= f64::EPSILON {
                tracing::warn!(
                    n_items,
                    n_pairs = pairs.len(),
                    denom,
                    "EP pairwise inference aborted due to degenerate site update denominator"
                );
                return None;
            }
            tau[i] = -d2logpart / denom;
            let delta_tau = tau[i] - tau_old[i];
            nu[i] = (dlogpart - (nu_cav / tau_cav) * d2logpart) / denom;
            let delta_nu = nu[i] - nu_old[i];
            if !tau[i].is_finite()
                || !nu[i].is_finite()
                || !delta_tau.is_finite()
                || !delta_nu.is_finite()
            {
                tracing::warn!(
                    n_items,
                    n_pairs = pairs.len(),
                    "EP pairwise inference aborted due to non-finite site parameters"
                );
                return None;
            }

            prec[a * n_items + a] += delta_tau;
            prec[a * n_items + b] -= delta_tau;
            prec[b * n_items + a] -= delta_tau;
            prec[b * n_items + b] += delta_tau;
            xs[a] += delta_nu;
            xs[b] -= delta_nu;

            if delta_tau.abs() > 0.0 || delta_nu.abs() > 0.0 {
                // Reconstruct `diff_col = cov[:, a] - cov[:, b]` from the symmetric upper triangle.
                for k in 0..a {
                    diff_col[k] = cov[k * n_items + a];
                }
                diff_col[a..].copy_from_slice(&cov[a * n_items + a..(a + 1) * n_items]);
                for k in 0..b {
                    diff_col[k] -= cov[k * n_items + b];
                }
                let b_row = &cov[b * n_items + b..(b + 1) * n_items];
                let diff_tail = &mut diff_col[b..];
                for k in 0..diff_tail.len() {
                    diff_tail[k] -= b_row[k];
                }

                let scale = if delta_tau.abs() > 0.0 {
                    let scale_denom = (1.0 / delta_tau) + f_var;
                    if !scale_denom.is_finite() || scale_denom.abs() <= f64::EPSILON {
                        tracing::warn!(
                            n_items,
                            n_pairs = pairs.len(),
                            scale_denom,
                            "EP pairwise inference aborted due to degenerate rank-1 covariance update"
                        );
                        return None;
                    }
                    let s = -1.0 / scale_denom;
                    for r in 0..n_items {
                        let dr = diff_col[r];
                        if dr == 0.0 {
                            continue;
                        }
                        let sr = s * dr;
                        let row = &mut cov[r * n_items + r..(r + 1) * n_items];
                        let dc = &diff_col[r..];
                        for c in 0..row.len() {
                            row[c] += sr * dc[c];
                        }
                    }
                    s
                } else {
                    0.0
                };

                // Exact rank-1 mean update: `(cov + s * d * d^T)(xs + delta_nu * (e_a - e_b))`
                // equals `mean + (delta_nu + s * (f_mean + delta_nu * f_var)) * d`, avoiding an
                // `O(n^2)` matrix-vector product on every site update.
                let mean_step = if scale == 0.0 {
                    delta_nu
                } else {
                    delta_nu + scale * (f_mean + delta_nu * f_var)
                };
                for k in 0..n_items {
                    mean[k] += mean_step * diff_col[k];
                }
            }
        }

        let mut sys_mat = prec.clone();
        for d in 0..n_items {
            sys_mat[d * n_items + d] += alpha;
        }
        let Some(inv_cov) = cholesky_invert(&sys_mat, n_items) else {
            tracing::warn!(
                n_items,
                n_pairs = pairs.len(),
                "EP pairwise inference aborted due to non-positive-definite precision matrix"
            );
            return None;
        };
        cov = inv_cov;
        mat_vec_mul(&cov, &xs, &mut mean, n_items);

        let Some(max_delta) = max_finite_site_delta(&tau, &tau_old, &nu, &nu_old) else {
            tracing::warn!(
                n_items,
                n_pairs = pairs.len(),
                "EP pairwise inference aborted due to non-finite site delta"
            );
            return None;
        };
        if max_delta <= THRESHOLD {
            let variances: Vec<f64> = (0..n_items).map(|k| cov[k * n_items + k]).collect();
            if mean.iter().all(|v| v.is_finite())
                && variances.iter().all(|v| v.is_finite() && *v >= 0.0)
            {
                return Some((mean, variances));
            }
            tracing::warn!(
                n_items,
                n_pairs = pairs.len(),
                "EP pairwise inference aborted due to non-finite posterior mean or variance"
            );
            return None;
        }
    }
    tracing::warn!(
        n_items,
        n_pairs = pairs.len(),
        max_iter,
        "EP pairwise inference did not converge within max_iter; falling back to prior scores"
    );
    None
}
