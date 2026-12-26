use std::{
    collections::{HashMap, HashSet},
    future::Future,
};

#[cfg(test)]
use super::ranking::RankedCollectionView;
use super::{
    CatalogService,
    ranking::{RankedEntryRow, count_relevant_comparisons_with_set},
};
use crate::{
    db::{CatalogEntry, CatalogRepo, CollectionSummary},
    domain::{ListStatusFilter, default_list_status_filter},
    ranking::{
        ClusterRng, MAX_K_DEFAULT, MIN_K, N_QUANTILES, RANDOM_SEED_EVERY, Score, SelectedCluster,
        cmp_title_id_ascii, rescale_to_quantiles_with_uncompared, select_cluster_prioritized,
        split_compared_bands_around_zero_by, tier_label,
    },
    service::AppError,
};

const MAX_COVERED_CLUSTER_RETRIES: usize = 4;
const MAX_FOCUSED_COVERED_RETRIES: usize = 12;

#[derive(Debug, Clone, Default)]
pub struct ClusterSelectFilter {
    pub max_k: usize,
    pub iteration: usize,
    pub focus_ids: Vec<String>,
    pub excluded_ids: Vec<String>,
    pub recent_limit: Option<usize>,
    pub by_creator: Option<String>,
    pub from_parent_id: Option<String>,
}

/// Selected comparison cluster along with its selection-priority order
/// (`[seed, most_confusable, ...]`) so UIs can safely shrink the board width.
#[derive(Debug, Clone, Default)]
pub struct PrioritizedCluster {
    pub entries: Vec<CatalogEntry>,
    pub priority_ids: Vec<String>,
}

/// Request parameters for preparing one interactive ranking session round.
#[derive(Debug, Clone, Copy, Default)]
pub struct RankSessionRequest<'a> {
    pub slug_or_id: &'a str,
    pub want: bool,
    pub focus_id: Option<&'a str>,
    pub done: bool,
    pub random: bool,
    pub max_rounds: usize,
    pub round: usize,
    pub skip_count: usize,
    pub effective_k: usize,
    pub excluded_tokens: Option<&'a HashSet<String>>,
}

/// Prepared state for one interactive ranking round without hydrating unselected collection entries.
#[derive(Debug, Clone)]
pub struct RankSessionSelection {
    pub collection: CollectionSummary,
    pub is_priority_scope: bool,
    pub comparison_count: usize,
    pub total_rows: usize,
    pub focus_row: Option<RankedEntryRow>,
    pub focus_missing: bool,
    pub cluster: PrioritizedCluster,
}

struct FocusRankContext<'a> {
    slug_or_id: &'a str,
    want: bool,
    default_status: ListStatusFilter,
    engaged_compared_ids: &'a [String],
    manual_col_id: Option<&'a str>,
    focus_id: &'a str,
    is_priority: bool,
    total_rows: usize,
    relevant_comparison_count: usize,
    compared_member_ids: &'a [String],
    compared_scores: &'a HashMap<String, Score>,
}

struct ClusterPickRequest<'a> {
    all_member_ids: &'a [String],
    scores: &'a HashMap<String, Score>,
    raw_max_k: usize,
    iteration: usize,
    has_focus: bool,
    seed_pool: Option<&'a [String]>,
    excluded_ids: &'a HashSet<String>,
    max_covered_retries: usize,
}

