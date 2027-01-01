use std::collections::{HashMap, HashSet};

#[cfg(test)]
use super::ranking::RankedCollectionView;
use super::{
    CatalogService,
    ep_cache::ScopeOrderingsSnapshot,
    ranking::{RankedEntryRow, count_relevant_comparisons_with_set},
};
use crate::{
    db::{CatalogEntry, CollectionSummary},
    domain::{EntryKind, ListStatusFilter, default_list_status_filter},
    ranking::{
        ClusterRng, EntryFamiliarity, FocusedSessionContext, FocusedSettlementReason,
        MAX_K_DEFAULT, MIN_CONFUSABILITY, MIN_K, N_QUANTILES, RANDOM_SEED_EVERY,
        RankClusterRequest, Score, SelectedCluster, cmp_title_id_ascii, focused_safety_round_cap,
        rescale_to_quantiles, rescale_to_quantiles_with_uncompared, select_rank_cluster,
        sort_by_score_with_ties, split_compared_bands_around_zero_by, tier_label,
    },
    service::AppError,
    util::clock::now_utc,
};

const MAX_COVERED_CLUSTER_RETRIES: usize = 4;
const MAX_FOCUSED_COVERED_RETRIES: usize = 12;
const MAX_PARTIAL_SWAP_PROBES: usize = 16;
const RECENT_UNCOMPARED_LIMIT: usize = 64;
const MIN_CONFUSABILITY_Z_THRESHOLD: f64 = 1.036_433_389_493_789_8;
const MAX_FALLBACK_PAIR_SEEDS: usize = 64;
const MAX_FALLBACK_COMBO_POOL: usize = 20;
const MAX_FALLBACK_COMBO_CHECKS: usize = 512;

#[derive(Debug, Clone, Default)]
pub struct ClusterSelectFilter {
    pub max_k: usize,
    pub iteration: usize,
    pub round_cap: usize,
    pub force_random: bool,
    pub kind: Option<EntryKind>,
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
    pub kind: Option<EntryKind>,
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
#[expect(clippy::struct_excessive_bools)]
pub struct RankSessionSelection {
    pub collection: CollectionSummary,
    pub is_priority_scope: bool,
    pub kind_filter: Option<EntryKind>,
    pub comparison_count: usize,
    pub total_rows: usize,
    pub compared_rows: usize,
    pub focus_row: Option<RankedEntryRow>,
    pub focus_is_compared: bool,
    pub focus_compared_rank: Option<usize>,
    pub focus_compared_tier: Option<char>,
    pub focus_missing: bool,
    pub focus_neighbors: Vec<RankedEntryRow>,
    pub cluster: PrioritizedCluster,
    pub skip_notice: Option<String>,
    pub skip_exhausted: bool,
    pub settled_reason: Option<String>,
}

struct FocusRankContext<'a> {
    slug_or_id: &'a str,
    want: bool,
    default_status: ListStatusFilter,
    engaged_compared_ids: &'a [String],
    kind_filter: Option<EntryKind>,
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
    familiarity_signals: &'a HashMap<String, EntryFamiliarity>,
    now_ms: i64,
    focused: Option<FocusedPickParams<'a>>,
    max_covered_retries: usize,
}

struct ClusterPickResult {
    cluster: Option<SelectedCluster>,
    used_skip_fallback: bool,
    exhausted_covered: bool,
}

