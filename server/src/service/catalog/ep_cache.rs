use std::{
    collections::{HashMap, HashSet},
    sync::{
        Arc, Mutex,
        atomic::{AtomicU8, AtomicU64, Ordering},
    },
    time::Duration,
};

use sha2::{Digest, Sha256};
use tokio::sync::{OwnedSemaphorePermit, Semaphore, watch};

use super::CatalogService;
use crate::{
    ranking::{
        EP_SOLVER_VERSION, EpComponent, PRIOR_ALPHA, Score, extract_ep_components,
        solve_ep_component,
    },
    service::AppError,
    util::clock::now_utc,
};

const SPAWN_BLOCKING_ORDERINGS_THRESHOLD: usize = 150;
const SPAWN_BLOCKING_MIN_MAX_N: usize = 40;
const SPAWN_BLOCKING_CUBIC_WORK: u64 = 64_000;
const MAX_CACHED_EP_SCOPES: usize = 64;
pub(super) const MAX_CACHED_EP_COMPONENTS: usize = 512;
const MAX_PERSISTED_EP_COMPONENTS: usize = 1024;
const MAX_CONCURRENT_EP_RUNS: usize = 4;
const EP_CACHE_BLOB_VERSION: u8 = 1;
const EP_DIGEST_DOMAIN_TAG: &[u8] = b"roche-ep-v1";
const EP_CACHE_TOUCH_INTERVAL_SECS: i64 = 3_600;
const EP_CACHE_BG_WRITE_LOCK_TIMEOUT: Duration = Duration::from_millis(50);
const EP_CACHE_WARM_WRITE_LOCK_TIMEOUT: Duration = Duration::from_millis(250);

const WARM_IDLE: u8 = 0;
const WARM_RUNNING: u8 = 1;
const WARM_DIRTY: u8 = 2;

pub(super) type ScopeRevision = (i64, i64, i64);
type OrderingsArc = Arc<Vec<Vec<Vec<String>>>>;
type ComparedIdsArc = Arc<Vec<String>>;
type ComponentDigest = [u8; 32];
type ComponentScoresArc = Arc<Option<Vec<Score>>>;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PersistMode {
    /// Spawn SQLite cache persistence off the foreground GET path so page latency never waits on
    /// SQLite write locks.
    Background,
    /// Await SQLite cache persistence directly (used by background cache warming and tests).
    Awaited,
}

#[derive(Debug, Clone)]
pub(super) struct IndexedEpComponent {
    pub(super) digest: ComponentDigest,
    pub(super) component: Arc<EpComponent>,
}

#[derive(Debug, Clone)]
pub(super) struct ScopeOrderingsSnapshot {
    pub(super) orderings: OrderingsArc,
    pub(super) compared_ids: ComparedIdsArc,
    pub(super) components: Arc<Vec<IndexedEpComponent>>,
    pub(super) item_to_component: Arc<HashMap<String, usize>>,
}

#[derive(Debug, Clone)]
struct CachedScopeOrderings {
    revision: ScopeRevision,
    generation: u64,
    snapshot: ScopeOrderingsSnapshot,
}

type InFlightMap =
    Arc<Mutex<HashMap<ComponentDigest, watch::Receiver<Option<ComponentScoresArc>>>>>;

pub(super) struct InFlightGuard {
    in_flight: InFlightMap,
    digest: ComponentDigest,
    pub(super) tx: Option<watch::Sender<Option<ComponentScoresArc>>>,
}

impl InFlightGuard {
    pub(super) fn finish(mut self, scores: ComponentScoresArc) {
        let mut guard = self.in_flight.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.remove(&self.digest);
        drop(guard);
        if let Some(tx) = self.tx.take() {
            let _ = tx.send(Some(scores));
        }
    }
}

impl Drop for InFlightGuard {
    fn drop(&mut self) {
        if let Some(tx) = self.tx.take() {
            let mut guard =
                self.in_flight.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
            guard.remove(&self.digest);
            drop(guard);
            drop(tx);
        }
    }
}

pub(super) enum ComponentClaim {
    Hit(ComponentScoresArc),
    Leader(InFlightGuard),
    Wait(watch::Receiver<Option<ComponentScoresArc>>),
}

/// RAII guard ensuring `EpScoreCache`'s single-flight warm state always returns to `WARM_IDLE`
/// even if the background warm task is cancelled or panics.
pub struct WarmStateGuard {
    state: Arc<AtomicU8>,
    armed: bool,
}