impl CatalogService<'_> {
    /// Prepares one interactive ranking session round without hydrating thousands of unselected
    /// collection members and without solving unrelated global EP components.
    pub async fn prepare_rank_session<F, T>(
        &self,
        req: &RankSessionRequest<'_>,
        token_of: T,
        is_covered: F,
    ) -> Result<RankSessionSelection, AppError>
    where
        F: Fn(&[String]) -> bool + Send + Sync,
        T: for<'s> Fn(&'s str) -> &'s str + Sync,
    {
        let mut inputs = self.repo.load_collection_rankable_ids(req.slug_or_id, req.want).await?;
        let is_priority = inputs.is_priority_scope;
        let focus_clean = req.focus_id.map(str::trim).filter(|s| !s.is_empty());
        if let Some(fid) = focus_clean
            && !inputs.member_ids.iter().any(|id| id == fid)
            && self.repo.is_entry_in_full_collection(req.slug_or_id, req.want, fid).await?
        {
            inputs.member_ids.push(fid.to_owned());
            inputs.collection.member_count = inputs.member_ids.len();
        }
        let total_rows = inputs.member_ids.len();
        let member_set: HashSet<&str> = inputs.member_ids.iter().map(String::as_str).collect();

        let scope_id = is_priority.then_some(inputs.collection.id.as_str());
        let scope = self.load_scope_orderings(scope_id).await?;
        let relevant_comparison_count =
            count_relevant_comparisons_with_set(&member_set, &scope.orderings);
        inputs.collection.comparison_count = relevant_comparison_count;

        let focus_in_col = focus_clean.is_some_and(|fid| member_set.contains(fid));
        let initial_focus_missing = focus_clean.is_some() && !focus_in_col;
        let need_cluster_if_focus_ok = !(req.done
            || initial_focus_missing
            || (focus_in_col && req.round >= req.max_rounds)
            || total_rows < MIN_K);

        let (compared_member_ids, compared_scores) = if focus_in_col || need_cluster_if_focus_ok {
            let ids: Vec<String> = scope
                .compared_ids
                .iter()
                .filter(|id| member_set.contains(id.as_str()))
                .cloned()
                .collect();
            let scores = self.infer_scores_for_targets(&scope, &ids).await?;
            (ids, scores)
        } else {
            (Vec::new(), HashMap::new())
        };

        let (focus_row, focus_missing) = match focus_clean {
            Some(fid) if focus_in_col => {
                let manual_col_id =
                    (!inputs.collection.is_dynamic()).then_some(inputs.collection.id.as_str());
                let default_status = default_list_status_filter(
                    inputs.collection.role,
                    inputs.collection.rule_json.as_deref(),
                    inputs.collection.has_generator,
                );
                let engaged_ids: &[String] = if default_status == ListStatusFilter::Engaged {
                    &scope.compared_ids
                } else {
                    &[]
                };
                let row = self
                    .compute_focus_ranked_row(&FocusRankContext {
                        slug_or_id: req.slug_or_id,
                        want: req.want,
                        default_status,
                        engaged_compared_ids: engaged_ids,
                        manual_col_id,
                        focus_id: fid,
                        is_priority,
                        total_rows,
                        relevant_comparison_count,
                        compared_member_ids: &compared_member_ids,
                        compared_scores: &compared_scores,
                    })
                    .await?;
                let missing = row.is_none();
                (row, missing)
            }
            Some(_) => (None, true),
            None => (None, false),
        };

        let cluster = if req.done
            || focus_missing
            || (focus_row.is_some() && req.round >= req.max_rounds)
            || total_rows < MIN_K
        {
            PrioritizedCluster::default()
        } else {
            let focus_seed = (!req.random && focus_row.is_some()).then_some(focus_clean).flatten();
            self.select_rank_session_cluster(
                req,
                &inputs.member_ids,
                &compared_scores,
                focus_seed,
                token_of,
                is_covered,
            )
            .await?
        };

        Ok(RankSessionSelection {
            collection: inputs.collection,
            is_priority_scope: is_priority,
            comparison_count: relevant_comparison_count,
            total_rows,
            focus_row,
            focus_missing,
            cluster,
        })
    }

    async fn select_rank_session_cluster<F, T>(
        &self,
        req: &RankSessionRequest<'_>,
        member_ids: &[String],
        compared_scores: &HashMap<String, Score>,
        focus_seed: Option<&str>,
        token_of: T,
        is_covered: F,
    ) -> Result<PrioritizedCluster, AppError>
    where
        F: Fn(&[String]) -> bool + Send + Sync,
        T: for<'s> Fn(&'s str) -> &'s str + Sync,
    {
        let focus_ids: Vec<String> = focus_seed.into_iter().map(ToOwned::to_owned).collect();
        let excluded_ids: HashSet<String> = match req.excluded_tokens {
            Some(tokens) if !tokens.is_empty() => {
                member_ids.iter().filter(|id| tokens.contains(token_of(id))).cloned().collect()
            }
            _ => HashSet::new(),
        };
        let iter_idx = if req.random {
            RANDOM_SEED_EVERY.saturating_add(req.skip_count)
        } else {
            req.round.saturating_add(req.skip_count)
        };
        let mut acceptor = IdClusterAcceptor { is_covered: &is_covered };
        let selected = pick_uncovered_cluster_async(
            &ClusterPickRequest {
                all_member_ids: member_ids,
                scores: compared_scores,
                raw_max_k: req.effective_k,
                iteration: iter_idx,
                has_focus: !focus_ids.is_empty(),
                seed_pool: (!focus_ids.is_empty()).then_some(focus_ids.as_slice()),
                excluded_ids: &excluded_ids,
                max_covered_retries: MAX_COVERED_CLUSTER_RETRIES,
            },
            &mut acceptor,
        )
        .await?
        .unwrap_or(SelectedCluster { ordered_ids: Vec::new(), priority_ids: Vec::new() });
        self.materialize_prioritized_cluster(selected).await
    }

    async fn compute_focus_ranked_row(
        &self,
        ctx: &FocusRankContext<'_>,
    ) -> Result<Option<RankedEntryRow>, AppError> {
        let focus_loaded = self.repo.load_entries_by_ids(&[ctx.focus_id.to_owned()]).await?;
        let Some(focus_entry) = focus_loaded.into_values().next() else {
            return Ok(None);
        };
        let added_at = match ctx.manual_col_id {
            Some(col_id) => self.repo.load_collection_entry_added_at(col_id, ctx.focus_id).await?,
            None => None,
        };

        let mut titles_by_id = self.repo.load_entry_titles_by_ids(ctx.compared_member_ids).await?;
        let mut compared_id_titles: Vec<(String, String)> =
            Vec::with_capacity(ctx.compared_member_ids.len());
        let mut full_compared_scores: HashMap<String, Score> =
            HashMap::with_capacity(ctx.compared_member_ids.len());
        for id in ctx.compared_member_ids {
            if let Some(title) = titles_by_id.remove(id) {
                let sc = ctx.compared_scores.get(id).copied().unwrap_or_default();
                full_compared_scores.insert(id.clone(), sc);
                compared_id_titles.push((id.clone(), title));
            }
        }

        let uncompared_count = ctx.total_rows.saturating_sub(compared_id_titles.len());
        let tier = if !ctx.is_priority && ctx.relevant_comparison_count > 0 {
            let q = rescale_to_quantiles_with_uncompared(
                &full_compared_scores,
                uncompared_count,
                N_QUANTILES,
            );
            q.compared.get(ctx.focus_id).copied().or(q.uncompared).map(tier_label)
        } else {
            None
        };

        let score = full_compared_scores.get(ctx.focus_id).copied().unwrap_or_default();
        let max_abs = full_compared_scores
            .values()
            .map(|s| s.mean.abs())
            .filter(|v| v.is_finite())
            .fold(0.0_f64, f64::max);
        let scale = if max_abs > 0.0 { max_abs } else { 1.0 };
        let bar_pct = ((score.mean / scale + 1.0) * 50.0).clamp(2.0, 100.0);

        let bands = split_compared_bands_around_zero_by(
            compared_id_titles,
            &full_compared_scores,
            uncompared_count > 0,
            |(id, _)| id.as_str(),
            |(_, title)| title.as_str(),
        );
        let zero_band_total = ctx.total_rows.saturating_sub(bands.above.len() + bands.below.len());
        let rank = if let Some(idx) = bands.above.iter().position(|(id, _)| id == ctx.focus_id) {
            idx + 1
        } else if let Some(idx) = bands.below.iter().position(|(id, _)| id == ctx.focus_id) {
            bands.above.len() + zero_band_total + idx + 1
        } else {
            let all_before = self
                .repo
                .count_collection_entries_alpha_before(
                    ctx.slug_or_id,
                    ctx.want,
                    ctx.default_status,
                    ctx.engaged_compared_ids,
                    &focus_entry.title,
                    ctx.focus_id,
                )
                .await?;
            let non_zero_before = bands
                .above
                .iter()
                .chain(bands.below.iter())
                .filter(|(id, title)| {
                    cmp_title_id_ascii(title, id, &focus_entry.title, ctx.focus_id).is_lt()
                })
                .count();
            (bands.above.len() + all_before.saturating_sub(non_zero_before) + 1)
                .clamp(1, ctx.total_rows.max(1))
        };

        Ok(Some(RankedEntryRow {
            rank,
            entry: focus_entry,
            score,
            tier,
            bar_pct,
            added_at,
            is_unranked: false,
        }))
    }

    async fn materialize_prioritized_cluster(
        &self,
        selected: SelectedCluster,
    ) -> Result<PrioritizedCluster, AppError> {
        if selected.ordered_ids.is_empty() {
            return Ok(PrioritizedCluster::default());
        }
        let mut by_id = self.repo.load_entries_by_ids(&selected.ordered_ids).await?;
        let entries: Vec<CatalogEntry> =
            selected.ordered_ids.iter().filter_map(|id| by_id.remove(id)).collect();
        let entry_set: HashSet<&str> = entries.iter().map(|e| e.id.as_str()).collect();
        let priority_ids: Vec<String> = selected
            .priority_ids
            .into_iter()
            .filter(|id| entry_set.contains(id.as_str()))
            .collect();
        Ok(PrioritizedCluster { entries, priority_ids })
    }

    /// Selects the next uncovered cluster together with its selection-priority order
    /// (`[seed, most_confusable, ...]`) from an already-computed [`RankedCollectionView`].
    #[cfg(test)]
    pub async fn select_uncovered_cluster_prioritized_from_ranked_view<F>(
        &self,
        ranked: &RankedCollectionView,
        filter: &ClusterSelectFilter,
        is_covered: F,
    ) -> Result<PrioritizedCluster, AppError>
    where
        F: Fn(&[CatalogEntry]) -> bool + Send + Sync,
    {
        let raw_members: Vec<CatalogEntry> = ranked.rows.iter().map(|r| r.entry.clone()).collect();
        let members = self.filter_cluster_members(raw_members, filter).await?;
        let scores: HashMap<String, Score> =
            ranked.rows.iter().map(|r| (r.entry.id.clone(), r.score)).collect();
        let seed_pool = self.resolve_cluster_seed_pool(filter).await?;
        let excluded_ids = self.resolve_cluster_excluded_ids(filter).await?;
        let all_member_ids: Vec<String> = members.iter().map(|m| m.id.clone()).collect();
        let by_id: HashMap<String, CatalogEntry> =
            members.into_iter().map(|e| (e.id.clone(), e)).collect();
        let mut acceptor = MapClusterAcceptor { by_id: &by_id, is_covered: &is_covered };
        Ok(pick_uncovered_cluster_async(
            &ClusterPickRequest {
                all_member_ids: &all_member_ids,
                scores: &scores,
                raw_max_k: filter.max_k,
                iteration: filter.iteration,
                has_focus: !filter.focus_ids.is_empty(),
                seed_pool: seed_pool.as_deref(),
                excluded_ids: &excluded_ids,
                max_covered_retries: MAX_COVERED_CLUSTER_RETRIES,
            },
            &mut acceptor,
        )
        .await?
        .unwrap_or_default())
    }

    #[cfg(test)]
    pub async fn select_next_cluster(
        &self,
        slug_or_id: &str,
        want: bool,
        filter: &ClusterSelectFilter,
    ) -> Result<(CollectionSummary, Vec<CatalogEntry>, HashMap<String, Score>), AppError> {
        self.select_next_cluster_with_retries(slug_or_id, want, filter, 0, |_| false).await
    }

    /// Selects the next k-way comparison cluster for `slug_or_id`, retrying with random
    /// seed selection if `is_covered` reports that the candidate cluster is already covered
    /// by clusters judged earlier in the current session.
    pub async fn select_next_uncovered_cluster<F>(
        &self,
        slug_or_id: &str,
        want: bool,
        base_filter: &ClusterSelectFilter,
        is_covered: F,
    ) -> Result<(CollectionSummary, Vec<CatalogEntry>, HashMap<String, Score>), AppError>
    where
        F: Fn(&[CatalogEntry]) -> bool + Send + Sync,
    {
        self.select_next_cluster_with_retries(
            slug_or_id,
            want,
            base_filter,
            MAX_COVERED_CLUSTER_RETRIES,
            is_covered,
        )
        .await
    }

    async fn select_next_cluster_with_retries<F>(
        &self,
        slug_or_id: &str,
        want: bool,
        filter: &ClusterSelectFilter,
        max_covered_retries: usize,
        is_covered: F,
    ) -> Result<(CollectionSummary, Vec<CatalogEntry>, HashMap<String, Score>), AppError>
    where
        F: Fn(&[CatalogEntry]) -> bool + Send + Sync,
    {
        let seed_pool = self.resolve_cluster_seed_pool(filter).await?;
        let has_creator_filter =
            filter.by_creator.as_deref().map(str::trim).is_some_and(|s| !s.is_empty());
        if has_creator_filter {
            return self
                .select_cluster_with_creator_filter(
                    slug_or_id,
                    want,
                    filter,
                    seed_pool.as_deref(),
                    max_covered_retries,
                    &is_covered,
                )
                .await;
        }

        // Fast path: load ONLY rankable member IDs and lazily hydrate (with per-call caching)
        // ONLY the small candidate clusters evaluated by `is_covered`.
        let mut inputs = self.repo.load_collection_rankable_ids(slug_or_id, want).await?;
        let is_priority = inputs.is_priority_scope;
        let all_member_set: HashSet<&str> = inputs.member_ids.iter().map(String::as_str).collect();

        let scope_id = is_priority.then_some(inputs.collection.id.as_str());
        let scope = self.load_scope_orderings(scope_id).await?;
        inputs.collection.comparison_count =
            count_relevant_comparisons_with_set(&all_member_set, &scope.orderings);

        let mut member_ids = inputs.member_ids;
        if !filter.focus_ids.is_empty()
            && let Some(ref focus_ids) = seed_pool
        {
            let mut existing: HashSet<String> = member_ids.iter().cloned().collect();
            for fid in focus_ids {
                if !existing.contains(fid)
                    && self
                        .repo
                        .is_entry_in_full_collection(&inputs.collection.id, is_priority, fid)
                        .await?
                    && existing.insert(fid.clone())
                {
                    member_ids.push(fid.clone());
                }
            }
        }
        if let Some(raw_parent_id) =
            filter.from_parent_id.as_deref().map(str::trim).filter(|s| !s.is_empty())
        {
            let child_ids = self.repo.load_child_entry_ids_for_parent(raw_parent_id).await?;
            member_ids.retain(|id| child_ids.contains(id));
        }
        let filtered_set: HashSet<&str> = member_ids.iter().map(String::as_str).collect();
        let compared_in_filtered: Vec<String> = scope
            .compared_ids
            .iter()
            .filter(|id| filtered_set.contains(id.as_str()))
            .cloned()
            .collect();
        let scope_scores = self.infer_scores_for_targets(&scope, &compared_in_filtered).await?;

        let excluded_ids = self.resolve_cluster_excluded_ids(filter).await?;
        let mut acceptor = LazyHydrateClusterAcceptor {
            repo: self.repo,
            cache: HashMap::new(),
            is_covered: &is_covered,
        };
        let cluster_entries = pick_uncovered_cluster_async(
            &ClusterPickRequest {
                all_member_ids: &member_ids,
                scores: &scope_scores,
                raw_max_k: filter.max_k,
                iteration: filter.iteration,
                has_focus: !filter.focus_ids.is_empty(),
                seed_pool: seed_pool.as_deref(),
                excluded_ids: &excluded_ids,
                max_covered_retries,
            },
            &mut acceptor,
        )
        .await?
        .unwrap_or_default();
        let scores: HashMap<String, Score> = member_ids
            .iter()
            .map(|id| (id.clone(), scope_scores.get(id).copied().unwrap_or_default()))
            .collect();
        Ok((inputs.collection, cluster_entries, scores))
    }

    async fn select_cluster_with_creator_filter<F>(
        &self,
        slug_or_id: &str,
        want: bool,
        filter: &ClusterSelectFilter,
        seed_pool: Option<&[String]>,
        max_covered_retries: usize,
        is_covered: &F,
    ) -> Result<(CollectionSummary, Vec<CatalogEntry>, HashMap<String, Score>), AppError>
    where
        F: Fn(&[CatalogEntry]) -> bool + Send + Sync,
    {
        let mut inputs = self.repo.load_collection_ranking_inputs(slug_or_id, want).await?;
        let is_priority = inputs.is_priority_scope;
        let all_member_ids: Vec<String> = inputs.members.iter().map(|m| m.id.clone()).collect();
        let all_member_set: HashSet<&str> = all_member_ids.iter().map(String::as_str).collect();

        let scope_id = is_priority.then_some(inputs.collection.id.as_str());
        let scope = self.load_scope_orderings(scope_id).await?;
        inputs.collection.comparison_count =
            count_relevant_comparisons_with_set(&all_member_set, &scope.orderings);

        if !filter.focus_ids.is_empty()
            && let Some(focus_ids) = seed_pool
        {
            let mut seen_missing = HashSet::new();
            let mut missing_focus = Vec::new();
            for fid in focus_ids {
                if !all_member_set.contains(fid.as_str())
                    && seen_missing.insert(fid.as_str())
                    && self
                        .repo
                        .is_entry_in_full_collection(&inputs.collection.id, is_priority, fid)
                        .await?
                {
                    missing_focus.push(fid.clone());
                }
            }
            if !missing_focus.is_empty() {
                let mut hydrated = self.repo.load_entries_by_ids(&missing_focus).await?;
                for fid in missing_focus {
                    if let Some(entry) = hydrated.remove(&fid) {
                        inputs.members.push(entry);
                    }
                }
            }
        }

        let members = self.filter_cluster_members(inputs.members, filter).await?;
        let filtered_ids: Vec<String> = members.iter().map(|m| m.id.clone()).collect();
        let filtered_set: HashSet<&str> = filtered_ids.iter().map(String::as_str).collect();
        let compared_in_filtered: Vec<String> = scope
            .compared_ids
            .iter()
            .filter(|id| filtered_set.contains(id.as_str()))
            .cloned()
            .collect();
        let scope_scores = self.infer_scores_for_targets(&scope, &compared_in_filtered).await?;
        let excluded_ids = self.resolve_cluster_excluded_ids(filter).await?;
        let by_id: HashMap<String, CatalogEntry> =
            members.into_iter().map(|e| (e.id.clone(), e)).collect();
        let mut acceptor = MapClusterAcceptor { by_id: &by_id, is_covered };
        let cluster_entries = pick_uncovered_cluster_async(
            &ClusterPickRequest {
                all_member_ids: &filtered_ids,
                scores: &scope_scores,
                raw_max_k: filter.max_k,
                iteration: filter.iteration,
                has_focus: !filter.focus_ids.is_empty(),
                seed_pool,
                excluded_ids: &excluded_ids,
                max_covered_retries,
            },
            &mut acceptor,
        )
        .await?
        .unwrap_or_default()
        .entries;
        let scores: HashMap<String, Score> = filtered_ids
            .iter()
            .map(|id| (id.clone(), scope_scores.get(id).copied().unwrap_or_default()))
            .collect();
        Ok((inputs.collection, cluster_entries, scores))
    }

    async fn filter_cluster_members(
        &self,
        mut members: Vec<CatalogEntry>,
        filter: &ClusterSelectFilter,
    ) -> Result<Vec<CatalogEntry>, AppError> {
        if let Some(creator_q) =
            filter.by_creator.as_deref().map(str::trim).filter(|s| !s.is_empty())
        {
            let needle = creator_q.to_lowercase();
            members.retain(|e| e.creators.iter().any(|c| c.to_lowercase().contains(&needle)));
        }
        if let Some(raw_parent_id) =
            filter.from_parent_id.as_deref().map(str::trim).filter(|s| !s.is_empty())
        {
            let child_ids = self.repo.load_child_entry_ids_for_parent(raw_parent_id).await?;
            members.retain(|e| child_ids.contains(&e.id));
        }
        Ok(members)
    }

    async fn resolve_cluster_excluded_ids(
        &self,
        filter: &ClusterSelectFilter,
    ) -> Result<HashSet<String>, AppError> {
        if filter.excluded_ids.is_empty() {
            return Ok(HashSet::new());
        }
        let resolved = self.repo.resolve_canonical_ids(&filter.excluded_ids).await?;
        Ok(resolved.into_iter().collect())
    }

    async fn resolve_cluster_seed_pool(
        &self,
        filter: &ClusterSelectFilter,
    ) -> Result<Option<Vec<String>>, AppError> {
        if !filter.focus_ids.is_empty() {
            return Ok(Some(self.repo.resolve_canonical_ids(&filter.focus_ids).await?));
        }
        if let Some(recent_n) = filter.recent_limit.filter(|&n| n > 0) {
            let recent_ids = self.repo.load_recent_consumed_entry_ids(recent_n).await?;
            if !recent_ids.is_empty() {
                return Ok(Some(recent_ids));
            }
        }
        Ok(None)
    }
}