struct RankSessionClusterContext<'a> {
    req: &'a RankSessionRequest<'a>,
    collection: &'a CollectionSummary,
    kind_filter: Option<EntryKind>,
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
    kind_filter: Option<EntryKind>,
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
    effective_kind: Option<EntryKind>,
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
    async fn ensure_rankable_collection_and_kinds(
        &self,
        collection: &CollectionSummary,
        is_priority: bool,
        effective_kind: Option<EntryKind>,
        member_ids: &[String],
    ) -> Result<Option<EntryKind>, AppError> {
        if collection.id == roche_core::identity::STARRED_COLLECTION_ID {
            return Err(AppError::bad_request("Starred cannot be ranked"));
        }
        if !is_priority && effective_kind.is_none() && !collection.is_dynamic() {
            return match self.repo.resolve_single_or_multiple_kinds(member_ids).await? {
                crate::db::DistinctEntryKinds::Multiple => Err(AppError::bad_request(
                    "Mixed-kind lists cannot be ranked across types; specify a kind filter.",
                )),
                crate::db::DistinctEntryKinds::Single(kind) => Ok(Some(kind)),
                crate::db::DistinctEntryKinds::Empty => Ok(None),
            };
        }
        Ok(effective_kind)
    }

    /// Prepares one interactive ranking session round without hydrating thousands of unselected
    /// collection members and without solving unrelated global EP components.
    #[expect(clippy::too_many_lines)]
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
        let effective_kind = resolve_effective_rank_kind(req.slug_or_id, req.want, req.kind);
        let mut inputs = self
            .repo
            .load_collection_rankable_ids(req.slug_or_id, req.want, effective_kind)
            .await?;
        if inputs.collection.id == roche_core::identity::STARRED_COLLECTION_ID {
            return Err(AppError::bad_request("Starred cannot be ranked"));
        }
        let is_priority = inputs.is_priority_scope;
        let (focus_requested, canonical_focus) = self
            .resolve_canonical_focus_and_ensure_membership(
                req,
                &inputs.collection.id,
                is_priority,
                effective_kind,
                &mut inputs.member_ids,
            )
            .await?;
        let resolved_kind = self
            .ensure_rankable_collection_and_kinds(
                &inputs.collection,
                is_priority,
                effective_kind,
                &inputs.member_ids,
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
                kind_filter: effective_kind,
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

        let (cluster, skip_notice, skip_exhausted, exhausted_covered) =
            if should_skip_session_cluster(
                req,
                focus_state.missing,
                focus_state.row.is_some(),
                effective_max_rounds,
                total_rows,
            ) {
                (PrioritizedCluster::default(), None, false, false)
            } else {
                let focus_seed =
                    (!req.random && focus_state.row.is_some()).then_some(focus_clean).flatten();
                self.select_rank_session_cluster(
                    &RankSessionClusterContext {
                        req,
                        collection: &inputs.collection,
                        kind_filter: resolved_kind,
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

        let settled = cluster.entries.len() < MIN_K;
        let settled_reason = settled.then(|| {
            if req.done {
                "done".to_owned()
            } else if total_rows < MIN_K {
                "insufficient_items".to_owned()
            } else if !req.random
                && focus_state.row.is_some()
                && req.skip_count == 0
                && req.round >= effective_max_rounds
            {
                "round_cap".to_owned()
            } else if exhausted_covered {
                "all_pairs_covered".to_owned()
            } else {
                "calibrated".to_owned()
            }
        });

        let focus_neighbors = if settled && focus_state.is_compared {
            if let Some(ref fr) = focus_state.row {
                self.load_focus_neighbors(
                    &fr.entry.id,
                    &compared_member_ids,
                    &compared_scores,
                    total_rows,
                    is_priority,
                    relevant_comparison_count,
                )
                .await?
            } else {
                Vec::new()
            }
        } else {
            Vec::new()
        };

        Ok(RankSessionSelection {
            collection: inputs.collection,
            is_priority_scope: is_priority,
            kind_filter: effective_kind,
            comparison_count: relevant_comparison_count,
            total_rows,
            compared_rows,
            focus_row: focus_state.row,
            focus_is_compared: focus_state.is_compared,
            focus_compared_rank: focus_state.compared_rank,
            focus_compared_tier: focus_state.compared_tier,
            focus_missing: focus_state.missing,
            focus_neighbors,
            cluster,
            skip_notice,
            skip_exhausted,
            settled_reason,
        })
    }

    async fn resolve_canonical_focus_and_ensure_membership(
        &self,
        req: &RankSessionRequest<'_>,
        collection_id: &str,
        is_priority: bool,
        kind_filter: Option<EntryKind>,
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
                    kind_filter,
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
            kind_filter: ctx.kind_filter,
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
    ) -> Result<(PrioritizedCluster, Option<String>, bool, bool), AppError>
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
        let familiarity_signals = self
            .load_collection_familiarity(
                ctx.collection,
                ctx.is_priority_scope,
                ctx.kind_filter,
                ctx.member_ids,
            )
            .await?;
        let recent_uncompared_ids =
            if ctx.focus_seed.is_none() && !ctx.is_priority_scope && familiarity_signals.is_empty()
            {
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
        let now_ms = now_utc().timestamp_millis();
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
        let pick_res = pick_uncovered_cluster(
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
                familiarity_signals: &familiarity_signals,
                now_ms,
                focused,
                max_covered_retries: MAX_COVERED_CLUSTER_RETRIES,
            },
            &is_covered,
        );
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
        Ok((cluster, skip_notice, pick_res.used_skip_fallback, pick_res.exhausted_covered))
    }

    async fn load_focus_neighbors(
        &self,
        focus_id: &str,
        compared_member_ids: &[String],
        compared_scores: &HashMap<String, Score>,
        total_rows: usize,
        is_priority: bool,
        relevant_comparison_count: usize,
    ) -> Result<Vec<RankedEntryRow>, AppError> {
        if compared_member_ids.len() < 2 {
            return Ok(Vec::new());
        }
        let mut titles_by_id = self.repo.load_entry_titles_by_ids(compared_member_ids).await?;
        let mut sorted_ids: Vec<(String, String)> = Vec::with_capacity(compared_member_ids.len());
        let mut full_scores: HashMap<String, Score> =
            HashMap::with_capacity(compared_member_ids.len());
        for id in compared_member_ids {
            if let Some(title) = titles_by_id.remove(id) {
                let sc = compared_scores.get(id).copied().unwrap_or_default();
                full_scores.insert(id.clone(), sc);
                sorted_ids.push((id.clone(), title));
            }
        }
        sort_by_score_with_ties(
            &mut sorted_ids,
            &full_scores,
            |(id, _)| id.as_str(),
            |(id_a, title_a), (id_b, title_b)| cmp_title_id_ascii(title_a, id_a, title_b, id_b),
        );
        let Some(focus_idx) = sorted_ids.iter().position(|(id, _)| id == focus_id) else {
            return Ok(Vec::new());
        };
        let window_start = focus_idx.saturating_sub(2);
        let window_end = (focus_idx + 3).min(sorted_ids.len());
        let neighbor_ids: Vec<String> =
            sorted_ids[window_start..window_end].iter().map(|(id, _)| id.clone()).collect();
        let mut loaded = self.repo.load_entries_by_ids(&neighbor_ids).await?;

        let uncompared_count = total_rows.saturating_sub(sorted_ids.len());
        let quantiles = (!is_priority && relevant_comparison_count > 0).then(|| {
            rescale_to_quantiles_with_uncompared(&full_scores, uncompared_count, N_QUANTILES)
        });
        let max_abs = full_scores
            .values()
            .map(|s| s.mean.abs())
            .filter(|v| v.is_finite())
            .fold(0.0_f64, f64::max);
        let scale = if max_abs > 0.0 { max_abs } else { 1.0 };

        let mut rows = Vec::with_capacity(neighbor_ids.len());
        for (offset, (id, _)) in sorted_ids[window_start..window_end].iter().enumerate() {
            let Some(entry) = loaded.remove(id) else {
                continue;
            };
            let score = full_scores.get(id).copied().unwrap_or_default();
            let tier = quantiles
                .as_ref()
                .and_then(|q| q.compared.get(id).copied().or(q.uncompared))
                .map(tier_label);
            let bar_pct = ((score.mean / scale + 1.0) * 50.0).clamp(2.0, 100.0);
            rows.push(RankedEntryRow {
                rank: window_start + offset + 1,
                entry,
                score,
                tier,
                bar_pct,
                added_at: None,
                is_unranked: false,
            });
        }
        Ok(rows)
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
                ctx.kind_filter,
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
        if selected.ordered_ids.len() < MIN_K {
            return Ok(PrioritizedCluster::default());
        }
        let mut by_id = self.repo.load_entries_by_ids(&selected.ordered_ids).await?;
        Ok(materialize_prioritized_cluster_from_map(selected, &mut by_id))
    }

    async fn find_missing_focus_ids_in_full_collection(
        &self,
        collection_id: &str,
        is_priority: bool,
        kind_filter: Option<EntryKind>,
        existing_member_ids: &[String],
        candidate_focus_ids: &[String],
    ) -> Result<Vec<String>, AppError> {
        let existing: HashSet<&str> = existing_member_ids.iter().map(String::as_str).collect();
        let mut seen = HashSet::new();
        let mut missing = Vec::new();
        for fid in candidate_focus_ids {
            if !existing.contains(fid.as_str())
                && seen.insert(fid.as_str())
                && self
                    .repo
                    .is_entry_in_full_collection(collection_id, is_priority, fid, kind_filter)
                    .await?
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
        F: Fn(&[String]) -> bool,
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
        let (focused, unfocused_seed_pool) =
            split_filter_focus_and_seed_pool(filter, seed_pool.as_deref(), &session_faced_ids);
        let all_member_ids: Vec<String> = members.iter().map(|m| m.id.clone()).collect();
        let familiarity_signals = self
            .load_collection_familiarity(
                &ranked.collection,
                ranked.is_priority_scope,
                filter.kind,
                &all_member_ids,
            )
            .await?;
        let recent_uncompared_ids = if familiarity_signals.is_empty() {
            self.load_filter_recent_uncompared(
                filter,
                &ranked.collection,
                ranked.is_priority_scope,
                seed_pool.is_some(),
            )
            .await?
        } else {
            Vec::new()
        };
        let now_ms = now_utc().timestamp_millis();
        let mut by_id: HashMap<String, CatalogEntry> =
            members.into_iter().map(|e| (e.id.clone(), e)).collect();
        let selected = pick_uncovered_cluster(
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
                familiarity_signals: &familiarity_signals,
                now_ms,
                focused,
                max_covered_retries: MAX_COVERED_CLUSTER_RETRIES,
            },
            &is_covered,
        )
        .cluster;
        Ok(selected.map_or_default(|sel| materialize_prioritized_cluster_from_map(sel, &mut by_id)))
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
        F: Fn(&[String]) -> bool,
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
        F: Fn(&[String]) -> bool,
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
                    is_covered,
                )
                .await;
        }

        // Fast path: load ONLY rankable member IDs, pick the winning cluster purely on IDs,
        // and hydrate only the single winning cluster once at the end.
        let effective_kind = resolve_effective_rank_kind(slug_or_id, want, filter.kind);
        let mut inputs =
            self.repo.load_collection_rankable_ids(slug_or_id, want, effective_kind).await?;
        if inputs.collection.id == roche_core::identity::STARRED_COLLECTION_ID {
            return Err(AppError::bad_request("Starred cannot be ranked"));
        }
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
                    effective_kind,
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

        let resolved_kind = self
            .ensure_rankable_collection_and_kinds(
                &inputs.collection,
                is_priority,
                effective_kind,
                &member_ids,
            )
            .await?;

        let (selected, scores) = self
            .run_filtered_cluster_selection(
                &FilteredClusterSelectionRequest {
                    collection: &inputs.collection,
                    is_priority_scope: is_priority,
                    effective_kind: resolved_kind,
                    member_ids: &member_ids,
                    scope: &scope,
                    filter,
                    seed_pool: seed_pool.as_deref(),
                    max_covered_retries,
                },
                is_covered,
            )
            .await?;
        let cluster_entries = match selected {
            Some(sel) => self.materialize_prioritized_cluster(sel).await?.entries,
            None => Vec::new(),
        };
        Ok((inputs.collection, cluster_entries, scores))
    }

    async fn select_cluster_with_creator_filter<F>(
        &self,
        slug_or_id: &str,
        want: bool,
        filter: &ClusterSelectFilter,
        max_covered_retries: usize,
        is_covered: F,
    ) -> Result<(CollectionSummary, Vec<CatalogEntry>, HashMap<String, Score>), AppError>
    where
        F: Fn(&[String]) -> bool,
    {
        let effective_kind = resolve_effective_rank_kind(slug_or_id, want, filter.kind);
        let mut inputs =
            self.repo.load_collection_ranking_inputs(slug_or_id, want, effective_kind).await?;
        if inputs.collection.id == roche_core::identity::STARRED_COLLECTION_ID {
            return Err(AppError::bad_request("Starred cannot be ranked"));
        }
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
                    effective_kind,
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
        let resolved_kind = self
            .ensure_rankable_collection_and_kinds(
                &inputs.collection,
                is_priority,
                effective_kind,
                &filtered_ids,
            )
            .await?;
        let mut by_id: HashMap<String, CatalogEntry> =
            members.into_iter().map(|e| (e.id.clone(), e)).collect();
        let (picked, scores) = self
            .run_filtered_cluster_selection(
                &FilteredClusterSelectionRequest {
                    collection: &inputs.collection,
                    is_priority_scope: is_priority,
                    effective_kind: resolved_kind,
                    member_ids: &filtered_ids,
                    scope: &scope,
                    filter,
                    seed_pool: seed_pool.as_deref(),
                    max_covered_retries,
                },
                is_covered,
            )
            .await?;
        let entries = picked.map_or_default(|sel| {
            materialize_prioritized_cluster_from_map(sel, &mut by_id).entries
        });
        Ok((inputs.collection, entries, scores))
    }

    async fn run_filtered_cluster_selection<F>(
        &self,
        req: &FilteredClusterSelectionRequest<'_>,
        is_covered: F,
    ) -> Result<(Option<SelectedCluster>, HashMap<String, Score>), AppError>
    where
        F: Fn(&[String]) -> bool,
    {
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
        let familiarity_signals = self
            .load_collection_familiarity(
                req.collection,
                req.is_priority_scope,
                req.effective_kind,
                req.member_ids,
            )
            .await?;
        let recent_uncompared_ids = if familiarity_signals.is_empty() {
            self.load_filter_recent_uncompared(
                req.filter,
                req.collection,
                req.is_priority_scope,
                req.seed_pool.is_some(),
            )
            .await?
        } else {
            Vec::new()
        };
        let now_ms = now_utc().timestamp_millis();
        let (focused, unfocused_seed_pool) =
            split_filter_focus_and_seed_pool(req.filter, req.seed_pool, &session_faced_ids);
        let picked = pick_uncovered_cluster(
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
                familiarity_signals: &familiarity_signals,
                now_ms,
                focused,
                max_covered_retries: req.max_covered_retries,
            },
            &is_covered,
        )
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

    async fn load_collection_familiarity(
        &self,
        collection: &CollectionSummary,
        is_priority_scope: bool,
        kind_filter: Option<EntryKind>,
        member_ids: &[String],
    ) -> Result<HashMap<String, EntryFamiliarity>, AppError> {
        if is_priority_scope || member_ids.is_empty() {
            return Ok(HashMap::new());
        }
        let known_kinds = infer_known_collection_kinds(collection, kind_filter);
        Ok(self.repo.load_familiarity_signals_for_collection(member_ids, &known_kinds).await?)
    }
}

