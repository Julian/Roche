use std::{
    collections::{HashMap, HashSet},
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
};

use sha2::{Digest, Sha256};
use tokio::sync::{Semaphore, watch};

use super::CatalogService;
use crate::{
    ranking::{EpComponent, Score, extract_ep_components, solve_ep_component},
    service::AppError,
};

const SPAWN_BLOCKING_EP_THRESHOLD: usize = 150;
const MAX_CACHED_EP_SCOPES: usize = 64;
pub(super) const MAX_CACHED_EP_COMPONENTS: usize = 512;
const MAX_CONCURRENT_EP_RUNS: usize = 4;

pub(super) type ScopeRevision = (i64, i64, i64);
type OrderingsArc = Arc<Vec<Vec<Vec<String>>>>;
type ComparedIdsArc = Arc<Vec<String>>;
type ComponentDigest = [u8; 32];
type ComponentScoresArc = Arc<Option<Vec<Score>>>;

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

/// Bounded in-memory cache of scope-level comparison orderings + precomputed connected-component
/// indices keyed by `(scope_collection_id, (count, max_sync_seq, sum_sync_seq))` and per-component
/// Expectation Propagation scores keyed by 32-byte SHA-256 component digest, with in-flight solve
/// coalescing and a concurrency semaphore.
///
/// Caching EP per connected component ensures submitting or undoing a comparison in one list
/// (e.g. `artists`) never re-solves unrelated components (e.g. hundreds of `albums`).
#[derive(Debug, Clone)]
pub struct EpScoreCache {
    scopes: crate::util::cache::SyncBoundedLruCache<Option<String>, CachedScopeOrderings>,
    components: crate::util::cache::SyncBoundedLruCache<ComponentDigest, ComponentScoresArc>,
    in_flight: InFlightMap,
    semaphore: Arc<Semaphore>,
    next_gen: Arc<AtomicU64>,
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
            scopes: crate::util::cache::SyncBoundedLruCache::new(MAX_CACHED_EP_SCOPES),
            components: crate::util::cache::SyncBoundedLruCache::new(MAX_CACHED_EP_COMPONENTS),
            in_flight: Arc::new(Mutex::new(HashMap::new())),
            semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_EP_RUNS)),
            next_gen: Arc::new(AtomicU64::new(1)),
            #[cfg(test)]
            component_solves: Arc::new(AtomicU64::new(0)),
        }
    }

    #[cfg(test)]
    #[must_use]
    pub fn component_solve_count(&self) -> u64 {
        self.component_solves.load(Ordering::Relaxed)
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
        self.scopes.get_if(&key, |entry| entry.revision == revision).map(|entry| entry.snapshot)
    }

    pub(super) fn insert_scope(
        &self,
        scope: Option<&str>,
        revision: ScopeRevision,
        generation: u64,
        snapshot: ScopeOrderingsSnapshot,
    ) {
        let key = scope.map(ToOwned::to_owned);
        self.scopes.insert_if(
            key,
            CachedScopeOrderings { revision, generation, snapshot },
            |existing| existing.generation <= generation,
        );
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

fn component_digest(component: &EpComponent) -> ComponentDigest {
    let mut hasher = Sha256::new();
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

pub(super) async fn run_solve_ep_components(
    components: Vec<IndexedEpComponent>,
) -> Result<Vec<(IndexedEpComponent, Option<Vec<Score>>)>, AppError> {
    let total_items: usize = components.iter().map(|c| c.component.items.len()).sum();
    let total_pairs: usize = components.iter().map(|c| c.component.pairs.len()).sum();
    if total_items >= SPAWN_BLOCKING_EP_THRESHOLD || total_pairs >= SPAWN_BLOCKING_EP_THRESHOLD {
        tokio::task::spawn_blocking(move || {
            components
                .into_iter()
                .map(|indexed| {
                    let solved = solve_ep_component(&indexed.component);
                    (indexed, solved)
                })
                .collect()
        })
        .await
        .map_err(|e| AppError::Internal(anyhow::anyhow!("EP inference task failed: {e}")))
    } else {
        Ok(components
            .into_iter()
            .map(|indexed| {
                let solved = solve_ep_component(&indexed.component);
                (indexed, solved)
            })
            .collect())
    }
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

        let snapshot = if orderings.len() >= SPAWN_BLOCKING_EP_THRESHOLD {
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

    /// Infers EP scores ONLY for connected components intersecting `target_ids`, using the
    /// precomputed revision-level component index on `snapshot` (O(`target_ids.len()`) on cache
    /// hits with zero graph rebuilding), reusing cached per-component solutions across revisions,
    /// and coalescing concurrent misses on the same component.
    pub(super) async fn infer_scores_for_targets(
        &self,
        snapshot: &ScopeOrderingsSnapshot,
        target_ids: &[String],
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
                    let permit = cache.semaphore.acquire().await.map_err(|e| {
                        AppError::Internal(anyhow::anyhow!("EP semaphore closed: {e}"))
                    })?;

                    #[cfg(test)]
                    cache
                        .component_solves
                        .fetch_add(u64::try_from(claimed.len()).unwrap_or(0), Ordering::Relaxed);

                    let mut to_solve = Vec::with_capacity(claimed.len());
                    let mut guards = Vec::with_capacity(claimed.len());
                    for (indexed, guard) in claimed {
                        to_solve.push(indexed);
                        guards.push(guard);
                    }
                    let solved_batch = run_solve_ep_components(to_solve).await?;
                    for ((indexed, scores_opt), guard) in solved_batch.into_iter().zip(guards) {
                        let scores_arc = Arc::new(scores_opt);
                        cache.insert_component(indexed.digest, Arc::clone(&scores_arc));
                        // Deliver directly to waiters so LRU eviction under >512 components or
                        // concurrent cache churn can never drop a freshly solved result.
                        guard.finish(Arc::clone(&scores_arc));
                        resolved.push((indexed, scores_arc));
                    }
                    drop(permit);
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