enum ClusterCheckOutcome<T> {
    Accepted(T),
    TooShort,
    Covered(Vec<String>),
}

trait ClusterAcceptor: Send {
    type Output: Send;

    fn evaluate(
        &mut self,
        selected: SelectedCluster,
    ) -> impl Future<Output = Result<ClusterCheckOutcome<Self::Output>, AppError>> + Send;
}

struct IdClusterAcceptor<'a, F> {
    is_covered: &'a F,
}

impl<F> ClusterAcceptor for IdClusterAcceptor<'_, F>
where
    F: Fn(&[String]) -> bool + Send + Sync,
{
    type Output = SelectedCluster;

    fn evaluate(
        &mut self,
        selected: SelectedCluster,
    ) -> impl Future<Output = Result<ClusterCheckOutcome<Self::Output>, AppError>> + Send {
        std::future::ready(if selected.ordered_ids.len() < MIN_K {
            Ok(ClusterCheckOutcome::TooShort)
        } else if (self.is_covered)(&selected.ordered_ids) {
            Ok(ClusterCheckOutcome::Covered(selected.ordered_ids))
        } else {
            Ok(ClusterCheckOutcome::Accepted(selected))
        })
    }
}

struct MapClusterAcceptor<'a, F> {
    by_id: &'a HashMap<String, CatalogEntry>,
    is_covered: &'a F,
}

