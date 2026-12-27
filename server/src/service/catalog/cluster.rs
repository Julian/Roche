use std::{
    collections::{HashMap, HashSet},
    future::Future,
};

#[cfg(test)]
use super::ranking::RankedCollectionView;
use super::{
    CatalogService,
    ep_cache::ScopeOrderingsSnapshot,
    ranking::{RankedEntryRow, count_relevant_comparisons_with_set},
};
use crate::{
    db::{CatalogEntry, CatalogRepo, CollectionSummary},
    domain::{ListStatusFilter, default_list_status_filter},
    ranking::{
        ClusterRng, FocusedSessionContext, FocusedSettlementReason, MAX_K_DEFAULT,
        MIN_CONFUSABILITY, MIN_K, N_QUANTILES, RANDOM_SEED_EVERY, RankClusterRequest, Score,
        SelectedCluster, cmp_title_id_ascii, focused_safety_round_cap, rescale_to_quantiles,
        rescale_to_quantiles_with_uncompared, select_rank_cluster, sort_by_score_with_ties,
        split_compared_bands_around_zero_by, tier_label,
    },
    service::AppError,
};

const MAX_COVERED_CLUSTER_RETRIES: usize = 4;
const MAX_FOCUSED_COVERED_RETRIES: usize = 12;
const MAX_PARTIAL_SWAP_PROBES: usize = 16;
const RECENT_UNCOMPARED_LIMIT: usize = 64;

#[derive(Debug, Clone, Default)]
pub struct ClusterSelectFilter {
    pub max_k: usize,
    pub iteration: usize,
    pub round_cap: usize,
    pub force_random: bool,
    pub focus_ids: Vec<String>,
    pub excluded_ids: Vec<String>,
    pub session_faced_ids: Vec<String>,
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
    pub min_rounds: usize,
    pub round: usize,
    pub skip_count: usize,
    pub effective_k: usize,
    pub excluded_tokens: Option<&'a HashSet<String>>,
    pub session_faced_tokens: Option<&'a HashSet<String>>,
}

/// Prepared state for one interactive ranking round without hydrating unselected collection entries.
#[derive(Debug, Clone)]
pub struct RankSessionSelection {
    pub collection: CollectionSummary,
    pub is_priority_scope: bool,
    pub comparison_count: usize,
    pub total_rows: usize,
    pub compared_rows: usize,
    pub focus_row: Option<RankedEntryRow>,
    pub focus_is_compared: bool,
    pub focus_compared_rank: Option<usize>,
    pub focus_compared_tier: Option<char>,
    pub focus_missing: bool,
    pub cluster: PrioritizedCluster,
    pub skip_notice: Option<String>,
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

struct ResolvedFocusState {
    row: Option<RankedEntryRow>,
    is_compared: bool,
    compared_rank: Option<usize>,
    compared_tier: Option<char>,
    missing: bool,
}

struct FocusedPickParams<'a> {
    focus_id: &'a str,
    session_round: usize,
    round_cap: usize,
    min_rounds_before_settle: usize,
    bypass_settlement: bool,
    session_faced_ids: &'a [String],
}

struct ClusterPickRequest<'a> {
    all_member_ids: &'a [String],
    scores: &'a HashMap<String, Score>,
    orderings: &'a [Vec<Vec<String>>],
    raw_max_k: usize,
    round_index: usize,
    is_priority_scope: bool,
    force_random_seed: bool,
    is_skip: bool,
    seed_pool: Option<&'a [String]>,
    excluded_ids: &'a HashSet<String>,
    recent_uncompared_ids: &'a [String],
    focused: Option<FocusedPickParams<'a>>,
    max_covered_retries: usize,
}

struct ClusterPickResult<T> {
    cluster: Option<T>,
    used_skip_fallback: bool,
}

struct RankSessionClusterContext<'a> {
    req: &'a RankSessionRequest<'a>,
    collection: &'a CollectionSummary,
    effective_k: usize,
    effective_max_rounds: usize,
    is_priority_scope: bool,
    member_ids: &'a [String],
    compared_scores: &'a HashMap<String, Score>,
    orderings: &'a [Vec<Vec<String>>],
    focus_seed: Option<&'a str>,
}

struct SessionFocusRowContext<'a> {
    req: &'a RankSessionRequest<'a>,
    collection: &'a CollectionSummary,
    is_priority: bool,
    focus_requested: bool,
    focus_clean: Option<&'a str>,
    focus_in_col: bool,
    total_rows: usize,
    relevant_comparison_count: usize,
    scope_compared_ids: &'a [String],
    compared_member_ids: &'a [String],
    compared_scores: &'a HashMap<String, Score>,
}

struct FilteredClusterSelectionRequest<'a> {
    collection: &'a CollectionSummary,
    is_priority_scope: bool,
    member_ids: &'a [String],
    scope: &'a ScopeOrderingsSnapshot,
    filter: &'a ClusterSelectFilter,
    seed_pool: Option<&'a [String]>,
    max_covered_retries: usize,
}

#[derive(Clone, Copy)]
struct FocusedProbeConfig<'a> {
    focus_id: &'a str,
    base_excluded: &'a HashSet<String>,
    is_skip: bool,
    extending_refinement: bool,
    desired_k: usize,
}