fn infer_known_collection_kinds(
    collection: &CollectionSummary,
    kind_filter: Option<EntryKind>,
) -> Vec<EntryKind> {
    if let Some(kind) = kind_filter {
        return vec![kind];
    }
    roche_core::domain::parse_dynamic_collection_rule(collection.rule_json.as_deref())
        .map_or_else(Vec::new, |rule| rule.resolved_kinds())
}

pub(super) fn resolve_effective_rank_kind(
    slug_or_id: &str,
    want: bool,
    explicit_kind: Option<EntryKind>,
) -> Option<EntryKind> {
    explicit_kind.or_else(|| {
        roche_core::domain::resolve_want_target_alias(slug_or_id, want)
            .and_then(roche_core::domain::WantTargetAlias::implied_kind)
    })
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
        "No other unskipped combinations left in this session".to_owned()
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

fn materialize_prioritized_cluster_from_map(
    selected: SelectedCluster,
    by_id: &mut HashMap<String, CatalogEntry>,
) -> PrioritizedCluster {
    if selected.ordered_ids.len() < MIN_K {
        return PrioritizedCluster::default();
    }
    let entries: Vec<CatalogEntry> =
        selected.ordered_ids.iter().filter_map(|id| by_id.remove(id)).collect();
    if entries.len() < MIN_K {
        return PrioritizedCluster::default();
    }
    let entry_set: HashSet<&str> = entries.iter().map(|e| e.id.as_str()).collect();
    let priority_ids: Vec<String> =
        selected.priority_ids.into_iter().filter(|id| entry_set.contains(id.as_str())).collect();
    PrioritizedCluster { entries, priority_ids }
}

enum ClusterCheckOutcome {
    Accepted(SelectedCluster),
    TooShort,
    Covered(Vec<String>),
}

fn evaluate_cluster<F>(selected: SelectedCluster, is_covered: &F) -> ClusterCheckOutcome
where
    F: Fn(&[String]) -> bool,
{
    if selected.ordered_ids.len() < MIN_K {
        ClusterCheckOutcome::TooShort
    } else if is_covered(&selected.ordered_ids) {
        ClusterCheckOutcome::Covered(selected.ordered_ids)
    } else {
        ClusterCheckOutcome::Accepted(selected)
    }
}

enum FocusedAttemptOutcome {
    Accepted(SelectedCluster),
    Settled(FocusedSettlementReason),
    Exhausted { fallback: Option<SelectedCluster>, had_covered: bool },
}

enum UnfocusedAttemptOutcome {
    Accepted(SelectedCluster),
    Exhausted { fallback: Option<SelectedCluster>, had_covered: bool },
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
        familiarity_signals: req.familiarity_signals.clone(),
        now_ms: Some(req.now_ms),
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
        familiarity_signals: req.familiarity_signals.clone(),
        now_ms: Some(req.now_ms),
        focused: None,
    }
}