impl WarmStateGuard {
    /// Finishes one warm pass. Returns `true` if another mutation arrived during this pass (so
    /// the caller should run one more pass), or `false` if the state transitioned back to idle.
    pub(crate) fn finish_pass(&mut self) -> bool {
        loop {
            match self.state.compare_exchange(
                WARM_DIRTY,
                WARM_RUNNING,
                Ordering::AcqRel,
                Ordering::Acquire,
            ) {
                Ok(_) => return true,
                Err(WARM_RUNNING) => {
                    if self
                        .state
                        .compare_exchange(
                            WARM_RUNNING,
                            WARM_IDLE,
                            Ordering::AcqRel,
                            Ordering::Acquire,
                        )
                        .is_ok()
                    {
                        self.armed = false;
                        return false;
                    }
                }
                Err(_) => {
                    self.armed = false;
                    return false;
                }
            }
        }
    }
}

impl Drop for WarmStateGuard {
    fn drop(&mut self) {
        if self.armed {
            self.state.store(WARM_IDLE, Ordering::Release);
        }
    }
}

/// Bounded in-memory cache of scope-level comparison orderings + precomputed connected-component
/// indices keyed by `(scope_collection_id, (count, max_sync_seq, sum_sync_seq))` and per-component
/// Expectation Propagation scores keyed by 32-byte SHA-256 component digest, with in-flight solve
/// coalescing, single-flight background warm coalescing, and a bounded concurrency semaphore.
///
/// Caching EP per connected component ensures submitting or undoing a comparison in one list
/// (e.g. `artists`) never re-solves unrelated components (e.g. hundreds of `albums`).
#[derive(Debug, Clone)]
pub struct EpScoreCache {
    scopes: moka::sync::Cache<Option<String>, CachedScopeOrderings>,
    components: moka::sync::Cache<ComponentDigest, ComponentScoresArc>,
    in_flight: InFlightMap,
    semaphore: Arc<Semaphore>,
    next_gen: Arc<AtomicU64>,
    warm_state: Arc<AtomicU8>,
    #[cfg(test)]
    component_solves: Arc<AtomicU64>,
}

impl Default for EpScoreCache {
    fn default() -> Self {
        Self::new()
    }
}

impl EpScoreCache {
    #[must_use]
    pub fn new() -> Self {
        Self {
            scopes: moka::sync::Cache::new(MAX_CACHED_EP_SCOPES as u64),
            components: moka::sync::Cache::new(MAX_CACHED_EP_COMPONENTS as u64),
            in_flight: Arc::new(Mutex::new(HashMap::new())),
            semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_EP_RUNS)),
            next_gen: Arc::new(AtomicU64::new(1)),
            warm_state: Arc::new(AtomicU8::new(WARM_IDLE)),
            #[cfg(test)]
            component_solves: Arc::new(AtomicU64::new(0)),
        }
    }

    #[cfg(test)]
    #[must_use]
    pub fn component_solve_count(&self) -> u64 {
        self.component_solves.load(Ordering::Relaxed)
    }

    /// Attempts to claim single-flight ownership of a background EP cache warm.
    ///
    /// Returns `Some(guard)` if no warm is currently active; otherwise marks the active warm as
    /// dirty so it coalesces a follow-up pass once its current pass finishes, and returns `None`.
    pub(crate) fn try_claim_warm(&self) -> Option<WarmStateGuard> {
        loop {
            match self.warm_state.compare_exchange(
                WARM_IDLE,
                WARM_RUNNING,
                Ordering::AcqRel,
                Ordering::Acquire,
            ) {
                Ok(_) => {
                    return Some(WarmStateGuard {
                        state: Arc::clone(&self.warm_state),
                        armed: true,
                    });
                }
                Err(WARM_RUNNING) => {
                    if self
                        .warm_state
                        .compare_exchange(
                            WARM_RUNNING,
                            WARM_DIRTY,
                            Ordering::AcqRel,
                            Ordering::Acquire,
                        )
                        .is_ok()
                    {
                        return None;
                    }
                }
                Err(_) => return None,
            }
        }
    }

    pub(super) fn allocate_generation(&self) -> u64 {
        self.next_gen.fetch_add(1, Ordering::Relaxed)
    }

    pub(super) fn get_scope(
        &self,
        scope: Option<&str>,
        revision: ScopeRevision,
    ) -> Option<ScopeOrderingsSnapshot> {
        let key = scope.map(ToOwned::to_owned);
        self.scopes.get(&key).filter(|entry| entry.revision == revision).map(|entry| entry.snapshot)
    }

    pub(super) fn insert_scope(
        &self,
        scope: Option<&str>,
        revision: ScopeRevision,
        generation: u64,
        snapshot: ScopeOrderingsSnapshot,
    ) {
        let key = scope.map(ToOwned::to_owned);
        self.scopes.entry(key).and_compute_with(|maybe_entry| {
            if maybe_entry.as_ref().is_some_and(|e| e.value().generation > generation) {
                moka::ops::compute::Op::Nop
            } else {
                moka::ops::compute::Op::Put(CachedScopeOrderings { revision, generation, snapshot })
            }
        });
    }

    pub(super) fn get_component(&self, digest: ComponentDigest) -> Option<ComponentScoresArc> {
        self.components.get(&digest)
    }

    pub(super) fn insert_component(&self, digest: ComponentDigest, scores: ComponentScoresArc) {
        self.components.insert(digest, scores);
    }

    pub(super) fn claim_or_wait_component(&self, digest: ComponentDigest) -> ComponentClaim {
        if let Some(hit) = self.get_component(digest) {
            return ComponentClaim::Hit(hit);
        }
        let inflight_guard = {
            let mut guard =
                self.in_flight.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
            if let Some(rx) = guard.get(&digest) {
                return ComponentClaim::Wait(rx.clone());
            }
            let (tx, rx) = watch::channel(None);
            guard.insert(digest, rx);
            drop(guard);
            InFlightGuard { in_flight: Arc::clone(&self.in_flight), digest, tx: Some(tx) }
        };
        // Re-check after claiming leadership in case a previous leader inserted and dropped its
        // in-flight entry right before we acquired `in_flight`.
        if let Some(hit) = self.get_component(digest) {
            inflight_guard.finish(Arc::clone(&hit));
            return ComponentClaim::Hit(hit);
        }
        ComponentClaim::Leader(inflight_guard)
    }
}

