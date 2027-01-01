use std::{
    collections::{HashMap, HashSet},
    sync::{
        Arc, Mutex,
        atomic::{AtomicU8, AtomicU64, Ordering},
    },
    time::Duration,
};

use tokio::sync::{OwnedSemaphorePermit, Semaphore, watch};

use super::CatalogService;
use crate::{
    ranking::{
        EpComponent, EpComponentDigest, Score, decode_ep_component_scores,
        encode_ep_component_scores, ep_component_digest, extract_ep_components,
        partition_ep_lpt_buckets, should_offload_ep_components, solve_ep_component,
    },
    service::AppError,
    util::clock::now_utc,
};

const SPAWN_BLOCKING_ORDERINGS_THRESHOLD: usize = 150;
const MAX_CACHED_EP_SCOPES: usize = 64;
pub(super) const MAX_CACHED_EP_COMPONENTS: usize = 512;
const MAX_PERSISTED_EP_COMPONENTS: usize = 1024;
const MAX_CONCURRENT_EP_RUNS: usize = 4;
const EP_CACHE_TOUCH_INTERVAL_SECS: i64 = 3_600;
const EP_CACHE_BG_WRITE_LOCK_TIMEOUT: Duration = Duration::from_millis(50);
const EP_CACHE_WARM_WRITE_LOCK_TIMEOUT: Duration = Duration::from_millis(250);

const WARM_IDLE: u8 = 0;
const WARM_RUNNING: u8 = 1;
const WARM_DIRTY: u8 = 2;

pub(super) type ScopeRevision = (i64, i64, i64);
type OrderingsArc = Arc<Vec<Vec<Vec<String>>>>;
type ComparedIdsArc = Arc<Vec<String>>;
type ComponentDigest = EpComponentDigest;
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