fn pick_uncovered_cluster<F>(req: &ClusterPickRequest<'_>, is_covered: &F) -> ClusterPickResult
where
    F: Fn(&[String]) -> bool,
{
    let max_k = if req.raw_max_k == 0 { MAX_K_DEFAULT } else { req.raw_max_k.max(MIN_K) };

    if let Some(ref focused) = req.focused {
        return pick_focused_with_fallback(req, focused, max_k, is_covered);
    }

    pick_unfocused_with_fallback(req, max_k, is_covered)
}

fn pick_focused_with_fallback<F>(
    req: &ClusterPickRequest<'_>,
    focused: &FocusedPickParams<'_>,
    max_k: usize,
    is_covered: &F,
) -> ClusterPickResult
where
    F: Fn(&[String]) -> bool,
{
    let mut best_fallback: Option<SelectedCluster> = None;
    let mut any_covered = false;
    if !req.excluded_ids.is_empty() {
        match pick_uncovered_focused(req, focused, req.excluded_ids, max_k, is_covered) {
            FocusedAttemptOutcome::Accepted(out) => {
                return ClusterPickResult {
                    cluster: Some(out),
                    used_skip_fallback: false,
                    exhausted_covered: false,
                };
            }
            FocusedAttemptOutcome::Settled(reason)
                if reason != FocusedSettlementReason::InsufficientItems
                    && !focused.bypass_settlement =>
            {
                return ClusterPickResult {
                    cluster: None,
                    used_skip_fallback: false,
                    exhausted_covered: false,
                };
            }
            FocusedAttemptOutcome::Exhausted { fallback, had_covered } => {
                any_covered |= had_covered;
                if best_fallback.is_none() {
                    best_fallback = fallback;
                }
            }
            FocusedAttemptOutcome::Settled(_) => {}
        }
    }

    let empty = HashSet::new();
    match pick_uncovered_focused(req, focused, &empty, max_k, is_covered) {
        FocusedAttemptOutcome::Accepted(out) => ClusterPickResult {
            cluster: Some(out),
            used_skip_fallback: false,
            exhausted_covered: false,
        },
        FocusedAttemptOutcome::Settled(_) => ClusterPickResult {
            cluster: None,
            used_skip_fallback: false,
            exhausted_covered: any_covered,
        },
        FocusedAttemptOutcome::Exhausted { fallback, had_covered } => {
            any_covered |= had_covered;
            let allow_covered_fallback =
                req.is_skip || focused.session_round < focused.min_rounds_before_settle;
            if !allow_covered_fallback {
                return ClusterPickResult {
                    cluster: None,
                    used_skip_fallback: false,
                    exhausted_covered: any_covered,
                };
            }
            let fallback_sel = best_fallback.or(fallback).unwrap_or_else(|| {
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
            let cluster = (fallback_sel.ordered_ids.len() >= MIN_K).then_some(fallback_sel);
            ClusterPickResult {
                used_skip_fallback: req.is_skip && cluster.is_some(),
                cluster,
                exhausted_covered: any_covered,
            }
        }
    }
}

fn pick_unfocused_with_fallback<F>(
    req: &ClusterPickRequest<'_>,
    max_k: usize,
    is_covered: &F,
) -> ClusterPickResult
where
    F: Fn(&[String]) -> bool,
{
    let mut best_fallback: Option<SelectedCluster> = None;
    let mut any_covered = false;
    if !req.excluded_ids.is_empty() {
        match pick_uncovered_unfocused(req, req.excluded_ids, max_k, is_covered) {
            UnfocusedAttemptOutcome::Accepted(out) => {
                return ClusterPickResult {
                    cluster: Some(out),
                    used_skip_fallback: false,
                    exhausted_covered: false,
                };
            }
            UnfocusedAttemptOutcome::Exhausted { fallback, had_covered } => {
                any_covered |= had_covered;
                best_fallback = fallback;
            }
        }
    }

    let empty = HashSet::new();
    match pick_uncovered_unfocused(req, &empty, max_k, is_covered) {
        UnfocusedAttemptOutcome::Accepted(out) => ClusterPickResult {
            cluster: Some(out),
            used_skip_fallback: false,
            exhausted_covered: false,
        },
        UnfocusedAttemptOutcome::Exhausted { fallback, had_covered } => {
            any_covered |= had_covered;
            if !req.is_skip {
                return ClusterPickResult {
                    cluster: None,
                    used_skip_fallback: false,
                    exhausted_covered: any_covered,
                };
            }
            let fallback_sel = best_fallback.or(fallback).unwrap_or_else(|| {
                let mut fallback_req = build_unfocused_cluster_req(req, &empty, max_k);
                fallback_req.force_random_seed = true;
                fallback_req.unrestricted_random_seed = true;
                fallback_req.min_confusability = 0.0;
                let mut rng = ClusterRng::from_seed(rand::random());
                select_rank_cluster(&fallback_req, &mut rng)
            });
            let cluster = (fallback_sel.ordered_ids.len() >= MIN_K).then_some(fallback_sel);
            ClusterPickResult {
                used_skip_fallback: cluster.is_some(),
                cluster,
                exhausted_covered: any_covered,
            }
        }
    }
}

#[derive(Default)]
struct ProbeState {
    best_covered: Option<SelectedCluster>,
    short_uncovered: Option<SelectedCluster>,
    covered_ids: Vec<String>,
}

impl ProbeState {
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

fn pick_uncovered_focused<F>(
    req: &ClusterPickRequest<'_>,
    focused: &FocusedPickParams<'_>,
    base_excluded: &HashSet<String>,
    max_k: usize,
    is_covered: &F,
) -> FocusedAttemptOutcome
where
    F: Fn(&[String]) -> bool,
{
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
        desired_k,
    };

    // Pass 1: standard focused selection (respecting `MIN_CONFUSABILITY` and `session_faced_ids`).
    let mut cluster_req = build_focused_cluster_req(req, focused, base_excluded, max_k);
    if let Some(outcome) =
        probe_focused_full_swap_pass(&mut cluster_req, probe_cfg, &mut state, is_covered)
    {
        return outcome;
    }

    // Pass 2 (Skip only): relax `min_confusability` to 0.0 while STILL avoiding all
    // `session_faced_ids` before falling back to partial-swap.
    if req.is_skip {
        let mut relaxed_req = build_focused_cluster_req(req, focused, base_excluded, max_k);
        relaxed_req.min_confusability = 0.0;
        if let Some(ctx) = relaxed_req.focused.as_mut() {
            ctx.bypass_settlement = true;
        }
        let relaxed_cfg = FocusedProbeConfig { is_skip: true, ..probe_cfg };
        if let Some(FocusedAttemptOutcome::Accepted(out)) =
            probe_focused_full_swap_pass(&mut relaxed_req, relaxed_cfg, &mut state, is_covered)
        {
            return FocusedAttemptOutcome::Accepted(out);
        }

        // Pass 3 (Skip only): partial-swap dropping one skipped opponent at a time so near-small
        // lists (e.g. 6 items at k=5) stay at full width instead of shrinking to 2.
        if let Some(out) = pick_focused_partial_swap(
            &FocusedPartialSwapContext { req, focused, base_excluded, max_k, desired_k },
            &mut state,
            is_covered,
        ) {
            return FocusedAttemptOutcome::Accepted(out);
        }
    }

    // Deterministic unblocked fallback runs on Skip, Keep Refining, or any covered collision
    // (respecting `MIN_CONFUSABILITY` when not skipping or extending refinement).
    if req.is_skip || extending_refinement || !state.covered_ids.is_empty() {
        let require_min_conf = !req.is_skip && !extending_refinement;
        if let Some(out) = pick_unblocked_focused_fallback(
            req,
            focused,
            base_excluded,
            desired_k,
            require_min_conf,
            is_covered,
        ) {
            return FocusedAttemptOutcome::Accepted(out);
        }
    }

    if let Some(short) = state.short_uncovered.take() {
        return FocusedAttemptOutcome::Accepted(short);
    }

    FocusedAttemptOutcome::Exhausted {
        had_covered: !state.covered_ids.is_empty(),
        fallback: state.best_covered,
    }
}

fn probe_focused_full_swap_pass<F>(
    cluster_req: &mut RankClusterRequest,
    cfg: FocusedProbeConfig<'_>,
    state: &mut ProbeState,
    is_covered: &F,
) -> Option<FocusedAttemptOutcome>
where
    F: Fn(&[String]) -> bool,
{
    let initial = {
        let mut rng = ClusterRng::from_seed(rand::random());
        select_rank_cluster(cluster_req, &mut rng)
    };
    if let Some(reason) = initial.settlement_reason
        && initial.ordered_ids.len() < MIN_K
    {
        return Some(FocusedAttemptOutcome::Settled(reason));
    }

    let initial_len = initial.ordered_ids.len();
    let initial_backup = initial.clone();
    let pass_covered_ids = match evaluate_cluster(initial, is_covered) {
        ClusterCheckOutcome::Accepted(out) => {
            if cfg.is_skip && initial_len < cfg.desired_k && cfg.desired_k > MIN_K {
                if state.short_uncovered.is_none() {
                    state.short_uncovered = Some(out);
                }
                return None;
            }
            return Some(FocusedAttemptOutcome::Accepted(out));
        }
        ClusterCheckOutcome::TooShort => return None,
        ClusterCheckOutcome::Covered(ids) => {
            state.record_covered(initial_backup, ids.clone());
            ids
        }
    };

    retry_covered_focused(cluster_req, cfg, pass_covered_ids, state, is_covered)
}

fn retry_covered_focused<F>(
    cluster_req: &mut RankClusterRequest,
    cfg: FocusedProbeConfig<'_>,
    mut pass_covered_ids: Vec<String>,
    state: &mut ProbeState,
    is_covered: &F,
) -> Option<FocusedAttemptOutcome>
where
    F: Fn(&[String]) -> bool,
{
    let mut retry_excluded: HashSet<String> = cfg.base_excluded.clone();
    if cfg.desired_k == MIN_K
        && let Some(ref fctx) = cluster_req.focused
    {
        for id in &fctx.session_faced_ids {
            if id.as_str() != cfg.focus_id {
                retry_excluded.insert(id.clone());
            }
        }
    }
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
            // Do not settle immediately on covered-opponent bulk exclusion: let deterministic
            // fallback inspect remaining unblocked confusable pairs/tuples first.
            break;
        }
        let cand_len = cand.ordered_ids.len();
        let cand_backup = cand.clone();
        if cfg.is_skip && cand_len < cfg.desired_k && cfg.desired_k > MIN_K {
            if let ClusterCheckOutcome::Accepted(out) = evaluate_cluster(cand, is_covered)
                && state.short_uncovered.is_none()
            {
                state.short_uncovered = Some(out);
            }
            break;
        }
        match evaluate_cluster(cand, is_covered) {
            ClusterCheckOutcome::Accepted(out) => {
                return Some(FocusedAttemptOutcome::Accepted(out));
            }
            ClusterCheckOutcome::TooShort => break,
            ClusterCheckOutcome::Covered(ids) => {
                state.record_covered(cand_backup, ids.clone());
                pass_covered_ids = ids;
            }
        }
    }
    None
}

fn pick_focused_partial_swap<F>(
    ctx: &FocusedPartialSwapContext<'_>,
    state: &mut ProbeState,
    is_covered: &F,
) -> Option<SelectedCluster>
where
    F: Fn(&[String]) -> bool,
{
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

    if drop_ids.is_empty() {
        return None;
    }

    let mut partial_req =
        build_focused_cluster_req(ctx.req, ctx.focused, ctx.base_excluded, ctx.max_k);
    partial_req.min_confusability = 0.0;
    if let Some(focused_ctx) = partial_req.focused.as_mut() {
        focused_ctx.bypass_settlement = true;
        focused_ctx.session_round = 0;
        focused_ctx.session_faced_ids.clear();
    }
    let base_excluded_len = partial_req.excluded_ids.len();

    for drop_id in drop_ids {
        partial_req.excluded_ids.truncate(base_excluded_len);
        partial_req.excluded_ids.push(drop_id.to_owned());
        let cand = {
            let mut rng = ClusterRng::from_seed(rand::random());
            select_rank_cluster(&partial_req, &mut rng)
        };
        let cand_len = cand.ordered_ids.len();
        if cand_len < MIN_K {
            continue;
        }
        if let ClusterCheckOutcome::Accepted(out) = evaluate_cluster(cand, is_covered) {
            if cand_len >= ctx.desired_k {
                return Some(out);
            }
            if state.short_uncovered.is_none() {
                state.short_uncovered = Some(out);
            }
        }
    }
    None
}

fn pick_uncovered_unfocused<F>(
    req: &ClusterPickRequest<'_>,
    base_excluded: &HashSet<String>,
    max_k: usize,
    is_covered: &F,
) -> UnfocusedAttemptOutcome
where
    F: Fn(&[String]) -> bool,
{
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
        evaluate_unfocused_candidate(initial, req.is_skip, desired_k, &mut state, is_covered)
    {
        return UnfocusedAttemptOutcome::Accepted(out);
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
                evaluate_unfocused_candidate(cand, req.is_skip, desired_k, &mut state, is_covered)
            {
                return UnfocusedAttemptOutcome::Accepted(out);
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
                evaluate_unfocused_candidate(cand, req.is_skip, desired_k, &mut state, is_covered)
            {
                return UnfocusedAttemptOutcome::Accepted(out);
            }
        }
    }

    if req.is_skip
        && let Some(out) = pick_unfocused_partial_swap(
            req,
            base_excluded,
            max_k,
            desired_k,
            &mut state,
            is_covered,
        )
    {
        return UnfocusedAttemptOutcome::Accepted(out);
    }

    if (req.is_skip || !state.covered_ids.is_empty())
        && let Some(out) = pick_unblocked_unfocused_fallback(
            req,
            base_excluded,
            desired_k,
            &state.covered_ids,
            is_covered,
        )
    {
        return UnfocusedAttemptOutcome::Accepted(out);
    }

    if let Some(short) = state.short_uncovered.take() {
        return UnfocusedAttemptOutcome::Accepted(short);
    }

    UnfocusedAttemptOutcome::Exhausted {
        had_covered: !state.covered_ids.is_empty(),
        fallback: state.best_covered,
    }
}

fn evaluate_unfocused_candidate<F>(
    cand: SelectedCluster,
    is_skip: bool,
    desired_k: usize,
    state: &mut ProbeState,
    is_covered: &F,
) -> Option<SelectedCluster>
where
    F: Fn(&[String]) -> bool,
{
    let cand_len = cand.ordered_ids.len();
    let backup = cand.clone();
    match evaluate_cluster(cand, is_covered) {
        ClusterCheckOutcome::Accepted(out) => {
            if is_skip && cand_len < desired_k && desired_k > MIN_K {
                if state.short_uncovered.is_none() {
                    state.short_uncovered = Some(out);
                }
                None
            } else {
                Some(out)
            }
        }
        ClusterCheckOutcome::Covered(ids) => {
            state.record_covered(backup, ids);
            None
        }
        ClusterCheckOutcome::TooShort => None,
    }
}

fn pick_unfocused_partial_swap<F>(
    req: &ClusterPickRequest<'_>,
    base_excluded: &HashSet<String>,
    max_k: usize,
    desired_k: usize,
    state: &mut ProbeState,
    is_covered: &F,
) -> Option<SelectedCluster>
where
    F: Fn(&[String]) -> bool,
{
    let mut seen_drops: HashSet<&str> = HashSet::new();
    let drop_ids: Vec<&str> = state
        .covered_ids
        .iter()
        .take(MAX_PARTIAL_SWAP_PROBES)
        .map(String::as_str)
        .filter(|id| !base_excluded.contains(*id) && seen_drops.insert(*id))
        .collect();
    if drop_ids.is_empty() {
        return None;
    }

    let mut partial_req = build_unfocused_cluster_req(req, base_excluded, max_k);
    partial_req.force_random_seed = true;
    partial_req.unrestricted_random_seed = true;
    partial_req.min_confusability = 0.0;
    let base_excluded_len = partial_req.excluded_ids.len();

    for drop_id in drop_ids {
        partial_req.excluded_ids.truncate(base_excluded_len);
        partial_req.excluded_ids.push(drop_id.to_owned());
        let cand = {
            let mut rng = ClusterRng::from_seed(rand::random());
            select_rank_cluster(&partial_req, &mut rng)
        };
        let cand_len = cand.ordered_ids.len();
        if cand_len < MIN_K {
            continue;
        }
        if let ClusterCheckOutcome::Accepted(out) = evaluate_cluster(cand, is_covered) {
            if cand_len >= desired_k {
                return Some(out);
            }
            if state.short_uncovered.is_none() {
                state.short_uncovered = Some(out);
            }
        }
    }
    None
}

fn score_standardized_gap(a: Score, b: Score) -> f64 {
    if !a.mean.is_finite()
        || !b.mean.is_finite()
        || !a.variance.is_finite()
        || !b.variance.is_finite()
    {
        return f64::INFINITY;
    }
    let var_a = a.variance.max(0.0);
    let var_b = b.variance.max(0.0);
    let denom = (var_a + var_b).sqrt();
    if denom <= 0.0 {
        if (a.mean - b.mean).abs() <= f64::EPSILON { 0.0 } else { f64::INFINITY }
    } else {
        (a.mean - b.mean).abs() / denom
    }
}

fn build_selected_from_priority(
    priority_ids: Vec<String>,
    scores: &HashMap<String, Score>,
) -> SelectedCluster {
    let mut ordered_ids = priority_ids.clone();
    ordered_ids.sort_by(|a, b| {
        let ma = scores.get(a).copied().unwrap_or_default().mean;
        let mb = scores.get(b).copied().unwrap_or_default().mean;
        mb.total_cmp(&ma).then_with(|| a.cmp(b))
    });
    SelectedCluster { ordered_ids, priority_ids, settlement_reason: None }
}

fn advance_combo_indices(indices: &mut [usize], n: usize) -> bool {
    let k = indices.len();
    let mut pos = k;
    while pos > 0 {
        pos -= 1;
        if indices[pos] < n - k + pos {
            indices[pos] += 1;
            for i in (pos + 1)..k {
                indices[i] = indices[i - 1] + 1;
            }
            return true;
        }
    }
    false
}

struct MeanNeighborIndex<'a> {
    eligible: Vec<&'a str>,
    mean_sorted: Vec<(usize, f64, f64)>,
    mean_pos: Vec<Option<usize>>,
    max_var: f64,
}