pub(super) fn component_digest(component: &EpComponent) -> ComponentDigest {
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

pub(super) fn build_scope_snapshot(orderings: Vec<Vec<Vec<String>>>) -> ScopeOrderingsSnapshot {
    let compared_ids = collect_compared_ids(&orderings);
    let raw_components = extract_ep_components(&compared_ids, &orderings);
    let mut components = Vec::with_capacity(raw_components.len());
    let mut item_to_component = HashMap::with_capacity(compared_ids.len());
    for comp in raw_components {
        let comp_idx = components.len();
        let digest = component_digest(&comp);
        for item in &comp.items {
            item_to_component.insert(item.clone(), comp_idx);
        }
        components.push(IndexedEpComponent { digest, component: Arc::new(comp) });
    }
    ScopeOrderingsSnapshot {
        orderings: Arc::new(orderings),
        compared_ids: Arc::new(compared_ids),
        components: Arc::new(components),
        item_to_component: Arc::new(item_to_component),
    }
}

fn collect_compared_ids(orderings: &[Vec<Vec<String>>]) -> Vec<String> {
    let mut compared_ids: Vec<String> = Vec::new();
    let mut seen: HashSet<&str> = HashSet::new();
    for ord in orderings {
        for group in ord {
            for id in group {
                if seen.insert(id.as_str()) {
                    compared_ids.push(id.clone());
                }
            }
        }
    }
    compared_ids
}

fn encode_component_scores(scores: &[Score]) -> Vec<u8> {
    let mut out = Vec::with_capacity(2 + scores.len().saturating_mul(16));
    out.push(EP_CACHE_BLOB_VERSION);
    out.push(1);
    for s in scores {
        out.extend_from_slice(&s.mean.to_le_bytes());
        out.extend_from_slice(&s.variance.to_le_bytes());
    }
    out
}

fn decode_component_scores(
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

const fn component_work_estimate(component: &EpComponent) -> u128 {
    let n = component.items.len() as u128;
    let m = component.pairs.len() as u128;
    n.saturating_mul(n).saturating_mul(n).saturating_add(m)
}

fn should_offload_components<'a>(components: impl Iterator<Item = &'a IndexedEpComponent>) -> bool {
    let mut max_n = 0usize;
    let mut total_work = 0u64;
    for indexed in components {
        let n = indexed.component.items.len();
        max_n = max_n.max(n);
        let n64 = n as u64;
        let m64 = indexed.component.pairs.len() as u64;
        total_work = total_work
            .saturating_add(n64.saturating_mul(n64).saturating_mul(n64))
            .saturating_add(m64);
    }
    max_n >= SPAWN_BLOCKING_MIN_MAX_N || total_work >= SPAWN_BLOCKING_CUBIC_WORK
}

fn partition_into_buckets<T>(
    items: Vec<(usize, u128, T)>,
    worker_count: usize,
) -> Vec<Vec<(usize, T)>> {
    let mut ranked = items;
    ranked.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));

    let mut buckets: Vec<Vec<(usize, T)>> = (0..worker_count).map(|_| Vec::new()).collect();
    let mut bucket_loads: Vec<u128> = vec![0; worker_count];
    for (orig_idx, work, item) in ranked {
        let target = bucket_loads
            .iter()
            .enumerate()
            .min_by_key(|&(_, &load)| load)
            .map_or(0, |(idx, _)| idx);
        bucket_loads[target] = bucket_loads[target].saturating_add(work);
        buckets[target].push((orig_idx, item));
    }
    buckets
}