impl<F> ClusterAcceptor for MapClusterAcceptor<'_, F>
where
    F: Fn(&[CatalogEntry]) -> bool + Send + Sync,
{
    type Output = PrioritizedCluster;

    fn evaluate(
        &mut self,
        selected: SelectedCluster,
    ) -> impl Future<Output = Result<ClusterCheckOutcome<Self::Output>, AppError>> + Send {
        if selected.ordered_ids.len() < MIN_K {
            return std::future::ready(Ok(ClusterCheckOutcome::TooShort));
        }
        let entries: Vec<CatalogEntry> =
            selected.ordered_ids.iter().filter_map(|id| self.by_id.get(id).cloned()).collect();
        std::future::ready(if entries.len() < MIN_K {
            Ok(ClusterCheckOutcome::TooShort)
        } else if (self.is_covered)(&entries) {
            let ids = entries.into_iter().map(|e| e.id).collect();
            Ok(ClusterCheckOutcome::Covered(ids))
        } else {
            Ok(ClusterCheckOutcome::Accepted(PrioritizedCluster {
                entries,
                priority_ids: selected.priority_ids,
            }))
        })
    }
}

struct LazyHydrateClusterAcceptor<'a, F> {
    repo: CatalogRepo<'a>,
    cache: HashMap<String, Option<CatalogEntry>>,
    is_covered: &'a F,
}