impl<'a> MeanNeighborIndex<'a> {
    fn build(eligible: Vec<&'a str>, scores: &HashMap<String, Score>) -> Self {
        let mut mean_sorted: Vec<(usize, f64, f64)> = eligible
            .iter()
            .enumerate()
            .filter_map(|(idx, &id)| {
                let s = scores.get(id).copied().unwrap_or_default();
                (s.mean.is_finite() && s.variance.is_finite()).then_some((
                    idx,
                    s.mean,
                    s.variance.max(0.0),
                ))
            })
            .collect();
        mean_sorted
            .sort_by(|a, b| a.1.total_cmp(&b.1).then_with(|| eligible[a.0].cmp(eligible[b.0])));
        let mut mean_pos = vec![None; eligible.len()];
        let mut max_var = 0.0_f64;
        for (pos, &(idx, _, var)) in mean_sorted.iter().enumerate() {
            mean_pos[idx] = Some(pos);
            if var > max_var {
                max_var = var;
            }
        }
        Self { eligible, mean_sorted, mean_pos, max_var }
    }

    /// Collects nearest peers around `seed_idx` via radial expansion in mean-sorted order,
    /// using the exact radial lower bound `|mean - seed_mean| / sqrt(seed_var + max_var)` so
    /// both well-separated seeds and large tied/uncompared collections terminate in `O(max_peers)`.
    fn nearest_peers(
        &self,
        seed_idx: usize,
        scores: &HashMap<String, Score>,
        avoid_set: &HashSet<&str>,
        require_min_conf: bool,
        max_peers: usize,
    ) -> Vec<(usize, bool, f64)> {
        let Some(center) = self.mean_pos[seed_idx] else {
            return Vec::new();
        };
        let seed_id = self.eligible[seed_idx];
        let seed_score = scores.get(seed_id).copied().unwrap_or_default();
        let denom_floor = (seed_score.variance.max(0.0) + self.max_var).sqrt();
        let max_mean_diff = if require_min_conf {
            MIN_CONFUSABILITY_Z_THRESHOLD.mul_add(denom_floor, 1e-9)
        } else {
            f64::INFINITY
        };

        let mut peers: Vec<(usize, bool, f64)> = Vec::new();
        let mut non_avoided_gaps: Vec<f64> = Vec::with_capacity(max_peers);
        let mut left = center;
        let mut right = center + 1;
        let scan_cap = if require_min_conf { usize::MAX } else { max_peers.saturating_mul(4) };
        let mut scanned = 0usize;

        while (left > 0 || right < self.mean_sorted.len()) && scanned < scan_cap {
            let (take_left, next_diff) = match (left > 0, right < self.mean_sorted.len()) {
                (true, true) => {
                    let dl = (seed_score.mean - self.mean_sorted[left - 1].1).abs();
                    let dr = (self.mean_sorted[right].1 - seed_score.mean).abs();
                    if dl <= dr { (true, dl) } else { (false, dr) }
                }
                (true, false) => (true, (seed_score.mean - self.mean_sorted[left - 1].1).abs()),
                (false, true) => (false, (self.mean_sorted[right].1 - seed_score.mean).abs()),
                (false, false) => break,
            };
            if non_avoided_gaps.len() >= max_peers
                && is_radial_lb_pruned(&non_avoided_gaps, next_diff, denom_floor)
            {
                break;
            }
            let (cand_idx, cand_mean, _) = if take_left {
                left -= 1;
                self.mean_sorted[left]
            } else {
                let item = self.mean_sorted[right];
                right += 1;
                item
            };
            if (cand_mean - seed_score.mean).abs() > max_mean_diff {
                if take_left {
                    left = 0;
                } else {
                    right = self.mean_sorted.len();
                }
                continue;
            }
            scanned += 1;
            let cand_id = self.eligible[cand_idx];
            if cand_id == seed_id {
                continue;
            }
            let gap = score_standardized_gap(
                seed_score,
                scores.get(cand_id).copied().unwrap_or_default(),
            );
            if require_min_conf && gap > MIN_CONFUSABILITY_Z_THRESHOLD {
                continue;
            }
            let avoided = avoid_set.contains(cand_id);
            peers.push((cand_idx, avoided, gap));
            if !avoided && max_peers > 0 {
                insert_bounded_sorted_gap(&mut non_avoided_gaps, gap, max_peers);
            }
            if !require_min_conf && peers.len() >= max_peers {
                break;
            }
        }

        peers.sort_by(|a, b| {
            a.1.cmp(&b.1)
                .then_with(|| a.2.total_cmp(&b.2))
                .then_with(|| self.eligible[a.0].cmp(self.eligible[b.0]))
        });
        peers.truncate(max_peers);
        peers
    }
}

