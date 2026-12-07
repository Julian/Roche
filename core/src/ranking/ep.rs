use std::collections::{HashMap, HashSet};

use super::{
    MAX_COMPARISON_WIDTH, MIN_K, PRIOR_ALPHA, Score,
    math::{CholeskyWorkspace, match_moments_logit, max_finite_site_delta},
};

const THRESHOLD: f64 = 1e-6;
const PARALLEL_OSCILLATION_RATIO: f64 = 0.99;
const PARALLEL_DAMPING_DECAY: f64 = 0.7;
const PARALLEL_MIN_DAMPING: f64 = 0.2;
const PARALLEL_MAX_FLOOR_STAGNATION: usize = 6;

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
    if let Some(res) = ep_pairwise_component_parallel(n_items, pairs, alpha, max_iter) {
        return Some(res);
    }
    tracing::debug!(
        n_items,
        n_pairs = pairs.len(),
        "Parallel EP did not converge; falling back to sequential EP"
    );
    ep_pairwise_component_sequential(n_items, pairs, alpha, max_iter)
}

fn max_finite_vec_delta(cur: &[f64], prev: &[f64]) -> Option<f64> {
    let mut max_delta = 0.0_f64;
    for (&x, &y) in cur.iter().zip(prev) {
        if !x.is_finite() || !y.is_finite() {
            return None;
        }
        let diff = (x - y).abs();
        if !diff.is_finite() {
            return None;
        }
        if diff > max_delta {
            max_delta = diff;
        }
    }
    Some(max_delta)
}

/// Synchronous (parallel-site) Expectation Propagation over a single connected component.
///
/// Updates all `M` pairwise sites in `O(M)` per sweep against the current joint Gaussian and
/// refreshes `(diag_cov, edge_cov, mean)` once per sweep via Cholesky factorization, evaluating
/// covariance entries only along the diagonal and unique undirected edges `U`. Uses adaptive
/// damping when oscillation is detected and bails out early to sequential EP if stalled at the
/// damping floor.
#[allow(clippy::too_many_lines, clippy::needless_range_loop)]
fn ep_pairwise_component_parallel(
    n_items: usize,
    pairs: &[(usize, usize)],
    alpha: f64,
    max_iter: usize,
) -> Option<(Vec<f64>, Vec<f64>)> {
    let m = pairs.len();
    let mut unique_edges: Vec<(usize, usize)> = Vec::new();
    let mut edge_lookup: HashMap<(usize, usize), usize> = HashMap::new();
    let mut pair_edge_idx = Vec::with_capacity(m);
    for &(a, b) in pairs {
        let edge = if a <= b { (a, b) } else { (b, a) };
        let idx = *edge_lookup.entry(edge).or_insert_with(|| {
            let next = unique_edges.len();
            unique_edges.push(edge);
            next
        });
        pair_edge_idx.push(idx);
    }

    let mut mean = vec![0.0; n_items];
    let mut prev_mean = vec![0.0; n_items];
    let mut diag_cov = vec![1.0 / alpha; n_items];
    let mut prev_diag_cov = vec![1.0 / alpha; n_items];
    let mut edge_cov = vec![0.0; unique_edges.len()];
    let mut tau = vec![0.0; m];
    let mut nu = vec![0.0; m];
    let mut xs = vec![0.0; n_items];
    let mut ws = CholeskyWorkspace::new(n_items);
    let mut damping = 1.0_f64;
    let mut prev_residual = f64::INFINITY;
    let mut stagnant_at_floor = 0usize;

    for iter in 0..max_iter {
        let sys = ws.sys_mut();
        sys.fill(0.0);
        for d in 0..n_items {
            sys[d * n_items + d] = alpha;
        }
        xs.fill(0.0);

        let mut max_residual = 0.0_f64;
        for (i, &(a, b)) in pairs.iter().enumerate() {
            let (lo, hi) = if a <= b { (a, b) } else { (b, a) };
            let f_var = diag_cov[a] + diag_cov[b] - 2.0 * edge_cov[pair_edge_idx[i]];
            let f_mean = mean[a] - mean[b];
            if f_var <= 0.0 || !f_var.is_finite() {
                return None;
            }
            let tau_tot = 1.0 / f_var;
            let nu_tot = tau_tot * f_mean;
            let tau_cav = tau_tot - tau[i];
            if tau_cav <= 0.0 || !tau_cav.is_finite() {
                return None;
            }
            let nu_cav = nu_tot - nu[i];
            let cov_cav = 1.0 / tau_cav;
            let mean_cav = cov_cav * nu_cav;

            let (_, dlogpart, d2logpart) = match_moments_logit(mean_cav, cov_cav);
            if !dlogpart.is_finite() || !d2logpart.is_finite() {
                return None;
            }
            let denom = 1.0 + d2logpart / tau_cav;
            if !denom.is_finite() || denom.abs() <= f64::EPSILON {
                return None;
            }
            let t_hat = -d2logpart / denom;
            let n_hat = (dlogpart - (nu_cav / tau_cav) * d2logpart) / denom;
            if !t_hat.is_finite() || !n_hat.is_finite() {
                return None;
            }

            let res_t = (t_hat - tau[i]).abs();
            let res_n = (n_hat - nu[i]).abs();
            if !res_t.is_finite() || !res_n.is_finite() {
                return None;
            }
            if res_t > max_residual {
                max_residual = res_t;
            }
            if res_n > max_residual {
                max_residual = res_n;
            }

            let next_t =
                if damping >= 1.0 { t_hat } else { (1.0 - damping) * tau[i] + damping * t_hat };
            let next_n =
                if damping >= 1.0 { n_hat } else { (1.0 - damping) * nu[i] + damping * n_hat };
            if !next_t.is_finite() || !next_n.is_finite() {
                return None;
            }
            tau[i] = next_t;
            nu[i] = next_n;

            // `factor_solve_and_invert_l` only reads the lower triangle (`row >= col`) of `sys`.
            sys[a * n_items + a] += next_t;
            sys[b * n_items + b] += next_t;
            sys[hi * n_items + lo] -= next_t;
            xs[a] += next_n;
            xs[b] -= next_n;
        }

        prev_mean.copy_from_slice(&mean);
        prev_diag_cov.copy_from_slice(&diag_cov);
        if !ws.factor_solve_and_invert_l(&xs, &mut mean) {
            return None;
        }
        ws.write_diag_cov(&mut diag_cov);

        let max_mean_delta = max_finite_vec_delta(&mean, &prev_mean)?;
        let max_var_delta = max_finite_vec_delta(&diag_cov, &prev_diag_cov)?;
        if max_residual <= THRESHOLD && max_mean_delta <= THRESHOLD && max_var_delta <= THRESHOLD {
            if diag_cov.iter().all(|v| *v >= 0.0) {
                return Some((mean, diag_cov));
            }
            return None;
        }

        ws.write_edge_covs(&unique_edges, &mut edge_cov);

        if iter > 0 && max_residual > prev_residual * PARALLEL_OSCILLATION_RATIO {
            if damping <= PARALLEL_MIN_DAMPING {
                stagnant_at_floor += 1;
                if stagnant_at_floor >= PARALLEL_MAX_FLOOR_STAGNATION {
                    return None;
                }
            } else {
                damping = (damping * PARALLEL_DAMPING_DECAY).max(PARALLEL_MIN_DAMPING);
                stagnant_at_floor = 0;
            }
        } else {
            stagnant_at_floor = 0;
        }
        prev_residual = max_residual;
    }
    None
}