impl<F> ClusterAcceptor for LazyHydrateClusterAcceptor<'_, F>
where
    F: Fn(&[CatalogEntry]) -> bool + Send + Sync,
{
    type Output = Vec<CatalogEntry>;

    async fn evaluate(
        &mut self,
        selected: SelectedCluster,
    ) -> Result<ClusterCheckOutcome<Self::Output>, AppError> {
        if selected.ordered_ids.len() < MIN_K {
            return Ok(ClusterCheckOutcome::TooShort);
        }
        let missing: Vec<String> = selected
            .ordered_ids
            .iter()
            .filter(|id| !self.cache.contains_key(id.as_str()))
            .cloned()
            .collect();
        if !missing.is_empty() {
            let mut loaded = self.repo.load_entries_by_ids(&missing).await?;
            for id in missing {
                let entry = loaded.remove(&id);
                self.cache.insert(id, entry);
            }
        }
        let entries: Vec<CatalogEntry> = selected
            .ordered_ids
            .iter()
            .filter_map(|id| self.cache.get(id).and_then(Option::as_ref).cloned())
            .collect();
        if entries.len() < MIN_K {
            Ok(ClusterCheckOutcome::TooShort)
        } else if (self.is_covered)(&entries) {
            let ids = entries.into_iter().map(|e| e.id).collect();
            Ok(ClusterCheckOutcome::Covered(ids))
        } else {
            Ok(ClusterCheckOutcome::Accepted(entries))
        }
    }
}