fn is_radial_lb_pruned(non_avoided_gaps: &[f64], next_diff: f64, denom_floor: f64) -> bool {
    let kth_gap = non_avoided_gaps.last().copied().unwrap_or(f64::INFINITY);
    if kth_gap <= 0.0 {
        return true;
    }
    let radial_lb = if denom_floor > 0.0 {
        next_diff / denom_floor
    } else if next_diff == 0.0 {
        0.0
    } else {
        f64::INFINITY
    };
    radial_lb > kth_gap
}

fn insert_bounded_sorted_gap(gaps: &mut Vec<f64>, gap: f64, max_peers: usize) {
    let pos = gaps.partition_point(|&g| g.total_cmp(&gap).is_le());
    if gaps.len() < max_peers {
        gaps.insert(pos, gap);
    } else if pos < max_peers {
        gaps.pop();
        gaps.insert(pos, gap);
    }
}

fn pick_unblocked_focused_fallback<F>(
    req: &ClusterPickRequest<'_>,
    focused: &FocusedPickParams<'_>,
    base_excluded: &HashSet<String>,
    desired_k: usize,
    require_min_conf: bool,
    is_covered: &F,
) -> Option<SelectedCluster>
where
    F: Fn(&[String]) -> bool,
{
    if desired_k < MIN_K || !req.all_member_ids.iter().any(|id| id == focused.focus_id) {
        return None;
    }
    let focus_score = req.scores.get(focused.focus_id).copied().unwrap_or_default();
    let faced_set: HashSet<&str> = focused.session_faced_ids.iter().map(String::as_str).collect();
    let mut seen: HashSet<&str> = HashSet::new();
    let mut opponents: Vec<&str> = req
        .all_member_ids
        .iter()
        .map(String::as_str)
        .filter(|&id| id != focused.focus_id && !base_excluded.contains(id) && seen.insert(id))
        .filter(|&id| {
            !require_min_conf
                || score_standardized_gap(
                    focus_score,
                    req.scores.get(id).copied().unwrap_or_default(),
                ) <= MIN_CONFUSABILITY_Z_THRESHOLD
        })
        .collect();
    opponents.sort_by(|a, b| {
        let fa = faced_set.contains(a);
        let fb = faced_set.contains(b);
        let ga =
            score_standardized_gap(focus_score, req.scores.get(*a).copied().unwrap_or_default());
        let gb =
            score_standardized_gap(focus_score, req.scores.get(*b).copied().unwrap_or_default());
        fa.cmp(&fb).then_with(|| ga.total_cmp(&gb)).then_with(|| a.cmp(b))
    });
    if opponents.is_empty() {
        return None;
    }

    let needed = (desired_k - 1).min(opponents.len());
    if needed > 1 {
        let pool_len = opponents.len().min(MAX_FALLBACK_COMBO_POOL);
        let mut indices: Vec<usize> = (0..needed).collect();
        for _ in 0..MAX_FALLBACK_COMBO_CHECKS {
            let mut priority_ids = Vec::with_capacity(needed + 1);
            priority_ids.push(focused.focus_id.to_owned());
            for &idx in &indices {
                priority_ids.push(opponents[idx].to_owned());
            }
            let cand = build_selected_from_priority(priority_ids, req.scores);
            if let ClusterCheckOutcome::Accepted(out) = evaluate_cluster(cand, is_covered) {
                return Some(out);
            }
            if !advance_combo_indices(&mut indices, pool_len) {
                break;
            }
        }
        if !require_min_conf {
            return None;
        }
    }

    for opp in opponents {
        let cand = build_selected_from_priority(
            vec![focused.focus_id.to_owned(), opp.to_owned()],
            req.scores,
        );
        if let ClusterCheckOutcome::Accepted(out) = evaluate_cluster(cand, is_covered) {
            return Some(out);
        }
    }
    None
}