/// Solves a batch of claimed components while holding owned semaphore permits moved directly into
/// each blocking worker (preventing semaphore oversubscription and caller-cancellation leaks) and
/// publishing each component to `cache` + waking its waiters immediately upon completion.
#[allow(clippy::significant_drop_tightening)]
async fn run_solve_claimed_ep_components(
    cache: &EpScoreCache,
    claimed: Vec<(IndexedEpComponent, InFlightGuard)>,
) -> Result<Vec<(IndexedEpComponent, ComponentScoresArc)>, AppError> {
    if claimed.is_empty() {
        return Ok(Vec::new());
    }

    let primary_permit = Arc::clone(&cache.semaphore)
        .acquire_owned()
        .await
        .map_err(|e| AppError::Internal(anyhow::anyhow!("EP semaphore closed: {e}")))?;

    #[cfg(test)]
    cache.component_solves.fetch_add(u64::try_from(claimed.len()).unwrap_or(0), Ordering::Relaxed);

    if !should_offload_components(claimed.iter().map(|(c, _)| c)) {
        let mut results = Vec::with_capacity(claimed.len());
        for (indexed, guard) in claimed {
            let scores_arc = Arc::new(solve_ep_component(&indexed.component));
            cache.insert_component(indexed.digest, Arc::clone(&scores_arc));
            guard.finish(Arc::clone(&scores_arc));
            results.push((indexed, scores_arc));
        }
        drop(primary_permit);
        return Ok(results);
    }

    let desired_workers = std::thread::available_parallelism()
        .map_or(1, std::num::NonZeroUsize::get)
        .min(MAX_CONCURRENT_EP_RUNS)
        .min(claimed.len());

    let mut permits: Vec<OwnedSemaphorePermit> = Vec::with_capacity(desired_workers);
    permits.push(primary_permit);
    for _ in 1..desired_workers {
        match Arc::clone(&cache.semaphore).try_acquire_owned() {
            Ok(extra) => permits.push(extra),
            Err(_) => break,
        }
    }

    let worker_count = permits.len();
    let comp_len = claimed.len();
    let ranked_items: Vec<(usize, u128, (IndexedEpComponent, InFlightGuard))> = claimed
        .into_iter()
        .enumerate()
        .map(|(orig_idx, pair)| {
            let work = component_work_estimate(&pair.0.component);
            (orig_idx, work, pair)
        })
        .collect();
    let buckets = partition_into_buckets(ranked_items, worker_count);

    let mut join_set = tokio::task::JoinSet::new();
    for (bucket, worker_permit) in buckets.into_iter().zip(permits) {
        if bucket.is_empty() {
            drop(worker_permit);
            continue;
        }
        let cache_clone = cache.clone();
        join_set.spawn_blocking(move || {
            // Keep the owned semaphore permit alive until this blocking worker exits, even if the
            // awaiting HTTP request future is cancelled/dropped mid-solve.
            let _permit = worker_permit;
            let mut solved_bucket = Vec::with_capacity(bucket.len());
            for (orig_idx, (indexed, guard)) in bucket {
                let scores_arc = Arc::new(solve_ep_component(&indexed.component));
                cache_clone.insert_component(indexed.digest, Arc::clone(&scores_arc));
                // Publish immediately per component so fast components never wait behind slow ones
                // in the same batch (eliminating head-of-line blocking for waiters).
                guard.finish(Arc::clone(&scores_arc));
                solved_bucket.push((orig_idx, indexed, scores_arc));
            }
            solved_bucket
        });
    }

    let mut ordered: Vec<Option<(IndexedEpComponent, ComponentScoresArc)>> =
        (0..comp_len).map(|_| None).collect();
    while let Some(res) = join_set.join_next().await {
        let solved_bucket =
            res.map_err(|e| AppError::Internal(anyhow::anyhow!("EP inference task failed: {e}")))?;
        for (orig_idx, indexed, scores_arc) in solved_bucket {
            ordered[orig_idx] = Some((indexed, scores_arc));
        }
    }
    Ok(ordered.into_iter().flatten().collect())
}