async fn pick_uncovered_cluster_async<A: ClusterAcceptor>(
    req: &ClusterPickRequest<'_>,
    acceptor: &mut A,
) -> Result<Option<A::Output>, AppError> {
    let max_k = if req.raw_max_k == 0 { MAX_K_DEFAULT } else { req.raw_max_k };
    let force_random = req.seed_pool.is_none()
        && req.iteration > 0
        && req.iteration.is_multiple_of(RANDOM_SEED_EVERY);

    let focus_set: HashSet<&str> = if req.has_focus {
        req.seed_pool.map_or_else(HashSet::new, |pool| pool.iter().map(String::as_str).collect())
    } else {
        HashSet::new()
    };

    if !req.excluded_ids.is_empty() {
        let filtered_ids: Vec<&str> = req
            .all_member_ids
            .iter()
            .map(String::as_str)
            .filter(|id| focus_set.contains(*id) || !req.excluded_ids.contains(*id))
            .collect();
        if filtered_ids.len() >= MIN_K
            && let Some(picked) = pick_uncovered_from_pool_async(
                &filtered_ids,
                req,
                max_k,
                force_random,
                &focus_set,
                acceptor,
            )
            .await?
        {
            return Ok(Some(picked));
        }
    }

    let all_refs: Vec<&str> = req.all_member_ids.iter().map(String::as_str).collect();
    pick_uncovered_from_pool_async(&all_refs, req, max_k, force_random, &focus_set, acceptor).await
}