fn pick_unblocked_unfocused_fallback<F>(
    req: &ClusterPickRequest<'_>,
    base_excluded: &HashSet<String>,
    desired_k: usize,
    covered_ids: &[String],
    is_covered: &F,
) -> Option<SelectedCluster>
where
    F: Fn(&[String]) -> bool,
{
    if desired_k < MIN_K {
        return None;
    }
    let avoid_set: HashSet<&str> = covered_ids.iter().map(String::as_str).collect();
    let seed_pool_set: Option<HashSet<&str>> =
        req.seed_pool.map(|pool| pool.iter().map(String::as_str).collect());
    let mut seen: HashSet<&str> = HashSet::new();
    let mut eligible: Vec<&str> = req
        .all_member_ids
        .iter()
        .map(String::as_str)
        .filter(|id| !base_excluded.contains(*id) && seen.insert(*id))
        .collect();
    if eligible.len() < desired_k {
        return None;
    }
    eligible.sort_by(|a, b| {
        let sp_a = seed_pool_set.as_ref().is_some_and(|s| !s.contains(a));
        let sp_b = seed_pool_set.as_ref().is_some_and(|s| !s.contains(b));
        let aa = avoid_set.contains(a);
        let ab = avoid_set.contains(b);
        let va = req.scores.get(*a).copied().unwrap_or_default().variance;
        let vb = req.scores.get(*b).copied().unwrap_or_default().variance;
        sp_a.cmp(&sp_b)
            .then_with(|| aa.cmp(&ab))
            .then_with(|| vb.total_cmp(&va))
            .then_with(|| a.cmp(b))
    });

    let require_min_conf = !req.is_skip && !req.force_random_seed;
    let index = MeanNeighborIndex::build(eligible, req.scores);

    if desired_k == MIN_K {
        return pick_unblocked_unfocused_pair(
            &index,
            req.scores,
            &avoid_set,
            seed_pool_set.as_ref(),
            require_min_conf,
            is_covered,
        );
    }

    if let Some(out) = pick_unblocked_unfocused_tuple(
        &index,
        req.scores,
        &avoid_set,
        seed_pool_set.as_ref(),
        desired_k,
        require_min_conf,
        is_covered,
    ) {
        return Some(out);
    }

    if require_min_conf {
        // Fall back to a single remaining confusable pair instead of dropping confusability.
        return pick_unblocked_unfocused_pair(
            &index,
            req.scores,
            &avoid_set,
            seed_pool_set.as_ref(),
            true,
            is_covered,
        );
    }

    let pool_len = index.eligible.len().min(MAX_FALLBACK_COMBO_POOL);
    let mut indices: Vec<usize> = (0..desired_k).collect();
    for _ in 0..MAX_FALLBACK_COMBO_CHECKS {
        let priority_ids: Vec<String> =
            indices.iter().map(|&i| index.eligible[i].to_owned()).collect();
        let cand = build_selected_from_priority(priority_ids, req.scores);
        if let ClusterCheckOutcome::Accepted(out) = evaluate_cluster(cand, is_covered) {
            return Some(out);
        }
        if !advance_combo_indices(&mut indices, pool_len) {
            break;
        }
    }
    None
}