pub(super) async fn run_solve_ep_components(
    components: Vec<IndexedEpComponent>,
) -> Result<Vec<(IndexedEpComponent, Option<Vec<Score>>)>, AppError> {
    if components.is_empty() {
        return Ok(Vec::new());
    }
    if !should_offload_components(components.iter()) {
        return Ok(components
            .into_iter()
            .map(|indexed| {
                let solved = solve_ep_component(&indexed.component);
                (indexed, solved)
            })
            .collect());
    }

    let max_workers = std::thread::available_parallelism()
        .map_or(1, std::num::NonZeroUsize::get)
        .min(MAX_CONCURRENT_EP_RUNS)
        .min(components.len());

    let comp_len = components.len();
    let ranked_items: Vec<(usize, u128, IndexedEpComponent)> = components
        .into_iter()
        .enumerate()
        .map(|(orig_idx, indexed)| {
            let work = component_work_estimate(&indexed.component);
            (orig_idx, work, indexed)
        })
        .collect();
    let buckets = partition_into_buckets(ranked_items, max_workers);

    let mut join_set = tokio::task::JoinSet::new();
    for bucket in buckets {
        if bucket.is_empty() {
            continue;
        }
        join_set.spawn_blocking(move || {
            bucket
                .into_iter()
                .map(|(orig_idx, indexed)| {
                    let solved = solve_ep_component(&indexed.component);
                    (orig_idx, indexed, solved)
                })
                .collect::<Vec<_>>()
        });
    }

    let mut ordered: Vec<Option<(IndexedEpComponent, Option<Vec<Score>>)>> =
        (0..comp_len).map(|_| None).collect();
    while let Some(res) = join_set.join_next().await {
        let solved_bucket =
            res.map_err(|e| AppError::Internal(anyhow::anyhow!("EP inference task failed: {e}")))?;
        for (orig_idx, indexed, solved) in solved_bucket {
            ordered[orig_idx] = Some((indexed, solved));
        }
    }
    Ok(ordered.into_iter().flatten().collect())
}