async fn pick_uncovered_from_pool_async<A: ClusterAcceptor>(
    pool_member_ids: &[&str],
    req: &ClusterPickRequest<'_>,
    max_k: usize,
    force_random: bool,
    focus_set: &HashSet<&str>,
    acceptor: &mut A,
) -> Result<Option<A::Output>, AppError> {
    let initial = {
        let mut rng = ClusterRng::from_seed(rand::random());
        select_cluster_prioritized(
            req.scores,
            pool_member_ids,
            max_k,
            force_random,
            req.seed_pool,
            &mut rng,
        )
    };
    let mut covered_ids = match acceptor.evaluate(initial).await? {
        ClusterCheckOutcome::Accepted(out) => return Ok(Some(out)),
        ClusterCheckOutcome::TooShort => return Ok(None),
        ClusterCheckOutcome::Covered(ids) => ids,
    };

    if !focus_set.is_empty() {
        // In focused mode (especially at k = 2 or 3), a single tie or small score update can
        // leave the exact same opponent as the top confusable neighbor. Accumulate already-seen
        // colliding opponents across retries so we find an uncovered opponent instead of settling
        // prematurely.
        let mut retry_excluded: HashSet<String> = HashSet::new();
        for _ in 0..MAX_FOCUSED_COVERED_RETRIES {
            let mut added_any = false;
            for id in &covered_ids {
                if !focus_set.contains(id.as_str()) && retry_excluded.insert(id.clone()) {
                    added_any = true;
                }
            }
            if !added_any {
                break;
            }
            let remaining_ids: Vec<&str> = pool_member_ids
                .iter()
                .copied()
                .filter(|id| focus_set.contains(*id) || !retry_excluded.contains(*id))
                .collect();
            if remaining_ids.len() < MIN_K {
                break;
            }
            let cand = {
                let mut rng = ClusterRng::from_seed(rand::random());
                select_cluster_prioritized(
                    req.scores,
                    &remaining_ids,
                    max_k,
                    false,
                    req.seed_pool,
                    &mut rng,
                )
            };
            match acceptor.evaluate(cand).await? {
                ClusterCheckOutcome::Accepted(out) => return Ok(Some(out)),
                ClusterCheckOutcome::TooShort => break,
                ClusterCheckOutcome::Covered(ids) => covered_ids = ids,
            }
        }
        return Ok(None);
    }

    if req.max_covered_retries > 0 {
        for _ in 0..req.max_covered_retries {
            let cand = {
                let mut rng = ClusterRng::from_seed(rand::random());
                select_cluster_prioritized(
                    req.scores,
                    pool_member_ids,
                    max_k,
                    true,
                    req.seed_pool,
                    &mut rng,
                )
            };
            if let ClusterCheckOutcome::Accepted(out) = acceptor.evaluate(cand).await? {
                return Ok(Some(out));
            }
        }
    }

    Ok(None)
}
