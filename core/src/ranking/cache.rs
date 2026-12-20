use sha2::{Digest, Sha256};

use super::{EP_SOLVER_VERSION, EpComponent, PRIOR_ALPHA, Score};

/// Domain separator tag hashed into every EP connected-component cache digest.
pub const EP_DIGEST_DOMAIN_TAG: &[u8] = b"roche-ep-v1";
/// Binary wire version byte for persisted EP component score blobs.
pub const EP_CACHE_BLOB_VERSION: u8 = 1;
/// Minimum single-component item count that triggers worker-pool offload.
pub const EP_OFFLOAD_MIN_MAX_N: usize = 40;
/// Minimum total cubic work (`sum(n^3 + m)`) that triggers worker-pool offload.
pub const EP_OFFLOAD_CUBIC_WORK: u64 = 64_000;

/// 32-byte SHA-256 cache digest uniquely identifying an EP connected component and solver version.
pub type EpComponentDigest = [u8; 32];

/// Computes the deterministic cross-platform SHA-256 digest of an EP connected component.
#[must_use]
pub fn ep_component_digest(component: &EpComponent) -> EpComponentDigest {
    let mut hasher = Sha256::new();
    hasher.update(EP_DIGEST_DOMAIN_TAG);
    hasher.update(EP_SOLVER_VERSION.to_le_bytes());
    hasher.update(PRIOR_ALPHA.to_le_bytes());
    hasher.update((component.items.len() as u64).to_le_bytes());
    for item in &component.items {
        hasher.update((item.len() as u64).to_le_bytes());
        hasher.update(item.as_bytes());
    }
    hasher.update((component.pairs.len() as u64).to_le_bytes());
    for &(a, b) in &component.pairs {
        hasher.update((a as u64).to_le_bytes());
        hasher.update((b as u64).to_le_bytes());
    }
    hasher.finalize().into()
}

/// Encodes solved EP component scores into the compact versioned little-endian binary blob format.
#[must_use]
pub fn encode_ep_component_scores(scores: &[Score]) -> Vec<u8> {
    let mut out = Vec::with_capacity(2 + scores.len().saturating_mul(16));
    out.push(EP_CACHE_BLOB_VERSION);
    out.push(1);
    for s in scores {
        out.extend_from_slice(&s.mean.to_le_bytes());
        out.extend_from_slice(&s.variance.to_le_bytes());
    }
    out
}

/// Decodes and validates a binary EP component score blob, rejecting mismatched counts, bad header
/// bytes, truncated/oversized payloads, non-finite floats, or negative variances.
#[must_use]
pub fn decode_ep_component_scores(
    blob: &[u8],
    stored_item_count: usize,
    expected_item_count: usize,
) -> Option<Vec<Score>> {
    if stored_item_count != expected_item_count || expected_item_count == 0 || blob.len() < 2 {
        return None;
    }
    if blob[0] != EP_CACHE_BLOB_VERSION || blob[1] != 1 {
        return None;
    }
    let expected_len = expected_item_count.checked_mul(16)?.checked_add(2)?;
    if blob.len() != expected_len {
        return None;
    }
    let (chunks, remainder) = blob[2..].as_chunks::<16>();
    if !remainder.is_empty() {
        return None;
    }
    let mut out = Vec::with_capacity(expected_item_count);
    for chunk in chunks {
        let mean = f64::from_le_bytes([
            chunk[0], chunk[1], chunk[2], chunk[3], chunk[4], chunk[5], chunk[6], chunk[7],
        ]);
        let variance = f64::from_le_bytes([
            chunk[8], chunk[9], chunk[10], chunk[11], chunk[12], chunk[13], chunk[14], chunk[15],
        ]);
        if !mean.is_finite() || !variance.is_finite() || variance < 0.0 {
            return None;
        }
        out.push(Score { mean, variance });
    }
    Some(out)
}

/// Estimates EP solve work (`n^3 + m`) for a component with `item_count` nodes and `pair_count`
/// pairwise edges.
#[must_use]
pub const fn ep_component_work_estimate(item_count: usize, pair_count: usize) -> u128 {
    let n = item_count as u128;
    let m = pair_count as u128;
    n.saturating_mul(n).saturating_mul(n).saturating_add(m)
}

/// Returns `true` when a batch of `(item_count, pair_count)` component dimensions warrants
/// offloading EP solves to background worker threads.
#[must_use]
pub fn should_offload_ep_components(dims: impl IntoIterator<Item = (usize, usize)>) -> bool {
    let mut max_n = 0usize;
    let mut total_work = 0u64;
    for (n, m) in dims {
        max_n = max_n.max(n);
        let n64 = n as u64;
        let m64 = m as u64;
        total_work = total_work
            .saturating_add(n64.saturating_mul(n64).saturating_mul(n64))
            .saturating_add(m64);
    }
    max_n >= EP_OFFLOAD_MIN_MAX_N || total_work >= EP_OFFLOAD_CUBIC_WORK
}