struct FocusedPartialSwapContext<'a> {
    req: &'a ClusterPickRequest<'a>,
    focused: &'a FocusedPickParams<'a>,
    base_excluded: &'a HashSet<String>,
    max_k: usize,
    desired_k: usize,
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
        let (focus_requested, canonical_focus) = self
            .resolve_canonical_focus_and_ensure_membership(
                req,
                &inputs.collection.id,
                is_priority,
                &mut inputs.member_ids,
            )
            .await?;
        inputs.collection.member_count = inputs.member_ids.len();
        let focus_clean = canonical_focus.as_deref();
        let total_rows = inputs.member_ids.len();
        let member_set: HashSet<&str> = inputs.member_ids.iter().map(String::as_str).collect();

        let scope_id = is_priority.then_some(inputs.collection.id.as_str());
        let scope = self.load_scope_orderings(scope_id).await?;
        let relevant_comparison_count =
            count_relevant_comparisons_with_set(&member_set, &scope.orderings);
        inputs.collection.comparison_count = relevant_comparison_count;

        let (effective_k, effective_max_rounds) = resolve_session_bounds(req);
        let focus_in_col = focus_clean.is_some_and(|fid| member_set.contains(fid));
        let skip_cluster = should_skip_session_cluster(
            req,
            focus_requested && !focus_in_col,
            focus_in_col,
            effective_max_rounds,
            total_rows,
        );

        let compared_member_ids: Vec<String> = scope
            .compared_ids
            .iter()
            .filter(|id| member_set.contains(id.as_str()))
            .cloned()
            .collect();
        let compared_rows = compared_member_ids.len();
        let compared_scores = if focus_in_col || !skip_cluster {
            self.infer_scores_for_targets(&scope, &compared_member_ids).await?
        } else {
            HashMap::new()
        };

        let focus_state = self
            .resolve_session_focus_row(&SessionFocusRowContext {
                req,
                collection: &inputs.collection,
                is_priority,
                focus_requested,
                focus_clean,
                focus_in_col,
                total_rows,
                relevant_comparison_count,
                scope_compared_ids: &scope.compared_ids,
                compared_member_ids: &compared_member_ids,
                compared_scores: &compared_scores,
            })
            .await?;

        let (cluster, skip_notice) = if should_skip_session_cluster(
            req,
            focus_state.missing,
            focus_state.row.is_some(),
            effective_max_rounds,
            total_rows,
        ) {
            (PrioritizedCluster::default(), None)
        } else {
            let focus_seed =
                (!req.random && focus_state.row.is_some()).then_some(focus_clean).flatten();
            self.select_rank_session_cluster(
                &RankSessionClusterContext {
                    req,
                    collection: &inputs.collection,
                    effective_k,
                    effective_max_rounds,
                    is_priority_scope: is_priority,
                    member_ids: &inputs.member_ids,
                    compared_scores: &compared_scores,
                    orderings: &scope.orderings,
                    focus_seed,
                },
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
            compared_rows,
            focus_row: focus_state.row,
            focus_is_compared: focus_state.is_compared,
            focus_compared_rank: focus_state.compared_rank,
            focus_compared_tier: focus_state.compared_tier,
            focus_missing: focus_state.missing,
            cluster,
            skip_notice,
        })
    }

    async fn resolve_canonical_focus_and_ensure_membership(
        &self,
        req: &RankSessionRequest<'_>,
        collection_id: &str,
        is_priority: bool,
        member_ids: &mut Vec<String>,
    ) -> Result<(bool, Option<String>), AppError> {
        // Skip focus resolution entirely when `req.random` is set so `?focus=<invalid>&random=1`
        // never sets `focus_missing = true` and empties a random session.
        let raw_focus =
            if req.random { None } else { req.focus_id.map(str::trim).filter(|s| !s.is_empty()) };
        let canonical_focus = match raw_focus {
            Some(fid) => self.repo.follow_merged_id(fid).await?,
            None => None,
        };
        if let Some(ref fid) = canonical_focus {
            let missing_ids = self
                .find_missing_focus_ids_in_full_collection(
                    collection_id,
                    is_priority,
                    member_ids,
                    std::slice::from_ref(fid),
                )
                .await?;
            member_ids.extend(missing_ids);
        }
        Ok((raw_focus.is_some(), canonical_focus))
    }

    async fn resolve_session_focus_row(
        &self,
        ctx: &SessionFocusRowContext<'_>,
    ) -> Result<ResolvedFocusState, AppError> {
        if !ctx.focus_requested {
            return Ok(ResolvedFocusState {
                row: None,
                is_compared: false,
                compared_rank: None,
                compared_tier: None,
                missing: false,
            });
        }
        let Some(fid) = ctx.focus_clean.filter(|_| ctx.focus_in_col) else {
            return Ok(ResolvedFocusState {
                row: None,
                is_compared: false,
                compared_rank: None,
                compared_tier: None,
                missing: true,
            });
        };

        let manual_col_id = (!ctx.collection.is_dynamic()).then_some(ctx.collection.id.as_str());
        let default_status = default_list_status_filter(
            ctx.collection.role,
            ctx.collection.rule_json.as_deref(),
            ctx.collection.has_generator,
        );
        let engaged_ids: &[String] =
            if default_status == ListStatusFilter::Engaged { ctx.scope_compared_ids } else { &[] };
        self.compute_focus_ranked_row(&FocusRankContext {
            slug_or_id: ctx.req.slug_or_id,
            want: ctx.req.want,
            default_status,
            engaged_compared_ids: engaged_ids,
            manual_col_id,
            focus_id: fid,
            is_priority: ctx.is_priority,
            total_rows: ctx.total_rows,
            relevant_comparison_count: ctx.relevant_comparison_count,
            compared_member_ids: ctx.compared_member_ids,
            compared_scores: ctx.compared_scores,
        })
        .await
    }

    async fn select_rank_session_cluster<F, T>(
        &self,
        ctx: &RankSessionClusterContext<'_>,
        token_of: T,
        is_covered: F,
    ) -> Result<(PrioritizedCluster, Option<String>), AppError>
    where
        F: Fn(&[String]) -> bool + Send + Sync,
        T: for<'s> Fn(&'s str) -> &'s str + Sync,
    {
        let req = ctx.req;
        let excluded_ids: HashSet<String> = match req.excluded_tokens {
            Some(tokens) if !tokens.is_empty() => {
                ctx.member_ids.iter().filter(|id| tokens.contains(token_of(id))).cloned().collect()
            }
            _ => HashSet::new(),
        };
        let session_faced_ids: Vec<String> = match (ctx.focus_seed, req.session_faced_tokens) {
            (Some(focus_id), Some(tokens)) if !tokens.is_empty() => ctx
                .member_ids
                .iter()
                .filter(|id| id.as_str() != focus_id && tokens.contains(token_of(id)))
                .cloned()
                .collect(),
            _ => Vec::new(),
        };
        let recent_uncompared_ids = if ctx.focus_seed.is_none() && !ctx.is_priority_scope {
            self.repo
                .load_recent_consumed_entry_ids_for_collection(
                    &ctx.collection.id,
                    ctx.collection.rule_json.as_deref(),
                    RECENT_UNCOMPARED_LIMIT,
                )
                .await?
        } else {
            Vec::new()
        };
        let round_index = if req.random {
            RANDOM_SEED_EVERY.saturating_add(req.skip_count)
        } else {
            req.round.saturating_add(req.skip_count)
        };
        let focused = ctx.focus_seed.map(|focus_id| FocusedPickParams {
            focus_id,
            session_round: req.round,
            round_cap: ctx.effective_max_rounds,
            min_rounds_before_settle: req.min_rounds,
            bypass_settlement: req.skip_count > 0,
            session_faced_ids: &session_faced_ids,
        });
        let mut acceptor = IdClusterAcceptor { is_covered: &is_covered };
        let pick_res = pick_uncovered_cluster_async(
            &ClusterPickRequest {
                all_member_ids: ctx.member_ids,
                scores: ctx.compared_scores,
                orderings: ctx.orderings,
                raw_max_k: ctx.effective_k,
                round_index,
                is_priority_scope: ctx.is_priority_scope,
                force_random_seed: req.random || req.skip_count > 0,
                is_skip: req.skip_count > 0,
                seed_pool: None,
                excluded_ids: &excluded_ids,
                recent_uncompared_ids: &recent_uncompared_ids,
                focused,
                max_covered_retries: MAX_COVERED_CLUSTER_RETRIES,
            },
            &mut acceptor,
        )
        .await?;
        let selected = pick_res.cluster.unwrap_or(SelectedCluster {
            ordered_ids: Vec::new(),
            priority_ids: Vec::new(),
            settlement_reason: None,
        });
        let cluster = self.materialize_prioritized_cluster(selected).await?;
        let skip_notice =
            (pick_res.used_skip_fallback && cluster.entries.len() >= MIN_K).then(|| {
                build_skip_notice(
                    ctx.member_ids.len(),
                    cluster.entries.len(),
                    ctx.effective_k,
                    excluded_ids.len(),
                )
            });
        Ok((cluster, skip_notice))
    }

    async fn compute_focus_ranked_row(
        &self,
        ctx: &FocusRankContext<'_>,
    ) -> Result<ResolvedFocusState, AppError> {
        let focus_loaded = self.repo.load_entries_by_ids(&[ctx.focus_id.to_owned()]).await?;
        let Some(focus_entry) = focus_loaded.into_values().next() else {
            return Ok(ResolvedFocusState {
                row: None,
                is_compared: false,
                compared_rank: None,
                compared_tier: None,
                missing: true,
            });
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

        let (focus_is_compared, focus_compared_rank, focus_compared_tier) =
            compute_focus_compared_stats(
                ctx.focus_id,
                ctx.is_priority,
                ctx.relevant_comparison_count,
                &mut compared_id_titles,
                &full_compared_scores,
            );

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

        let rank = self
            .compute_focus_overall_rank(
                ctx,
                &focus_entry.title,
                compared_id_titles,
                &full_compared_scores,
                uncompared_count,
            )
            .await?;

        Ok(ResolvedFocusState {
            row: Some(RankedEntryRow {
                rank,
                entry: focus_entry,
                score,
                tier,
                bar_pct,
                added_at,
                is_unranked: false,
            }),
            is_compared: focus_is_compared,
            compared_rank: focus_compared_rank,
            compared_tier: focus_compared_tier,
            missing: false,
        })
    }

    async fn compute_focus_overall_rank(
        &self,
        ctx: &FocusRankContext<'_>,
        focus_title: &str,
        compared_id_titles: Vec<(String, String)>,
        full_compared_scores: &HashMap<String, Score>,
        uncompared_count: usize,
    ) -> Result<usize, AppError> {
        let bands = split_compared_bands_around_zero_by(
            compared_id_titles,
            full_compared_scores,
            uncompared_count > 0,
            |(id, _)| id.as_str(),
            |(_, title)| title.as_str(),
        );
        let zero_band_total = ctx.total_rows.saturating_sub(bands.above.len() + bands.below.len());
        if let Some(idx) = bands.above.iter().position(|(id, _)| id == ctx.focus_id) {
            return Ok(idx + 1);
        }
        if let Some(idx) = bands.below.iter().position(|(id, _)| id == ctx.focus_id) {
            return Ok(bands.above.len() + zero_band_total + idx + 1);
        }
        let all_before = self
            .repo
            .count_collection_entries_alpha_before(
                ctx.slug_or_id,
                ctx.want,
                ctx.default_status,
                ctx.engaged_compared_ids,
                focus_title,
                ctx.focus_id,
            )
            .await?;
        let non_zero_before = bands
            .above
            .iter()
            .chain(bands.below.iter())
            .filter(|(id, title)| cmp_title_id_ascii(title, id, focus_title, ctx.focus_id).is_lt())
            .count();
        Ok((bands.above.len() + all_before.saturating_sub(non_zero_before) + 1)
            .clamp(1, ctx.total_rows.max(1)))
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

    async fn find_missing_focus_ids_in_full_collection(
        &self,
        collection_id: &str,
        is_priority: bool,
        existing_member_ids: &[String],
        candidate_focus_ids: &[String],
    ) -> Result<Vec<String>, AppError> {
        let existing: HashSet<&str> = existing_member_ids.iter().map(String::as_str).collect();
        let mut seen = HashSet::new();
        let mut missing = Vec::new();
        for fid in candidate_focus_ids {
            if !existing.contains(fid.as_str())
                && seen.insert(fid.as_str())
                && self.repo.is_entry_in_full_collection(collection_id, is_priority, fid).await?
            {
                missing.push(fid.clone());
            }
        }
        Ok(missing)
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
        let scope_id = ranked.is_priority_scope.then_some(ranked.collection.id.as_str());
        let scope = self.load_scope_orderings(scope_id).await?;
        let seed_pool = self.resolve_cluster_seed_pool(filter, &ranked.collection).await?;
        let excluded_ids = self.resolve_cluster_excluded_ids(filter).await?;
        let session_faced_ids = self.resolve_cluster_session_faced_ids(filter).await?;
        let recent_uncompared_ids = self
            .load_filter_recent_uncompared(
                filter,
                &ranked.collection,
                ranked.is_priority_scope,
                seed_pool.is_some(),
            )
            .await?;
        let (focused, unfocused_seed_pool) =
            split_filter_focus_and_seed_pool(filter, seed_pool.as_deref(), &session_faced_ids);
        let all_member_ids: Vec<String> = members.iter().map(|m| m.id.clone()).collect();
        let by_id: HashMap<String, CatalogEntry> =
            members.into_iter().map(|e| (e.id.clone(), e)).collect();
        let mut acceptor = MapClusterAcceptor { by_id: &by_id, is_covered: &is_covered };
        Ok(pick_uncovered_cluster_async(
            &ClusterPickRequest {
                all_member_ids: &all_member_ids,
                scores: &scores,
                orderings: &scope.orderings,
                raw_max_k: filter.max_k,
                round_index: filter.iteration,
                is_priority_scope: ranked.is_priority_scope,
                force_random_seed: filter.force_random,
                is_skip: filter.force_random,
                seed_pool: unfocused_seed_pool,
                excluded_ids: &excluded_ids,
                recent_uncompared_ids: &recent_uncompared_ids,
                focused,
                max_covered_retries: MAX_COVERED_CLUSTER_RETRIES,
            },
            &mut acceptor,
        )
        .await?
        .cluster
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
        let has_creator_filter =
            filter.by_creator.as_deref().map(str::trim).is_some_and(|s| !s.is_empty());
        if has_creator_filter {
            return self
                .select_cluster_with_creator_filter(
                    slug_or_id,
                    want,
                    filter,
                    max_covered_retries,
                    &is_covered,
                )
                .await;
        }

        // Fast path: load ONLY rankable member IDs and lazily hydrate (with per-call caching)
        // ONLY the small candidate clusters evaluated by `is_covered`.
        let mut inputs = self.repo.load_collection_rankable_ids(slug_or_id, want).await?;
        let is_priority = inputs.is_priority_scope;

        let seed_pool = self.resolve_cluster_seed_pool(filter, &inputs.collection).await?;
        let mut member_ids = inputs.member_ids;
        if !filter.focus_ids.is_empty()
            && let Some(ref focus_ids) = seed_pool
        {
            let missing_ids = self
                .find_missing_focus_ids_in_full_collection(
                    &inputs.collection.id,
                    is_priority,
                    &member_ids,
                    focus_ids,
                )
                .await?;
            member_ids.extend(missing_ids);
        }
        inputs.collection.member_count = member_ids.len();
        let all_member_set: HashSet<&str> = member_ids.iter().map(String::as_str).collect();

        let scope_id = is_priority.then_some(inputs.collection.id.as_str());
        let scope = self.load_scope_orderings(scope_id).await?;
        inputs.collection.comparison_count =
            count_relevant_comparisons_with_set(&all_member_set, &scope.orderings);

        if let Some(raw_parent_id) =
            filter.from_parent_id.as_deref().map(str::trim).filter(|s| !s.is_empty())
        {
            let child_ids = self.repo.load_child_entry_ids_for_parent(raw_parent_id).await?;
            member_ids.retain(|id| child_ids.contains(id));
        }

        let mut acceptor = LazyHydrateClusterAcceptor {
            repo: self.repo,
            cache: HashMap::new(),
            is_covered: &is_covered,
        };
        let (cluster_entries, scores) = self
            .run_filtered_cluster_selection(
                &FilteredClusterSelectionRequest {
                    collection: &inputs.collection,
                    is_priority_scope: is_priority,
                    member_ids: &member_ids,
                    scope: &scope,
                    filter,
                    seed_pool: seed_pool.as_deref(),
                    max_covered_retries,
                },
                &mut acceptor,
            )
            .await?;
        Ok((inputs.collection, cluster_entries.unwrap_or_default(), scores))
    }

    async fn select_cluster_with_creator_filter<F>(
        &self,
        slug_or_id: &str,
        want: bool,
        filter: &ClusterSelectFilter,
        max_covered_retries: usize,
        is_covered: &F,
    ) -> Result<(CollectionSummary, Vec<CatalogEntry>, HashMap<String, Score>), AppError>
    where
        F: Fn(&[CatalogEntry]) -> bool + Send + Sync,
    {
        let mut inputs = self.repo.load_collection_ranking_inputs(slug_or_id, want).await?;
        let is_priority = inputs.is_priority_scope;

        let seed_pool = self.resolve_cluster_seed_pool(filter, &inputs.collection).await?;
        if !filter.focus_ids.is_empty()
            && let Some(ref focus_ids) = seed_pool
        {
            let existing_member_ids: Vec<String> =
                inputs.members.iter().map(|m| m.id.clone()).collect();
            let missing_focus = self
                .find_missing_focus_ids_in_full_collection(
                    &inputs.collection.id,
                    is_priority,
                    &existing_member_ids,
                    focus_ids,
                )
                .await?;
            if !missing_focus.is_empty() {
                let mut hydrated = self.repo.load_entries_by_ids(&missing_focus).await?;
                for fid in missing_focus {
                    if let Some(entry) = hydrated.remove(&fid) {
                        inputs.members.push(entry);
                    }
                }
            }
        }
        inputs.collection.member_count = inputs.members.len();
        let all_member_set: HashSet<&str> = inputs.members.iter().map(|m| m.id.as_str()).collect();

        let scope_id = is_priority.then_some(inputs.collection.id.as_str());
        let scope = self.load_scope_orderings(scope_id).await?;
        inputs.collection.comparison_count =
            count_relevant_comparisons_with_set(&all_member_set, &scope.orderings);

        let members = self.filter_cluster_members(inputs.members, filter).await?;
        let filtered_ids: Vec<String> = members.iter().map(|m| m.id.clone()).collect();
        let by_id: HashMap<String, CatalogEntry> =
            members.into_iter().map(|e| (e.id.clone(), e)).collect();
        let mut acceptor = MapClusterAcceptor { by_id: &by_id, is_covered };
        let (picked, scores) = self
            .run_filtered_cluster_selection(
                &FilteredClusterSelectionRequest {
                    collection: &inputs.collection,
                    is_priority_scope: is_priority,
                    member_ids: &filtered_ids,
                    scope: &scope,
                    filter,
                    seed_pool: seed_pool.as_deref(),
                    max_covered_retries,
                },
                &mut acceptor,
            )
            .await?;
        Ok((inputs.collection, picked.unwrap_or_default().entries, scores))
    }

    async fn run_filtered_cluster_selection<A: ClusterAcceptor>(
        &self,
        req: &FilteredClusterSelectionRequest<'_>,
        acceptor: &mut A,
    ) -> Result<(Option<A::Output>, HashMap<String, Score>), AppError> {
        let filtered_set: HashSet<&str> = req.member_ids.iter().map(String::as_str).collect();
        let compared_in_filtered: Vec<String> = req
            .scope
            .compared_ids
            .iter()
            .filter(|id| filtered_set.contains(id.as_str()))
            .cloned()
            .collect();
        let scope_scores = self.infer_scores_for_targets(req.scope, &compared_in_filtered).await?;
        let excluded_ids = self.resolve_cluster_excluded_ids(req.filter).await?;
        let session_faced_ids = self.resolve_cluster_session_faced_ids(req.filter).await?;
        let recent_uncompared_ids = self
            .load_filter_recent_uncompared(
                req.filter,
                req.collection,
                req.is_priority_scope,
                req.seed_pool.is_some(),
            )
            .await?;
        let (focused, unfocused_seed_pool) =
            split_filter_focus_and_seed_pool(req.filter, req.seed_pool, &session_faced_ids);
        let picked = pick_uncovered_cluster_async(
            &ClusterPickRequest {
                all_member_ids: req.member_ids,
                scores: &scope_scores,
                orderings: &req.scope.orderings,
                raw_max_k: req.filter.max_k,
                round_index: req.filter.iteration,
                is_priority_scope: req.is_priority_scope,
                force_random_seed: req.filter.force_random,
                is_skip: req.filter.force_random,
                seed_pool: unfocused_seed_pool,
                excluded_ids: &excluded_ids,
                recent_uncompared_ids: &recent_uncompared_ids,
                focused,
                max_covered_retries: req.max_covered_retries,
            },
            acceptor,
        )
        .await?
        .cluster;
        let scores: HashMap<String, Score> = req
            .member_ids
            .iter()
            .map(|id| (id.clone(), scope_scores.get(id).copied().unwrap_or_default()))
            .collect();
        Ok((picked, scores))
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

    async fn resolve_cluster_session_faced_ids(
        &self,
        filter: &ClusterSelectFilter,
    ) -> Result<Vec<String>, AppError> {
        if filter.session_faced_ids.is_empty() {
            return Ok(Vec::new());
        }
        Ok(self.repo.resolve_canonical_ids(&filter.session_faced_ids).await?)
    }

    async fn resolve_cluster_seed_pool(
        &self,
        filter: &ClusterSelectFilter,
        collection: &CollectionSummary,
    ) -> Result<Option<Vec<String>>, AppError> {
        if !filter.focus_ids.is_empty() {
            return Ok(Some(self.repo.resolve_canonical_ids(&filter.focus_ids).await?));
        }
        if let Some(recent_n) = filter.recent_limit.filter(|&n| n > 0) {
            let recent_ids = self
                .repo
                .load_recent_consumed_entry_ids_for_collection(
                    &collection.id,
                    collection.rule_json.as_deref(),
                    recent_n,
                )
                .await?;
            if !recent_ids.is_empty() {
                return Ok(Some(recent_ids));
            }
        }
        Ok(None)
    }

    async fn load_filter_recent_uncompared(
        &self,
        filter: &ClusterSelectFilter,
        collection: &CollectionSummary,
        is_priority_scope: bool,
        has_seed_pool: bool,
    ) -> Result<Vec<String>, AppError> {
        if filter.focus_ids.is_empty() && !is_priority_scope && !has_seed_pool {
            Ok(self
                .repo
                .load_recent_consumed_entry_ids_for_collection(
                    &collection.id,
                    collection.rule_json.as_deref(),
                    RECENT_UNCOMPARED_LIMIT,
                )
                .await?)
        } else {
            Ok(Vec::new())
        }
    }
}

const fn resolve_session_bounds(req: &RankSessionRequest<'_>) -> (usize, usize) {
    let effective_k = if req.effective_k == 0 {
        MAX_K_DEFAULT
    } else if req.effective_k < MIN_K {
        MIN_K
    } else {
        req.effective_k
    };
    let effective_max_rounds =
        if req.max_rounds == 0 { focused_safety_round_cap(effective_k) } else { req.max_rounds };
    (effective_k, effective_max_rounds)
}

const fn should_skip_session_cluster(
    req: &RankSessionRequest<'_>,
    focus_missing: bool,
    has_focus: bool,
    effective_max_rounds: usize,
    total_rows: usize,
) -> bool {
    req.done
        || focus_missing
        || (!req.random && has_focus && req.skip_count == 0 && req.round >= effective_max_rounds)
        || total_rows < MIN_K
}

fn compute_focus_compared_stats(
    focus_id: &str,
    is_priority: bool,
    relevant_comparison_count: usize,
    compared_id_titles: &mut [(String, String)],
    full_compared_scores: &HashMap<String, Score>,
) -> (bool, Option<usize>, Option<char>) {
    let focus_is_compared = full_compared_scores.contains_key(focus_id);
    let focus_compared_rank = if focus_is_compared {
        sort_by_score_with_ties(
            compared_id_titles,
            full_compared_scores,
            |(id, _)| id.as_str(),
            |(id_a, title_a), (id_b, title_b)| cmp_title_id_ascii(title_a, id_a, title_b, id_b),
        );
        compared_id_titles.iter().position(|(id, _)| id == focus_id).map(|idx| idx + 1)
    } else {
        None
    };
    let focus_compared_tier = if !is_priority && relevant_comparison_count > 0 && focus_is_compared
    {
        rescale_to_quantiles(full_compared_scores, N_QUANTILES)
            .get(focus_id)
            .copied()
            .map(tier_label)
    } else {
        None
    };
    (focus_is_compared, focus_compared_rank, focus_compared_tier)
}

fn build_skip_notice(
    total_rows: usize,
    cluster_len: usize,
    effective_k: usize,
    excluded_count: usize,
) -> String {
    let has_excluded = excluded_count > 0;
    let all_accounted_for =
        total_rows <= effective_k || total_rows <= cluster_len.saturating_add(excluded_count);
    if cluster_len > MIN_K && all_accounted_for && !has_excluded {
        "All items are shown — lower Compare size to swap items".to_owned()
    } else if cluster_len > MIN_K && all_accounted_for && has_excluded {
        "No other items available — lower Compare size or restore excluded items".to_owned()
    } else if all_accounted_for && has_excluded {
        "No other items available — restore excluded items to swap".to_owned()
    } else {
        "No other combinations to compare right now".to_owned()
    }
}

const fn split_filter_focus_and_seed_pool<'a>(
    filter: &ClusterSelectFilter,
    seed_pool: Option<&'a [String]>,
    session_faced_ids: &'a [String],
) -> (Option<FocusedPickParams<'a>>, Option<&'a [String]>) {
    if !filter.focus_ids.is_empty()
        && let Some([single_focus]) = seed_pool
    {
        return (
            Some(FocusedPickParams {
                focus_id: single_focus.as_str(),
                session_round: filter.iteration,
                round_cap: filter.round_cap,
                min_rounds_before_settle: 0,
                bypass_settlement: filter.force_random,
                session_faced_ids,
            }),
            None,
        );
    }
    (None, seed_pool)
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

    fn accept_fallback(
        &mut self,
        selected: SelectedCluster,
    ) -> impl Future<Output = Result<Option<Self::Output>, AppError>> + Send;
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

    fn accept_fallback(
        &mut self,
        selected: SelectedCluster,
    ) -> impl Future<Output = Result<Option<Self::Output>, AppError>> + Send {
        std::future::ready(Ok((selected.ordered_ids.len() >= MIN_K).then_some(selected)))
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

    fn accept_fallback(
        &mut self,
        selected: SelectedCluster,
    ) -> impl Future<Output = Result<Option<Self::Output>, AppError>> + Send {
        if selected.ordered_ids.len() < MIN_K {
            return std::future::ready(Ok(None));
        }
        let entries: Vec<CatalogEntry> =
            selected.ordered_ids.iter().filter_map(|id| self.by_id.get(id).cloned()).collect();
        std::future::ready(Ok((entries.len() >= MIN_K)
            .then_some(PrioritizedCluster { entries, priority_ids: selected.priority_ids })))
    }
}

struct LazyHydrateClusterAcceptor<'a, F> {
    repo: CatalogRepo<'a>,
    cache: HashMap<String, Option<CatalogEntry>>,
    is_covered: &'a F,
}

impl<F> LazyHydrateClusterAcceptor<'_, F>
where
    F: Fn(&[CatalogEntry]) -> bool + Send + Sync,
{
    async fn hydrate_ordered_ids(
        &mut self,
        ordered_ids: &[String],
    ) -> Result<Vec<CatalogEntry>, AppError> {
        let missing: Vec<String> = ordered_ids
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
        Ok(ordered_ids
            .iter()
            .filter_map(|id| self.cache.get(id).and_then(Option::as_ref).cloned())
            .collect())
    }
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
        let entries = self.hydrate_ordered_ids(&selected.ordered_ids).await?;
        if entries.len() < MIN_K {
            Ok(ClusterCheckOutcome::TooShort)
        } else if (self.is_covered)(&entries) {
            let ids = entries.into_iter().map(|e| e.id).collect();
            Ok(ClusterCheckOutcome::Covered(ids))
        } else {
            Ok(ClusterCheckOutcome::Accepted(entries))
        }
    }

    async fn accept_fallback(
        &mut self,
        selected: SelectedCluster,
    ) -> Result<Option<Self::Output>, AppError> {
        if selected.ordered_ids.len() < MIN_K {
            return Ok(None);
        }
        let entries = self.hydrate_ordered_ids(&selected.ordered_ids).await?;
        Ok((entries.len() >= MIN_K).then_some(entries))
    }
}

enum FocusedAttemptOutcome<T> {
    Accepted(T),
    Settled(FocusedSettlementReason),
    Exhausted(Option<SelectedCluster>),
}

enum UnfocusedAttemptOutcome<T> {
    Accepted(T),
    Exhausted(Option<SelectedCluster>),
}

fn build_focused_cluster_req(
    req: &ClusterPickRequest<'_>,
    focused: &FocusedPickParams<'_>,
    base_excluded: &HashSet<String>,
    max_k: usize,
) -> RankClusterRequest {
    RankClusterRequest {
        item_ids: req.all_member_ids.to_vec(),
        scores: req.scores.clone(),
        orderings: req.orderings.to_vec(),
        max_k,
        round_index: req.round_index,
        is_priority_scope: req.is_priority_scope,
        force_random_seed: false,
        unrestricted_random_seed: false,
        min_confusability: MIN_CONFUSABILITY,
        seed_pool: None,
        excluded_ids: base_excluded
            .iter()
            .filter(|id| id.as_str() != focused.focus_id)
            .cloned()
            .collect(),
        recent_uncompared_ids: Vec::new(),
        focused: Some(FocusedSessionContext {
            focus_id: focused.focus_id.to_owned(),
            session_round: focused.session_round,
            round_cap: focused.round_cap,
            min_rounds_before_settle: focused.min_rounds_before_settle,
            bypass_settlement: focused.bypass_settlement,
            session_faced_ids: focused.session_faced_ids.to_vec(),
        }),
    }
}

fn build_unfocused_cluster_req(
    req: &ClusterPickRequest<'_>,
    base_excluded: &HashSet<String>,
    max_k: usize,
) -> RankClusterRequest {
    RankClusterRequest {
        item_ids: req.all_member_ids.to_vec(),
        scores: req.scores.clone(),
        orderings: req.orderings.to_vec(),
        max_k,
        round_index: req.round_index,
        is_priority_scope: req.is_priority_scope,
        force_random_seed: req.force_random_seed,
        unrestricted_random_seed: false,
        min_confusability: MIN_CONFUSABILITY,
        seed_pool: req.seed_pool.map(<[String]>::to_vec),
        excluded_ids: base_excluded.iter().cloned().collect(),
        recent_uncompared_ids: req.recent_uncompared_ids.to_vec(),
        focused: None,
    }
}

async fn pick_uncovered_cluster_async<A: ClusterAcceptor>(
    req: &ClusterPickRequest<'_>,
    acceptor: &mut A,
) -> Result<ClusterPickResult<A::Output>, AppError> {
    let max_k = if req.raw_max_k == 0 { MAX_K_DEFAULT } else { req.raw_max_k.max(MIN_K) };

    if let Some(ref focused) = req.focused {
        return pick_focused_with_fallback_async(req, focused, max_k, acceptor).await;
    }

    pick_unfocused_with_fallback_async(req, max_k, acceptor).await
}

async fn pick_focused_with_fallback_async<A: ClusterAcceptor>(
    req: &ClusterPickRequest<'_>,
    focused: &FocusedPickParams<'_>,
    max_k: usize,
    acceptor: &mut A,
) -> Result<ClusterPickResult<A::Output>, AppError> {
    let mut best_fallback: Option<SelectedCluster> = None;
    if !req.excluded_ids.is_empty() {
        match pick_uncovered_focused_async(req, focused, req.excluded_ids, max_k, acceptor).await? {
            FocusedAttemptOutcome::Accepted(out) => {
                return Ok(ClusterPickResult { cluster: Some(out), used_skip_fallback: false });
            }
            FocusedAttemptOutcome::Settled(reason)
                if reason != FocusedSettlementReason::InsufficientItems
                    && !focused.bypass_settlement =>
            {
                return Ok(ClusterPickResult { cluster: None, used_skip_fallback: false });
            }
            FocusedAttemptOutcome::Exhausted(fb) => {
                if best_fallback.is_none() {
                    best_fallback = fb;
                }
            }
            FocusedAttemptOutcome::Settled(_) => {}
        }
    }

    let empty = HashSet::new();
    match pick_uncovered_focused_async(req, focused, &empty, max_k, acceptor).await? {
        FocusedAttemptOutcome::Accepted(out) => {
            Ok(ClusterPickResult { cluster: Some(out), used_skip_fallback: false })
        }
        FocusedAttemptOutcome::Settled(_) => {
            Ok(ClusterPickResult { cluster: None, used_skip_fallback: false })
        }
        FocusedAttemptOutcome::Exhausted(fb) => {
            let allow_covered_fallback =
                req.is_skip || focused.session_round < focused.min_rounds_before_settle;
            if !allow_covered_fallback {
                return Ok(ClusterPickResult { cluster: None, used_skip_fallback: false });
            }
            let fallback_sel = best_fallback.or(fb).unwrap_or_else(|| {
                let mut fallback_req = build_focused_cluster_req(req, focused, &empty, max_k);
                fallback_req.min_confusability = 0.0;
                if let Some(ctx) = fallback_req.focused.as_mut() {
                    ctx.bypass_settlement = true;
                    ctx.session_round = 0;
                    ctx.session_faced_ids.clear();
                }
                let mut rng = ClusterRng::from_seed(rand::random());
                select_rank_cluster(&fallback_req, &mut rng)
            });
            let cluster = acceptor.accept_fallback(fallback_sel).await?;
            Ok(ClusterPickResult { used_skip_fallback: req.is_skip && cluster.is_some(), cluster })
        }
    }
}

async fn pick_unfocused_with_fallback_async<A: ClusterAcceptor>(
    req: &ClusterPickRequest<'_>,
    max_k: usize,
    acceptor: &mut A,
) -> Result<ClusterPickResult<A::Output>, AppError> {
    let mut best_fallback: Option<SelectedCluster> = None;
    if !req.excluded_ids.is_empty() {
        match pick_uncovered_unfocused_async(req, req.excluded_ids, max_k, acceptor).await? {
            UnfocusedAttemptOutcome::Accepted(out) => {
                return Ok(ClusterPickResult { cluster: Some(out), used_skip_fallback: false });
            }
            UnfocusedAttemptOutcome::Exhausted(fb) => {
                best_fallback = fb;
            }
        }
    }

    let empty = HashSet::new();
    match pick_uncovered_unfocused_async(req, &empty, max_k, acceptor).await? {
        UnfocusedAttemptOutcome::Accepted(out) => {
            Ok(ClusterPickResult { cluster: Some(out), used_skip_fallback: false })
        }
        UnfocusedAttemptOutcome::Exhausted(fb) => {
            if !req.is_skip {
                return Ok(ClusterPickResult { cluster: None, used_skip_fallback: false });
            }
            let fallback_sel = best_fallback.or(fb).unwrap_or_else(|| {
                let mut fallback_req = build_unfocused_cluster_req(req, &empty, max_k);
                fallback_req.force_random_seed = true;
                fallback_req.unrestricted_random_seed = true;
                fallback_req.min_confusability = 0.0;
                let mut rng = ClusterRng::from_seed(rand::random());
                select_rank_cluster(&fallback_req, &mut rng)
            });
            let cluster = acceptor.accept_fallback(fallback_sel).await?;
            Ok(ClusterPickResult { used_skip_fallback: cluster.is_some(), cluster })
        }
    }
}

struct ProbeState<T> {
    best_covered: Option<SelectedCluster>,
    short_uncovered: Option<T>,
    covered_ids: Vec<String>,
}

impl<T> Default for ProbeState<T> {
    fn default() -> Self {
        Self { best_covered: None, short_uncovered: None, covered_ids: Vec::new() }
    }
}

impl<T> ProbeState<T> {
    fn record_covered(&mut self, cand: SelectedCluster, ids: Vec<String>) {
        if self
            .best_covered
            .as_ref()
            .is_none_or(|prev| cand.ordered_ids.len() > prev.ordered_ids.len())
        {
            self.best_covered = Some(cand);
            self.covered_ids = ids;
        } else if self.covered_ids.is_empty() {
            self.covered_ids = ids;
        }
    }
}

async fn pick_uncovered_focused_async<A: ClusterAcceptor>(
    req: &ClusterPickRequest<'_>,
    focused: &FocusedPickParams<'_>,
    base_excluded: &HashSet<String>,
    max_k: usize,
    acceptor: &mut A,
) -> Result<FocusedAttemptOutcome<A::Output>, AppError> {
    let eligible_len = req
        .all_member_ids
        .iter()
        .filter(|id| id.as_str() == focused.focus_id || !base_excluded.contains(id.as_str()))
        .count();
    let desired_k = max_k.min(eligible_len);
    let extending_refinement =
        focused.bypass_settlement || focused.session_round < focused.min_rounds_before_settle;
    let mut state = ProbeState::default();
    let probe_cfg = FocusedProbeConfig {
        focus_id: focused.focus_id,
        base_excluded,
        is_skip: req.is_skip,
        extending_refinement,
        desired_k,
    };

    // Pass 1: standard focused selection (respecting `MIN_CONFUSABILITY` and `session_faced_ids`).
    let mut cluster_req = build_focused_cluster_req(req, focused, base_excluded, max_k);
    if let Some(outcome) =
        probe_focused_full_swap_pass_async(&mut cluster_req, probe_cfg, &mut state, acceptor)
            .await?
    {
        return Ok(outcome);
    }

    // Pass 2 (Skip only): relax `min_confusability` to 0.0 while STILL avoiding all
    // `session_faced_ids` before falling back to partial-swap.
    if req.is_skip {
        let mut relaxed_req = build_focused_cluster_req(req, focused, base_excluded, max_k);
        relaxed_req.min_confusability = 0.0;
        if let Some(ctx) = relaxed_req.focused.as_mut() {
            ctx.bypass_settlement = true;
        }
        let relaxed_cfg =
            FocusedProbeConfig { is_skip: true, extending_refinement: true, ..probe_cfg };
        if let Some(FocusedAttemptOutcome::Accepted(out)) =
            probe_focused_full_swap_pass_async(&mut relaxed_req, relaxed_cfg, &mut state, acceptor)
                .await?
        {
            return Ok(FocusedAttemptOutcome::Accepted(out));
        }

        // Pass 3 (Skip only): partial-swap dropping one skipped opponent at a time so near-small
        // lists (e.g. 6 items at k=5) stay at full width instead of shrinking to 2.
        if let Some(out) = pick_focused_partial_swap_async(
            &FocusedPartialSwapContext { req, focused, base_excluded, max_k, desired_k },
            &mut state,
            acceptor,
        )
        .await?
        {
            return Ok(FocusedAttemptOutcome::Accepted(out));
        }
    }

    Ok(FocusedAttemptOutcome::Exhausted(state.best_covered))
}

async fn probe_focused_full_swap_pass_async<A: ClusterAcceptor>(
    cluster_req: &mut RankClusterRequest,
    cfg: FocusedProbeConfig<'_>,
    state: &mut ProbeState<A::Output>,
    acceptor: &mut A,
) -> Result<Option<FocusedAttemptOutcome<A::Output>>, AppError> {
    let initial = {
        let mut rng = ClusterRng::from_seed(rand::random());
        select_rank_cluster(cluster_req, &mut rng)
    };
    if let Some(reason) = initial.settlement_reason
        && initial.ordered_ids.len() < MIN_K
    {
        return Ok(Some(FocusedAttemptOutcome::Settled(reason)));
    }

    let initial_len = initial.ordered_ids.len();
    let initial_backup = initial.clone();
    let pass_covered_ids = match acceptor.evaluate(initial).await? {
        ClusterCheckOutcome::Accepted(out) => {
            if cfg.is_skip && initial_len < cfg.desired_k && cfg.desired_k > MIN_K {
                if state.short_uncovered.is_none() {
                    state.short_uncovered = Some(out);
                }
                return Ok(None);
            }
            return Ok(Some(FocusedAttemptOutcome::Accepted(out)));
        }
        ClusterCheckOutcome::TooShort => return Ok(None),
        ClusterCheckOutcome::Covered(ids) => {
            state.record_covered(initial_backup, ids.clone());
            ids
        }
    };

    retry_covered_focused_async(cluster_req, cfg, pass_covered_ids, state, acceptor).await
}

async fn retry_covered_focused_async<A: ClusterAcceptor>(
    cluster_req: &mut RankClusterRequest,
    cfg: FocusedProbeConfig<'_>,
    mut pass_covered_ids: Vec<String>,
    state: &mut ProbeState<A::Output>,
    acceptor: &mut A,
) -> Result<Option<FocusedAttemptOutcome<A::Output>>, AppError> {
    let mut retry_excluded: HashSet<String> = cfg.base_excluded.clone();
    for _ in 0..MAX_FOCUSED_COVERED_RETRIES {
        let mut added_any = false;
        for id in &pass_covered_ids {
            if id.as_str() != cfg.focus_id && retry_excluded.insert(id.clone()) {
                added_any = true;
            }
        }
        if !added_any {
            break;
        }
        cluster_req.excluded_ids =
            retry_excluded.iter().filter(|id| id.as_str() != cfg.focus_id).cloned().collect();

        let cand = {
            let mut rng = ClusterRng::from_seed(rand::random());
            select_rank_cluster(cluster_req, &mut rng)
        };
        if cand.ordered_ids.len() < MIN_K {
            if !cfg.is_skip && !cfg.extending_refinement {
                return Ok(Some(cand.settlement_reason.map_or_else(
                    || FocusedAttemptOutcome::Exhausted(state.best_covered.take()),
                    FocusedAttemptOutcome::Settled,
                )));
            }
            break;
        }
        let cand_len = cand.ordered_ids.len();
        let cand_backup = cand.clone();
        if cfg.is_skip && cand_len < cfg.desired_k && cfg.desired_k > MIN_K {
            if let ClusterCheckOutcome::Accepted(out) = acceptor.evaluate(cand).await?
                && state.short_uncovered.is_none()
            {
                state.short_uncovered = Some(out);
            }
            break;
        }
        match acceptor.evaluate(cand).await? {
            ClusterCheckOutcome::Accepted(out) => {
                return Ok(Some(FocusedAttemptOutcome::Accepted(out)));
            }
            ClusterCheckOutcome::TooShort => break,
            ClusterCheckOutcome::Covered(ids) => {
                state.record_covered(cand_backup, ids.clone());
                pass_covered_ids = ids;
            }
        }
    }
    Ok(None)
}

async fn pick_focused_partial_swap_async<A: ClusterAcceptor>(
    ctx: &FocusedPartialSwapContext<'_>,
    state: &mut ProbeState<A::Output>,
    acceptor: &mut A,
) -> Result<Option<A::Output>, AppError> {
    let mut short_uncovered = state.short_uncovered.take();
    let mut seen_drops: HashSet<&str> = HashSet::new();
    let mut drop_ids: Vec<&str> = Vec::new();
    for id in ctx.focused.session_faced_ids.iter().chain(state.covered_ids.iter()) {
        if id.as_str() != ctx.focused.focus_id
            && !ctx.base_excluded.contains(id.as_str())
            && seen_drops.insert(id.as_str())
        {
            drop_ids.push(id.as_str());
            if drop_ids.len() >= MAX_PARTIAL_SWAP_PROBES {
                break;
            }
        }
    }

    for drop_id in drop_ids {
        let mut partial_req =
            build_focused_cluster_req(ctx.req, ctx.focused, ctx.base_excluded, ctx.max_k);
        partial_req.excluded_ids.push(drop_id.to_owned());
        partial_req.min_confusability = 0.0;
        if let Some(focused_ctx) = partial_req.focused.as_mut() {
            focused_ctx.bypass_settlement = true;
            focused_ctx.session_round = 0;
            focused_ctx.session_faced_ids.clear();
        }
        let cand = {
            let mut rng = ClusterRng::from_seed(rand::random());
            select_rank_cluster(&partial_req, &mut rng)
        };
        let cand_len = cand.ordered_ids.len();
        if cand_len < MIN_K {
            continue;
        }
        if let ClusterCheckOutcome::Accepted(out) = acceptor.evaluate(cand).await? {
            if cand_len >= ctx.desired_k {
                return Ok(Some(out));
            }
            if short_uncovered.is_none() {
                short_uncovered = Some(out);
            }
        }
    }
    Ok(short_uncovered)
}

async fn pick_uncovered_unfocused_async<A: ClusterAcceptor>(
    req: &ClusterPickRequest<'_>,
    base_excluded: &HashSet<String>,
    max_k: usize,
    acceptor: &mut A,
) -> Result<UnfocusedAttemptOutcome<A::Output>, AppError> {
    let eligible_len =
        req.all_member_ids.iter().filter(|id| !base_excluded.contains(id.as_str())).count();
    let desired_k = max_k.min(eligible_len);
    let mut cluster_req = build_unfocused_cluster_req(req, base_excluded, max_k);
    let mut state = ProbeState::default();

    let initial = {
        let mut rng = ClusterRng::from_seed(rand::random());
        select_rank_cluster(&cluster_req, &mut rng)
    };
    if let Some(out) =
        evaluate_unfocused_candidate(initial, req.is_skip, desired_k, &mut state, acceptor).await?
    {
        return Ok(UnfocusedAttemptOutcome::Accepted(out));
    }

    if req.max_covered_retries > 0 {
        cluster_req.force_random_seed = true;
        cluster_req.unrestricted_random_seed = true;
        for _ in 0..req.max_covered_retries {
            let cand = {
                let mut rng = ClusterRng::from_seed(rand::random());
                select_rank_cluster(&cluster_req, &mut rng)
            };
            if let Some(out) =
                evaluate_unfocused_candidate(cand, req.is_skip, desired_k, &mut state, acceptor)
                    .await?
            {
                return Ok(UnfocusedAttemptOutcome::Accepted(out));
            }
        }
    }

    if req.force_random_seed {
        cluster_req.force_random_seed = true;
        cluster_req.unrestricted_random_seed = true;
        cluster_req.min_confusability = 0.0;
        let attempts = req.max_covered_retries.max(1);
        for _ in 0..attempts {
            let cand = {
                let mut rng = ClusterRng::from_seed(rand::random());
                select_rank_cluster(&cluster_req, &mut rng)
            };
            if let Some(out) =
                evaluate_unfocused_candidate(cand, req.is_skip, desired_k, &mut state, acceptor)
                    .await?
            {
                return Ok(UnfocusedAttemptOutcome::Accepted(out));
            }
        }
    }

    if req.is_skip
        && let Some(out) = pick_unfocused_partial_swap_async(
            req,
            base_excluded,
            max_k,
            desired_k,
            &state.covered_ids,
            state.short_uncovered,
            acceptor,
        )
        .await?
    {
        return Ok(UnfocusedAttemptOutcome::Accepted(out));
    }

    Ok(UnfocusedAttemptOutcome::Exhausted(state.best_covered))
}

async fn evaluate_unfocused_candidate<A: ClusterAcceptor>(
    cand: SelectedCluster,
    is_skip: bool,
    desired_k: usize,
    state: &mut ProbeState<A::Output>,
    acceptor: &mut A,
) -> Result<Option<A::Output>, AppError> {
    let cand_len = cand.ordered_ids.len();
    let backup = cand.clone();
    match acceptor.evaluate(cand).await? {
        ClusterCheckOutcome::Accepted(out) => {
            if is_skip && cand_len < desired_k && desired_k > MIN_K {
                if state.short_uncovered.is_none() {
                    state.short_uncovered = Some(out);
                }
                Ok(None)
            } else {
                Ok(Some(out))
            }
        }
        ClusterCheckOutcome::Covered(ids) => {
            state.record_covered(backup, ids);
            Ok(None)
        }
        ClusterCheckOutcome::TooShort => Ok(None),
    }
}

async fn pick_unfocused_partial_swap_async<A: ClusterAcceptor>(
    req: &ClusterPickRequest<'_>,
    base_excluded: &HashSet<String>,
    max_k: usize,
    desired_k: usize,
    covered_ids: &[String],
    mut short_uncovered: Option<A::Output>,
    acceptor: &mut A,
) -> Result<Option<A::Output>, AppError> {
    let mut seen_drops: HashSet<&str> = HashSet::new();
    for drop_id in covered_ids.iter().take(MAX_PARTIAL_SWAP_PROBES) {
        if base_excluded.contains(drop_id.as_str()) || !seen_drops.insert(drop_id.as_str()) {
            continue;
        }
        let mut partial_req = build_unfocused_cluster_req(req, base_excluded, max_k);
        partial_req.excluded_ids.push(drop_id.clone());
        partial_req.force_random_seed = true;
        partial_req.unrestricted_random_seed = true;
        partial_req.min_confusability = 0.0;
        let cand = {
            let mut rng = ClusterRng::from_seed(rand::random());
            select_rank_cluster(&partial_req, &mut rng)
        };
        let cand_len = cand.ordered_ids.len();
        if cand_len < MIN_K {
            continue;
        }
        if let ClusterCheckOutcome::Accepted(out) = acceptor.evaluate(cand).await? {
            if cand_len >= desired_k {
                return Ok(Some(out));
            }
            if short_uncovered.is_none() {
                short_uncovered = Some(out);
            }
        }
    }
    Ok(short_uncovered)
}