impl CatalogService<'_> {
    pub(super) async fn load_scope_orderings(
        &self,
        scope_collection_id: Option<&str>,
    ) -> Result<ScopeOrderingsSnapshot, AppError> {
        if let Some(cache) = self.ep_cache {
            let rev = self.repo.comparison_scope_revision(scope_collection_id).await?;
            if let Some(hit) = cache.get_scope(scope_collection_id, rev) {
                return Ok(hit);
            }
        }

        // Read `(revision, orderings)` atomically inside one read snapshot so cached orderings
        // can never pair a newer revision with older orderings (or vice versa).
        let generation = self.ep_cache.map_or(0, EpScoreCache::allocate_generation);
        let (fresh_rev, orderings) =
            self.repo.load_revision_and_orderings_for_scope(scope_collection_id).await?;
        self.build_or_reuse_scope_snapshot(scope_collection_id, fresh_rev, generation, orderings)
            .await
    }

    /// Builds or reuses a cached [`ScopeOrderingsSnapshot`] from `(revision, orderings)` already
    /// fetched inside a batched read transaction (avoiding extra per-scope SQL queries).
    pub(super) async fn build_or_reuse_scope_snapshot(
        &self,
        scope_collection_id: Option<&str>,
        revision: ScopeRevision,
        generation: u64,
        orderings: Vec<Vec<Vec<String>>>,
    ) -> Result<ScopeOrderingsSnapshot, AppError> {
        if let Some(cache) = self.ep_cache
            && let Some(hit) = cache.get_scope(scope_collection_id, revision)
        {
            return Ok(hit);
        }

        let snapshot = if orderings.len() >= SPAWN_BLOCKING_ORDERINGS_THRESHOLD {
            tokio::task::spawn_blocking(move || build_scope_snapshot(orderings))
                .await
                .map_err(|e| AppError::Internal(anyhow::anyhow!("EP graph build failed: {e}")))?
        } else {
            build_scope_snapshot(orderings)
        };
        if let Some(cache) = self.ep_cache {
            cache.insert_scope(scope_collection_id, revision, generation, snapshot.clone());
        }
        Ok(snapshot)
    }

    /// Pre-warms all global connected components into both the in-memory and SQLite EP caches.
    pub async fn warm_global_ep_cache(&self) -> Result<usize, AppError> {
        let scope = self.load_scope_orderings(None).await?;
        if scope.compared_ids.is_empty() {
            return Ok(0);
        }
        let _ = self
            .infer_scores_for_targets_with_mode(&scope, &scope.compared_ids, PersistMode::Awaited)
            .await?;
        Ok(scope.components.len())
    }

    /// Infers EP scores ONLY for connected components intersecting `target_ids`, using the
    /// precomputed revision-level component index on `snapshot` (O(`target_ids.len()`) on cache
    /// hits with zero graph rebuilding), reusing cached per-component solutions across revisions
    /// and server restarts (SQLite backing store), and coalescing concurrent misses.
    pub(super) async fn infer_scores_for_targets(
        &self,
        snapshot: &ScopeOrderingsSnapshot,
        target_ids: &[String],
    ) -> Result<HashMap<String, Score>, AppError> {
        self.infer_scores_for_targets_with_mode(snapshot, target_ids, PersistMode::Background).await
    }

    #[allow(clippy::too_many_lines)]
    async fn infer_scores_for_targets_with_mode(
        &self,
        snapshot: &ScopeOrderingsSnapshot,
        target_ids: &[String],
        persist_mode: PersistMode,
    ) -> Result<HashMap<String, Score>, AppError> {
        if target_ids.is_empty() || snapshot.components.is_empty() {
            return Ok(HashMap::new());
        }

        let mut matched_indices: Vec<usize> = Vec::new();
        for id in target_ids {
            if let Some(&comp_idx) = snapshot.item_to_component.get(id) {
                matched_indices.push(comp_idx);
            }
        }
        if matched_indices.is_empty() {
            return Ok(HashMap::new());
        }
        matched_indices.sort_unstable();
        matched_indices.dedup();

        let mut pending: Vec<IndexedEpComponent> =
            matched_indices.into_iter().map(|idx| snapshot.components[idx].clone()).collect();
        let mut resolved: Vec<(IndexedEpComponent, ComponentScoresArc)> =
            Vec::with_capacity(pending.len());

        if let Some(cache) = self.ep_cache {
            while !pending.is_empty() {
                let mut claimed: Vec<(IndexedEpComponent, InFlightGuard)> = Vec::new();
                let mut waited: Vec<(
                    IndexedEpComponent,
                    watch::Receiver<Option<ComponentScoresArc>>,
                )> = Vec::new();
                for indexed in std::mem::take(&mut pending) {
                    match cache.claim_or_wait_component(indexed.digest) {
                        ComponentClaim::Hit(hit) => resolved.push((indexed, hit)),
                        ComponentClaim::Leader(guard) => claimed.push((indexed, guard)),
                        ComponentClaim::Wait(rx) => waited.push((indexed, rx)),
                    }
                }

                if !claimed.is_empty() {
                    // Check persisted SQLite EP cache before spending CPU solving cold components.
                    let claimed_digests: Vec<ComponentDigest> =
                        claimed.iter().map(|(idx, _)| idx.digest).collect();
                    let persisted =
                        match self.repo.load_ep_component_cache_entries(&claimed_digests).await {
                            Ok(rows) => rows,
                            Err(err) => {
                                tracing::debug!(
                                    error = %err,
                                    "Failed reading persisted EP component cache; solving cold"
                                );
                                HashMap::new()
                            }
                        };

                    let now_secs = now_utc().timestamp();
                    let mut to_touch: Vec<ComponentDigest> = Vec::new();
                    let mut to_solve: Vec<(IndexedEpComponent, InFlightGuard)> = Vec::new();
                    for (indexed, guard) in claimed {
                        if let Some((stored_count, blob, updated_at)) =
                            persisted.get(&indexed.digest)
                            && let Some(decoded) = decode_component_scores(
                                blob,
                                *stored_count,
                                indexed.component.items.len(),
                            )
                        {
                            if now_secs.saturating_sub(*updated_at) >= EP_CACHE_TOUCH_INTERVAL_SECS
                            {
                                to_touch.push(indexed.digest);
                            }
                            let scores_arc = Arc::new(Some(decoded));
                            cache.insert_component(indexed.digest, Arc::clone(&scores_arc));
                            guard.finish(Arc::clone(&scores_arc));
                            resolved.push((indexed, scores_arc));
                            continue;
                        }
                        to_solve.push((indexed, guard));
                    }

                    if !to_touch.is_empty() {
                        match persist_mode {
                            PersistMode::Awaited => {
                                if let Err(err) = self
                                    .repo
                                    .touch_ep_component_cache_entries(
                                        &to_touch,
                                        EP_CACHE_WARM_WRITE_LOCK_TIMEOUT,
                                    )
                                    .await
                                {
                                    tracing::debug!(
                                        error = %err,
                                        "Skipping best-effort EP cache LRU touch"
                                    );
                                }
                            }
                            PersistMode::Background => {
                                let db = self.db.clone();
                                tokio::spawn(async move {
                                    if let Err(err) = db
                                        .catalog()
                                        .touch_ep_component_cache_entries(
                                            &to_touch,
                                            EP_CACHE_BG_WRITE_LOCK_TIMEOUT,
                                        )
                                        .await
                                    {
                                        tracing::debug!(
                                            error = %err,
                                            "Skipping best-effort EP cache LRU touch"
                                        );
                                    }
                                });
                            }
                        }
                    }

                    if !to_solve.is_empty() {
                        let solved_batch = run_solve_claimed_ep_components(cache, to_solve).await?;
                        let mut to_persist: Vec<(ComponentDigest, usize, Vec<u8>)> =
                            Vec::with_capacity(solved_batch.len());
                        for (indexed, scores_arc) in solved_batch {
                            // Never persist non-convergent `None` results to SQLite; keep negative
                            // cache entries strictly in memory so future runs can retry.
                            if let Some(ref scores) = *scores_arc {
                                let blob = encode_component_scores(scores);
                                to_persist.push((
                                    indexed.digest,
                                    indexed.component.items.len(),
                                    blob,
                                ));
                            }
                            resolved.push((indexed, scores_arc));
                        }

                        if !to_persist.is_empty() {
                            match persist_mode {
                                PersistMode::Awaited => {
                                    if let Err(err) = self
                                        .repo
                                        .save_ep_component_cache_entries(
                                            &to_persist,
                                            MAX_PERSISTED_EP_COMPONENTS,
                                            EP_CACHE_WARM_WRITE_LOCK_TIMEOUT,
                                        )
                                        .await
                                    {
                                        tracing::debug!(
                                            error = %err,
                                            "Skipping best-effort EP cache persistence"
                                        );
                                    }
                                }
                                PersistMode::Background => {
                                    let db = self.db.clone();
                                    tokio::spawn(async move {
                                        if let Err(err) = db
                                            .catalog()
                                            .save_ep_component_cache_entries(
                                                &to_persist,
                                                MAX_PERSISTED_EP_COMPONENTS,
                                                EP_CACHE_BG_WRITE_LOCK_TIMEOUT,
                                            )
                                            .await
                                        {
                                            tracing::debug!(
                                                error = %err,
                                                "Skipping best-effort background EP cache persistence"
                                            );
                                        }
                                    });
                                }
                            }
                        }
                    }
                }

                for (indexed, mut rx) in waited {
                    if let Ok(val) = rx.wait_for(Option::is_some).await
                        && let Some(hit) = val.clone()
                    {
                        resolved.push((indexed, hit));
                    } else if let Some(hit) = cache.get_component(indexed.digest) {
                        resolved.push((indexed, hit));
                    } else {
                        // Leader exited without populating (cancelled/errored); retry and claim.
                        pending.push(indexed);
                    }
                }
            }
        } else {
            let solved_batch = run_solve_ep_components(pending).await?;
            for (indexed, scores_opt) in solved_batch {
                resolved.push((indexed, Arc::new(scores_opt)));
            }
        }

        let target_set: HashSet<&str> = target_ids.iter().map(String::as_str).collect();
        let mut out: HashMap<String, Score> = HashMap::with_capacity(target_set.len());
        for (indexed, scores_arc) in resolved {
            if let Some(ref comp_scores) = *scores_arc
                && comp_scores.len() == indexed.component.items.len()
            {
                for (id, &score) in indexed.component.items.iter().zip(comp_scores.iter()) {
                    if target_set.contains(id.as_str()) {
                        out.insert(id.clone(), score);
                    }
                }
            }
        }
        Ok(out)
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn decode_component_scores_rejects_corrupt_truncated_and_non_finite_blobs() {
        let valid =
            vec![Score { mean: 1.25, variance: 0.5 }, Score { mean: -0.75, variance: 0.25 }];
        let blob = encode_component_scores(&valid);
        assert_eq!(decode_component_scores(&blob, 2, 2), Some(valid));

        // Wrong version, empty, wrong status flag, wrong count, truncated, or extra trailing bytes.
        assert!(decode_component_scores(&[], 2, 2).is_none());
        assert!(decode_component_scores(&[EP_CACHE_BLOB_VERSION, 0], 2, 2).is_none());
        assert!(decode_component_scores(&[EP_CACHE_BLOB_VERSION + 1, 1], 2, 2).is_none());
        assert!(decode_component_scores(&blob, 1, 2).is_none());
        assert!(decode_component_scores(&blob, 2, 1).is_none());
        assert!(decode_component_scores(&blob[..blob.len() - 1], 2, 2).is_none());
        let mut extended = blob.clone();
        extended.push(0);
        assert!(decode_component_scores(&extended, 2, 2).is_none());

        // Overflowing expected_item_count must cleanly return None.
        assert!(decode_component_scores(&blob, usize::MAX, usize::MAX).is_none());

        // Non-finite mean or negative variance must be rejected.
        let nan_blob = encode_component_scores(&[Score { mean: f64::NAN, variance: 0.5 }]);
        assert!(decode_component_scores(&nan_blob, 1, 1).is_none());
        let neg_var_blob = encode_component_scores(&[Score { mean: 0.0, variance: -0.1 }]);
        assert!(decode_component_scores(&neg_var_blob, 1, 1).is_none());
    }

    #[test]
    fn component_digest_matches_cross_platform_golden_vector() {
        use std::fmt::Write as _;

        let comp = EpComponent {
            items: vec!["entry-a".to_owned(), "entry-b".to_owned(), "entry-c".to_owned()],
            pairs: vec![(0, 1), (1, 2), (0, 2)],
        };
        let digest = component_digest(&comp);
        let mut hex = String::with_capacity(64);
        for b in digest {
            let _ = write!(hex, "{b:02x}");
        }
        // Pinned golden digest verified identically in Android `EpParallelAndComponentCacheTest`.
        assert_eq!(hex, "dd07aebc18b0e00b8a99c5b049b5c8c5c9fb7b94dfab9e5fb31bdb03041848d4");
    }

    #[tokio::test]
    async fn run_solve_ep_components_preserves_order_across_parallel_workers() {
        // Create 6 components with total cubic work > SPAWN_BLOCKING_CUBIC_WORK so multi-worker
        // bucketing runs and verify results preserve exact input ordering and match sequential solves.
        let mut components = Vec::new();
        for comp_idx in 0..6usize {
            let n = 22 + comp_idx * 4;
            let items: Vec<String> = (0..n).map(|i| format!("c{comp_idx}-item-{i:02}")).collect();
            let mut pairs = Vec::new();
            for i in 0..(n - 1) {
                pairs.push((i, i + 1));
                if i + 2 < n {
                    pairs.push((i, i + 2));
                }
            }
            let comp = EpComponent { items, pairs };
            let digest = component_digest(&comp);
            components.push(IndexedEpComponent { digest, component: Arc::new(comp) });
        }

        let expected: Vec<Option<Vec<Score>>> =
            components.iter().map(|c| solve_ep_component(&c.component)).collect();
        let actual = run_solve_ep_components(components.clone()).await.unwrap();
        assert_eq!(actual.len(), components.len());
        for (idx, ((out_comp, out_scores), exp_scores)) in
            actual.into_iter().zip(expected).enumerate()
        {
            assert_eq!(out_comp.digest, components[idx].digest);
            assert_eq!(out_scores, exp_scores);
        }
    }
}