/// Partitions component indices across `worker_count` buckets using Longest Processing Time (LPT)
/// greedy scheduling by [`ep_component_work_estimate`] (ties broken by ascending original index).
#[must_use]
pub fn partition_ep_lpt_buckets(dims: &[(usize, usize)], worker_count: usize) -> Vec<Vec<usize>> {
    if worker_count == 0 {
        return Vec::new();
    }
    let mut ranked: Vec<(usize, u128)> = dims
        .iter()
        .enumerate()
        .map(|(orig_idx, &(n, m))| (orig_idx, ep_component_work_estimate(n, m)))
        .collect();
    ranked.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));

    let mut buckets: Vec<Vec<usize>> = (0..worker_count).map(|_| Vec::new()).collect();
    let mut bucket_loads: Vec<u128> = vec![0; worker_count];
    for (orig_idx, work) in ranked {
        let mut target = 0usize;
        for idx in 1..worker_count {
            if bucket_loads[idx] < bucket_loads[target] {
                target = idx;
            }
        }
        bucket_loads[target] = bucket_loads[target].saturating_add(work);
        buckets[target].push(orig_idx);
    }
    buckets
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use std::fmt::Write as _;

    use super::*;

    #[test]
    fn ep_component_digest_matches_cross_platform_golden_vector() {
        let comp = EpComponent {
            items: vec!["entry-a".to_owned(), "entry-b".to_owned(), "entry-c".to_owned()],
            pairs: vec![(0, 1), (1, 2), (0, 2)],
        };
        let digest = ep_component_digest(&comp);
        let mut hex = String::with_capacity(64);
        for b in digest {
            let _ = write!(hex, "{b:02x}");
        }
        assert_eq!(hex, "dd07aebc18b0e00b8a99c5b049b5c8c5c9fb7b94dfab9e5fb31bdb03041848d4");
    }

    #[test]
    fn ep_component_scores_codec_roundtrips_and_rejects_invalid_blobs() {
        let valid =
            vec![Score { mean: 1.25, variance: 0.5 }, Score { mean: -0.75, variance: 0.25 }];
        let blob = encode_ep_component_scores(&valid);
        assert_eq!(decode_ep_component_scores(&blob, 2, 2), Some(valid));

        assert!(decode_ep_component_scores(&[], 2, 2).is_none());
        assert!(decode_ep_component_scores(&[EP_CACHE_BLOB_VERSION, 0], 2, 2).is_none());
        assert!(decode_ep_component_scores(&[EP_CACHE_BLOB_VERSION + 1, 1], 2, 2).is_none());
        assert!(decode_ep_component_scores(&blob, 1, 2).is_none());
        assert!(decode_ep_component_scores(&blob, 2, 1).is_none());
        assert!(decode_ep_component_scores(&blob[..blob.len() - 1], 2, 2).is_none());
        let mut extended = blob.clone();
        extended.push(0);
        assert!(decode_ep_component_scores(&extended, 2, 2).is_none());
        assert!(decode_ep_component_scores(&blob, usize::MAX, usize::MAX).is_none());

        let nan_blob = encode_ep_component_scores(&[Score { mean: f64::NAN, variance: 0.5 }]);
        assert!(decode_ep_component_scores(&nan_blob, 1, 1).is_none());
        let neg_var_blob = encode_ep_component_scores(&[Score { mean: 0.0, variance: -0.1 }]);
        assert!(decode_ep_component_scores(&neg_var_blob, 1, 1).is_none());
    }

    #[test]
    fn offload_threshold_and_lpt_buckets_balance_heaviest_first() {
        assert!(!should_offload_ep_components([(10, 20), (15, 30)]));
        assert!(should_offload_ep_components([(40, 1)]));
        assert!(should_offload_ep_components([(30, 0), (30, 0), (30, 0)]));

        assert_eq!(partition_ep_lpt_buckets(&[(10, 5)], 0), Vec::<Vec<usize>>::new());
        // Weights: idx0=1000, idx1=8000, idx2=27000, idx3=8000 -> sorted order: [2, 1, 3, 0]
        // 2 workers: b0=[2](27000), b1=[1](8000), b1=[1,3](16000), b1=[1,3,0](17000)
        let buckets = partition_ep_lpt_buckets(&[(10, 0), (20, 0), (30, 0), (20, 0)], 2);
        assert_eq!(buckets, vec![vec![2], vec![1, 3, 0]]);
    }
}