#[allow(clippy::too_many_lines, clippy::needless_range_loop)]
fn ep_pairwise_component_sequential(
    n_items: usize,
    pairs: &[(usize, usize)],
    alpha: f64,
    max_iter: usize,
) -> Option<(Vec<f64>, Vec<f64>)> {
    let m = pairs.len();
    let mut mean = vec![0.0; n_items];
    // During each inner sweep we maintain only the upper triangle (`r <= c`) of the symmetric
    // covariance matrix `cov`; Cholesky inversion refreshes it after each sweep.
    let mut cov = vec![0.0; n_items * n_items];
    for i in 0..n_items {
        cov[i * n_items + i] = 1.0 / alpha;
    }
    let mut tau = vec![0.0; m];
    let mut nu = vec![0.0; m];
    let mut prec = vec![0.0; n_items * n_items];
    let mut xs = vec![0.0; n_items];
    let mut diff_col = vec![0.0; n_items];
    let mut ws = CholeskyWorkspace::new(n_items);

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
                    let denom = 1.0 + delta_tau * f_var;
                    if !denom.is_finite() || denom <= f64::EPSILON {
                        tracing::warn!(
                            n_items,
                            n_pairs = pairs.len(),
                            denom,
                            "EP pairwise inference aborted due to degenerate rank-1 covariance update"
                        );
                        return None;
                    }
                    let s = -delta_tau / denom;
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

        let sys = ws.sys_mut();
        sys.copy_from_slice(&prec);
        for d in 0..n_items {
            sys[d * n_items + d] += alpha;
        }
        if !ws.factor_invert_and_solve(&mut cov, &xs, &mut mean) {
            tracing::warn!(
                n_items,
                n_pairs = pairs.len(),
                "EP pairwise inference aborted due to non-positive-definite precision matrix"
            );
            return None;
        }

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

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn parallel_ep_matches_sequential_ep_on_dense_cyclic_graph() {
        let item_count = 60usize;
        let mut pairs = Vec::new();
        let mut state: u64 = 0x5EED_CAFE_BABE_1234;
        for _ in 0..450 {
            state = state.wrapping_mul(6_364_136_223_846_793_005).wrapping_add(1);
            let left = usize::try_from((state >> 32) % (item_count as u64)).unwrap();
            state = state.wrapping_mul(6_364_136_223_846_793_005).wrapping_add(1);
            let right = usize::try_from((state >> 32) % (item_count as u64)).unwrap();
            if left == right {
                continue;
            }
            // Mostly respect ground truth (`left < right` wins) with ~6% upsets and occasional ties.
            let upset = state.trailing_zeros() >= 4;
            let tie = (state & 0x1F) == 1;
            let (winner, loser) =
                if (left < right) ^ upset { (left, right) } else { (right, left) };
            pairs.push((winner, loser));
            if tie {
                pairs.push((loser, winner));
            }
        }

        let (p_mean, p_var) =
            ep_pairwise_component_parallel(item_count, &pairs, PRIOR_ALPHA, 100).unwrap();
        let (s_mean, s_var) =
            ep_pairwise_component_sequential(item_count, &pairs, PRIOR_ALPHA, 100).unwrap();

        for idx in 0..item_count {
            assert!(
                (p_mean[idx] - s_mean[idx]).abs() <= 1e-6,
                "item {idx} mean diverged: parallel={} sequential={}",
                p_mean[idx],
                s_mean[idx]
            );
            assert!(
                (p_var[idx] - s_var[idx]).abs() <= 1e-6,
                "item {idx} variance diverged: parallel={} sequential={}",
                p_var[idx],
                s_var[idx]
            );
        }
    }

    fn assert_parallel_matches_sequential(
        label: &str,
        item_count: usize,
        pairs: &[(usize, usize)],
        tol: f64,
    ) {
        let (p_mean, p_var) = ep_pairwise_component(item_count, pairs, PRIOR_ALPHA, 100).unwrap();
        let (s_mean, s_var) =
            ep_pairwise_component_sequential(item_count, pairs, PRIOR_ALPHA, 100).unwrap();
        for idx in 0..item_count {
            assert!(
                (p_mean[idx] - s_mean[idx]).abs() <= tol,
                "{label}: item {idx} mean diverged: combined={} sequential={}",
                p_mean[idx],
                s_mean[idx]
            );
            assert!(
                (p_var[idx] - s_var[idx]).abs() <= tol,
                "{label}: item {idx} var diverged: combined={} sequential={}",
                p_var[idx],
                s_var[idx]
            );
        }
    }

    #[test]
    fn parallel_ep_handles_edge_cases_damping_and_fallback() {
        // Single edge and single tie.
        assert_parallel_matches_sequential("single_edge", 2, &[(0, 1)], 1e-6);
        assert_parallel_matches_sequential("single_tie", 2, &[(0, 1), (1, 0)], 1e-6);

        // Heavy duplicates (triggers damping decay and posterior delta convergence check).
        let dup_100 = vec![(0, 1); 100];
        assert_parallel_matches_sequential("dup_100", 2, &dup_100, 2e-6);
        assert!(ep_pairwise_component_parallel(2, &dup_100, PRIOR_ALPHA, 100).is_some());

        // Extreme multiplicity (period-2 limit cycle at damping floor -> early bailout to sequential).
        let dup_1000 = vec![(0, 1); 1000];
        assert_parallel_matches_sequential("dup_1000", 2, &dup_1000, 1e-6);

        // Strong upset chain exercising signed probit mixture (negative site precision updates).
        let mut upset_chain = Vec::new();
        for _ in 0..10 {
            for idx in 0..15 {
                upset_chain.push((idx, idx + 1));
            }
        }
        upset_chain.push((15, 0));
        assert_parallel_matches_sequential("upset_chain_16", 16, &upset_chain, 1e-6);

        // Max comparison width (64): strict ordering and all-tie.
        let mut width64_strict = Vec::new();
        let mut width64_tie = Vec::new();
        for winner in 0..MAX_COMPARISON_WIDTH {
            for loser in (winner + 1)..MAX_COMPARISON_WIDTH {
                width64_strict.push((winner, loser));
                width64_tie.push((winner, loser));
                width64_tie.push((loser, winner));
            }
        }
        assert_parallel_matches_sequential(
            "width64_strict",
            MAX_COMPARISON_WIDTH,
            &width64_strict,
            1e-6,
        );
        assert_parallel_matches_sequential("width64_tie", MAX_COMPARISON_WIDTH, &width64_tie, 1e-6);
    }

    #[test]
    fn cholesky_workspace_reuses_cleanly_after_non_spd_failure() {
        let mut ws = CholeskyWorkspace::new(2);
        let mut mean = vec![0.0; 2];
        let mut cov = vec![0.0; 4];

        // Non-SPD matrix: [[1, 2], [2, 1]].
        let sys = ws.sys_mut();
        sys.copy_from_slice(&[1.0, 2.0, 2.0, 1.0]);
        assert!(!ws.factor_invert_and_solve(&mut cov, &[1.0, 1.0], &mut mean));

        // Valid SPD matrix: [[4, 1], [1, 3]], inverse = (1/11) * [[3, -1], [-1, 4]].
        let sys = ws.sys_mut();
        sys.copy_from_slice(&[4.0, 1.0, 1.0, 3.0]);
        assert!(ws.factor_invert_and_solve(&mut cov, &[5.0, 4.0], &mut mean));
        assert!((mean[0] - 1.0).abs() < 1e-12);
        assert!((mean[1] - 1.0).abs() < 1e-12);
        assert!((cov[0] - 3.0 / 11.0).abs() < 1e-12);
        assert!((cov[1] + 1.0 / 11.0).abs() < 1e-12);
        assert!((cov[3] - 4.0 / 11.0).abs() < 1e-12);
    }
}