pub(super) fn build_scope_snapshot(orderings: Vec<Vec<Vec<String>>>) -> ScopeOrderingsSnapshot {
    let compared_ids = collect_compared_ids(&orderings);
    let raw_components = extract_ep_components(&compared_ids, &orderings);
    let mut components = Vec::with_capacity(raw_components.len());
    let mut item_to_component = HashMap::with_capacity(compared_ids.len());
    for comp in raw_components {
        let comp_idx = components.len();
        let digest = ep_component_digest(&comp);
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

/// Solves a batch of EP component work items either inline (for small batches) or across LPT
/// load-balanced `spawn_blocking` workers, preserving exact input order and (when `semaphore` is
/// supplied) moving owned permits directly into each blocking worker so cancellation never leaks
/// permits or oversubscribes the pool.
#[expect(clippy::significant_drop_tightening)]
async fn run_solve_ep_batch<T, R, F>(
    items: Vec<T>,
    semaphore: Option<&Arc<Semaphore>>,
    dims_of: impl Fn(&T) -> (usize, usize),
    solve_one: F,
) -> Result<Vec<R>, AppError>
where
    T: Send + 'static,
    R: Send + 'static,
    F: Fn(T) -> R + Clone + Send + 'static,
{
    if items.is_empty() {
        return Ok(Vec::new());
    }

    let primary_permit = match semaphore {
        Some(sem) => Some(
            Arc::clone(sem)
                .acquire_owned()
                .await
                .map_err(|e| AppError::Internal(anyhow::anyhow!("EP semaphore closed: {e}")))?,
        ),
        None => None,
    };

    let dims: Vec<(usize, usize)> = items.iter().map(&dims_of).collect();
    if !should_offload_ep_components(dims.iter().copied()) {
        let results = items.into_iter().map(solve_one).collect();
        drop(primary_permit);
        return Ok(results);
    }

    let desired_workers = std::thread::available_parallelism()
        .map_or(1, std::num::NonZeroUsize::get)
        .min(MAX_CONCURRENT_EP_RUNS)
        .min(items.len());

    let worker_permits: Vec<Option<OwnedSemaphorePermit>> = semaphore.map_or_else(
        || (0..desired_workers).map(|_| None).collect(),
        |sem| {
            let mut permits = Vec::with_capacity(desired_workers);
            permits.push(primary_permit);
            for _ in 1..desired_workers {
                match Arc::clone(sem).try_acquire_owned() {
                    Ok(extra) => permits.push(Some(extra)),
                    Err(_) => break,
                }
            }
            permits
        },
    );

    let comp_len = items.len();
    let index_buckets = partition_ep_lpt_buckets(&dims, worker_permits.len());
    let mut slots: Vec<Option<T>> = items.into_iter().map(Some).collect();

    let mut join_set = tokio::task::JoinSet::new();
    for (indices, worker_permit) in index_buckets.into_iter().zip(worker_permits) {
        if indices.is_empty() {
            drop(worker_permit);
            continue;
        }
        let bucket: Vec<(usize, T)> = indices
            .into_iter()
            .filter_map(|orig_idx| slots[orig_idx].take().map(|item| (orig_idx, item)))
            .collect();
        let solve_fn = solve_one.clone();
        join_set.spawn_blocking(move || {
            // Keep any owned semaphore permit alive until this blocking worker exits, even if the
            // awaiting HTTP request future is cancelled/dropped mid-solve.
            let _permit = worker_permit;
            bucket
                .into_iter()
                .map(|(orig_idx, item)| (orig_idx, solve_fn(item)))
                .collect::<Vec<_>>()
        });
    }

    let mut ordered: Vec<Option<R>> = (0..comp_len).map(|_| None).collect();
    while let Some(res) = join_set.join_next().await {
        let solved_bucket =
            res.map_err(|e| AppError::Internal(anyhow::anyhow!("EP inference task failed: {e}")))?;
        for (orig_idx, solved) in solved_bucket {
            ordered[orig_idx] = Some(solved);
        }
    }
    Ok(ordered.into_iter().flatten().collect())
}

/// Solves a batch of claimed components while holding owned semaphore permits moved directly into
/// each blocking worker and publishing each component to `cache` + waking its waiters immediately
/// upon completion (eliminating head-of-line blocking for waiters).
async fn run_solve_claimed_ep_components(
    cache: &EpScoreCache,
    claimed: Vec<(IndexedEpComponent, InFlightGuard)>,
) -> Result<Vec<(IndexedEpComponent, ComponentScoresArc)>, AppError> {
    if claimed.is_empty() {
        return Ok(Vec::new());
    }

    #[cfg(test)]
    cache.component_solves.fetch_add(u64::try_from(claimed.len()).unwrap_or(0), Ordering::Relaxed);

    let cache_clone = cache.clone();
    run_solve_ep_batch(
        claimed,
        Some(&cache.semaphore),
        |(indexed, _)| (indexed.component.items.len(), indexed.component.pairs.len()),
        move |(indexed, guard)| {
            let scores_arc = Arc::new(solve_ep_component(&indexed.component));
            cache_clone.insert_component(indexed.digest, Arc::clone(&scores_arc));
            guard.finish(Arc::clone(&scores_arc));
            (indexed, scores_arc)
        },
    )
    .await
}

pub(super) async fn run_solve_ep_components(
    components: Vec<IndexedEpComponent>,
) -> Result<Vec<(IndexedEpComponent, Option<Vec<Score>>)>, AppError> {
    run_solve_ep_batch(
        components,
        None,
        |indexed| (indexed.component.items.len(), indexed.component.pairs.len()),
        |indexed| {
            let solved = solve_ep_component(&indexed.component);
            (indexed, solved)
        },
    )
    .await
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

    #[expect(clippy::too_many_lines)]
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

                    let now_secs = now_utc().timestamp_secs();
                    let mut to_touch: Vec<ComponentDigest> = Vec::new();
                    let mut to_solve: Vec<(IndexedEpComponent, InFlightGuard)> = Vec::new();
                    for (indexed, guard) in claimed {
                        if let Some((stored_count, blob, updated_at)) =
                            persisted.get(&indexed.digest)
                            && let Some(decoded) = decode_ep_component_scores(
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
                                let blob = encode_ep_component_scores(scores);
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
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn run_solve_ep_components_preserves_order_across_parallel_workers() {
        // Create 6 components with total cubic work > EP_OFFLOAD_CUBIC_WORK so multi-worker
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
            let digest = ep_component_digest(&comp);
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