fn pick_unblocked_unfocused_tuple<F>(
    index: &MeanNeighborIndex<'_>,
    scores: &HashMap<String, Score>,
    avoid_set: &HashSet<&str>,
    seed_pool_set: Option<&HashSet<&str>>,
    desired_k: usize,
    require_min_conf: bool,
    is_covered: &F,
) -> Option<SelectedCluster>
where
    F: Fn(&[String]) -> bool,
{
    let needed = desired_k - 1;
    let seed_limit = if require_min_conf {
        index.eligible.len()
    } else {
        index.eligible.len().min(MAX_FALLBACK_PAIR_SEEDS)
    };
    let mut checks = 0usize;

    for seed_idx in 0..seed_limit {
        let seed = index.eligible[seed_idx];
        if seed_pool_set.is_some_and(|pool| !pool.contains(seed)) {
            continue;
        }
        let peers = index.nearest_peers(
            seed_idx,
            scores,
            avoid_set,
            require_min_conf,
            MAX_FALLBACK_COMBO_POOL,
        );
        if peers.len() < needed {
            continue;
        }
        let mut indices: Vec<usize> = (0..needed).collect();
        while checks < MAX_FALLBACK_COMBO_CHECKS {
            checks += 1;
            let mut priority_ids = Vec::with_capacity(desired_k);
            priority_ids.push(seed.to_owned());
            for &pi in &indices {
                priority_ids.push(index.eligible[peers[pi].0].to_owned());
            }
            let cand = build_selected_from_priority(priority_ids, scores);
            if let ClusterCheckOutcome::Accepted(out) = evaluate_cluster(cand, is_covered) {
                return Some(out);
            }
            if !advance_combo_indices(&mut indices, peers.len()) {
                break;
            }
        }
        if checks >= MAX_FALLBACK_COMBO_CHECKS {
            break;
        }
    }
    None
}

fn pick_unblocked_unfocused_pair<F>(
    index: &MeanNeighborIndex<'_>,
    scores: &HashMap<String, Score>,
    avoid_set: &HashSet<&str>,
    seed_pool_set: Option<&HashSet<&str>>,
    require_min_conf: bool,
    is_covered: &F,
) -> Option<SelectedCluster>
where
    F: Fn(&[String]) -> bool,
{
    let seed_limit = if require_min_conf {
        index.eligible.len()
    } else {
        index.eligible.len().min(MAX_FALLBACK_PAIR_SEEDS)
    };
    let mut candidates: Vec<(u8, f64, usize, usize)> = Vec::new();
    let mut seen_pairs: HashSet<(usize, usize)> = HashSet::new();

    for seed_idx in 0..seed_limit {
        let seed = index.eligible[seed_idx];
        if seed_pool_set.is_some_and(|pool| !pool.contains(seed)) {
            continue;
        }
        let seed_avoid = u8::from(avoid_set.contains(seed));
        let peers = index.nearest_peers(
            seed_idx,
            scores,
            avoid_set,
            require_min_conf,
            MAX_FALLBACK_COMBO_POOL,
        );
        for (peer_idx, peer_avoid, gap) in peers {
            let key = if seed_idx < peer_idx { (seed_idx, peer_idx) } else { (peer_idx, seed_idx) };
            if seen_pairs.insert(key) {
                candidates.push((seed_avoid + u8::from(peer_avoid), gap, seed_idx, peer_idx));
            }
        }
        if candidates.len() >= MAX_FALLBACK_COMBO_CHECKS * 2 {
            break;
        }
    }

    candidates.sort_by(|a, b| {
        a.0.cmp(&b.0)
            .then_with(|| a.1.total_cmp(&b.1))
            .then_with(|| index.eligible[a.2].cmp(index.eligible[b.2]))
            .then_with(|| index.eligible[a.3].cmp(index.eligible[b.3]))
    });

    for (_, _, a_idx, b_idx) in candidates.into_iter().take(MAX_FALLBACK_COMBO_CHECKS) {
        let cand = build_selected_from_priority(
            vec![index.eligible[a_idx].to_owned(), index.eligible[b_idx].to_owned()],
            scores,
        );
        if let ClusterCheckOutcome::Accepted(out) = evaluate_cluster(cand, is_covered) {
            return Some(out);
        }
    }

    if !require_min_conf {
        // Complete fallback sweep when radial neighborhoods were all blocked on Skip/random.
        let pool_len = index.eligible.len().min(MAX_FALLBACK_PAIR_SEEDS);
        let mut checks = 0usize;
        for i in 0..pool_len {
            if seed_pool_set.is_some_and(|pool| !pool.contains(index.eligible[i])) {
                continue;
            }
            for j in (i + 1)..pool_len {
                if checks >= MAX_FALLBACK_COMBO_CHECKS {
                    return None;
                }
                checks += 1;
                let cand = build_selected_from_priority(
                    vec![index.eligible[i].to_owned(), index.eligible[j].to_owned()],
                    scores,
                );
                if let ClusterCheckOutcome::Accepted(out) = evaluate_cluster(cand, is_covered) {
                    return Some(out);
                }
            }
        }
    }
    None
}
