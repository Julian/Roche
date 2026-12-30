use std::collections::{HashMap, HashSet};

use roche_core::UtcDateTime;
use serde::{Deserialize, Serialize};

use super::{
    CatalogService,
    cluster::resolve_effective_rank_kind,
    ep_cache::{EpScoreCache, ScopeOrderingsSnapshot},
};
pub use crate::db::WantQueueSort;
use crate::{
    db::{
        CatalogEntry, CollectionBandQuery, CollectionPageMeta, CollectionSearchFilter,
        CollectionSummary, ComparedMemberStub, EntryDetailView, SearchTerm,
        UnifiedQueueOverviewBatch, search_sql::MatchedCollectionIds,
    },
    domain::{CollectionRole, EntryKind, ListStatusFilter},
    ranking::{
        N_QUANTILES, Score, ZeroSplitBands, cmp_title_id_ascii, rescale_to_quantiles,
        rescale_to_quantiles_with_uncompared, sort_by_score_with_ties,
        split_compared_bands_around_zero_by, tier_label,
    },
    service::AppError,
};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct RankedEntryRow {
    pub rank: usize,
    pub entry: CatalogEntry,
    pub score: Score,
    #[cfg_attr(test, ts(type = "TierLetter | null"))]
    pub tier: Option<char>,
    pub bar_pct: f64,
    #[serde(default)]
    pub added_at: Option<UtcDateTime>,
    #[serde(default)]
    pub is_unranked: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct RankedCollectionView {
    pub collection: CollectionSummary,
    pub is_priority_scope: bool,
    pub comparison_count: usize,
    pub rows: Vec<RankedEntryRow>,
}

/// Filter parameters for server-side status, tier, kind & search filtering over a ranked collection.
#[derive(Debug, Clone, Default)]
pub struct RankedCollectionFilter<'a> {
    pub status: Option<ListStatusFilter>,
    pub tier: Option<char>,
    pub kind: Option<EntryKind>,
    pub query: Option<&'a str>,
}

/// SQL-paginated ranked collection slice containing ONLY the current page's rows while preserving
/// exact full-collection totals, S/A/B/C/D tier distribution, per-kind counts, and ranks.
#[derive(Debug, Clone)]
pub struct RankedCollectionPage {
    pub view: RankedCollectionView,
    pub can_rank: bool,
    pub status_filter: ListStatusFilter,
    pub default_status_filter: ListStatusFilter,
    pub total_matching: usize,
    pub full_total: usize,
    pub all_total: usize,
    pub full_tier_counts: [usize; 5],
    pub kind_counts: Vec<(EntryKind, usize)>,
    pub page_num: usize,
    pub total_pages: usize,
}

/// Summary of an entry's rank, list size, and optional quality tier on a global list.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct EntryListAppearance {
    pub slug: String,
    pub title: String,
    pub rank: Option<usize>,
    pub total: usize,
    #[cfg_attr(test, ts(type = "TierLetter | null"))]
    pub tier: Option<char>,
}

impl CatalogService<'_> {
    /// Returns `true` when `slug_or_id` is rankable and contains at least 2 rankable entries.
    /// Returns `false` for `Starred` and unfiltered mixed-kind non-want manual lists.
    pub async fn can_rank_collection(
        &self,
        slug_or_id: &str,
        want: bool,
    ) -> Result<bool, AppError> {
        Ok(self.repo.is_collection_rankable(slug_or_id, want).await?)
    }

    /// Determines whether an entry of `kind` just logged as `consumed` can immediately enter a
    /// focused k-way ranking session (`Some(default_list_slug)` iff `>= 2` items exist).
    pub async fn rank_target_for_kind_after_consumption(
        &self,
        kind: EntryKind,
    ) -> Result<Option<String>, AppError> {
        let Some(slug) = kind.default_list_slug() else {
            return Ok(None);
        };
        if self.can_rank_collection(slug, false).await? {
            Ok(Some(slug.to_owned()))
        } else {
            Ok(None)
        }
    }

    /// Determines whether an entry just logged as `consumed` can immediately enter a
    /// focused k-way ranking session (`Some(default_list_slug)` iff `>= 2` items exist).
    pub async fn rank_target_after_consumption(
        &self,
        entry: &CatalogEntry,
    ) -> Result<Option<String>, AppError> {
        self.rank_target_for_kind_after_consumption(entry.kind).await
    }

    /// Determines the best ranking list target immediately after finishing a generator draw:
    /// prefers `list_slug_or_id` itself when it has at least 2 rankable members, falling back
    /// to the completed entry's default kind list.
    pub async fn rank_target_after_generator_finish(
        &self,
        list_slug_or_id: &str,
        completed_entry: &CatalogEntry,
    ) -> Result<Option<String>, AppError> {
        if self.can_rank_collection(list_slug_or_id, false).await.unwrap_or(false) {
            return Ok(Some(list_slug_or_id.to_owned()));
        }
        self.rank_target_after_consumption(completed_entry).await
    }

    /// Lightweight lookup resolving `(collection_id, is_priority_scope, scope_collection_id)` for
    /// `slug_or_id` without running EP inference.
    pub async fn resolve_ranking_target(
        &self,
        slug_or_id: &str,
        want: bool,
    ) -> Result<(String, bool, Option<String>), AppError> {
        Ok(self.repo.resolve_ranking_target(slug_or_id, want).await?)
    }

    /// Loads a collection's rankable members, runs (or reuses cached) EP inference for ONLY the
    /// connected components touching this collection, assigns S-D quantile tiers for global lists,
    /// and computes bar widths.
    #[cfg(test)]
    pub async fn get_ranked_collection(
        &self,
        slug_or_id: &str,
        want: bool,
    ) -> Result<RankedCollectionView, AppError> {
        self.get_ranked_collection_filtered(slug_or_id, want, None).await
    }

    /// Same as [`Self::get_ranked_collection`] with an optional [`EntryKind`] filter (also
    /// honoring kind filters implied by legacy `want:<kind>` aliases when `kind_filter` is `None`).
    pub async fn get_ranked_collection_filtered(
        &self,
        slug_or_id: &str,
        want: bool,
        kind_filter: Option<EntryKind>,
    ) -> Result<RankedCollectionView, AppError> {
        let effective_kind = resolve_effective_rank_kind(slug_or_id, want, kind_filter);
        let mut inputs =
            self.repo.load_collection_ranking_inputs(slug_or_id, want, effective_kind).await?;
        let is_priority = inputs.is_priority_scope;
        let member_ids: Vec<String> = inputs.members.iter().map(|m| m.id.clone()).collect();
        let member_set: HashSet<&str> = member_ids.iter().map(String::as_str).collect();

        let scope_id = is_priority.then_some(inputs.collection.id.as_str());
        let scope_snap = self.load_scope_orderings(scope_id).await?;
        let relevant_comparison_count =
            count_relevant_comparisons_with_set(&member_set, &scope_snap.orderings);
        inputs.collection.comparison_count = relevant_comparison_count;

        let compared_in_col: Vec<String> = scope_snap
            .compared_ids
            .iter()
            .filter(|id| member_set.contains(id.as_str()))
            .cloned()
            .collect();
        let scope_scores = self.infer_scores_for_targets(&scope_snap, &compared_in_col).await?;

        let scores: HashMap<String, Score> = member_ids
            .iter()
            .map(|id| (id.clone(), scope_scores.get(id).copied().unwrap_or_default()))
            .collect();
        let tiers_by_id = if !is_priority && relevant_comparison_count > 0 {
            rescale_to_quantiles(&scores, N_QUANTILES)
                .into_iter()
                .map(|(id, q)| (id, tier_label(q)))
                .collect::<HashMap<_, _>>()
        } else {
            HashMap::new()
        };

        let mut sorted_members = inputs.members;
        sort_by_score_with_ties(
            &mut sorted_members,
            &scores,
            |entry| entry.id.as_str(),
            cmp_entry_title_id_ascii,
        );

        let scale = score_scale(&scores);

        let rows: Vec<RankedEntryRow> = sorted_members
            .into_iter()
            .enumerate()
            .map(|(idx, entry)| {
                let score = scores.get(&entry.id).copied().unwrap_or_default();
                let tier = tiers_by_id.get(&entry.id).copied();
                let bar_pct = compute_bar_pct(score.mean, scale);
                let added_at = inputs.added_at_by_id.get(&entry.id).copied();
                RankedEntryRow {
                    rank: idx + 1,
                    entry,
                    score,
                    tier,
                    bar_pct,
                    added_at,
                    is_unranked: false,
                }
            })
            .collect();

        Ok(RankedCollectionView {
            collection: inputs.collection,
            is_priority_scope: is_priority,
            comparison_count: relevant_comparison_count,
            rows,
        })
    }

    /// Loads ONLY the requested page of a ranked collection via banded SQL pagination, never
    /// hydrating thousands of uncompared rows outside the current page and solving EP ONLY for
    /// connected components touching this collection. Out-of-range page numbers clamp cleanly to
    /// `1..=total_pages`.
    pub async fn get_ranked_collection_page(
        &self,
        slug_or_id: &str,
        want: bool,
        filter: &RankedCollectionFilter<'_>,
        requested_page: usize,
        page_size: usize,
    ) -> Result<RankedCollectionPage, AppError> {
        let safe_page_size = page_size.clamp(1, 2_000);
        let (is_priority, scope_id) = self.repo.resolve_ranking_scope(slug_or_id, want).await?;
        let scope_snap = self.load_scope_orderings(scope_id.as_deref()).await?;

        let mut meta = self
            .repo
            .load_collection_page_meta(slug_or_id, want, &scope_snap.compared_ids, &[])
            .await?;

        let (scores, bands) =
            self.compute_page_score_context(&scope_snap, &mut meta, is_priority).await?;
        let can_rank = compute_collection_page_can_rank(
            &meta.collection,
            is_priority,
            filter.kind,
            meta.total_count,
            &meta.kind_counts,
        );
        let status = self
            .resolve_page_status_and_facets(
                &mut meta,
                &scores,
                &scope_snap,
                filter.status,
                is_priority,
            )
            .await?;
        let matcher = self
            .prepare_page_search_matcher(&scores.compared_ids, filter, status.status_narrows_pool)
            .await?;
        let ctx = PageBandContext {
            collection: &meta.collection,
            scores: &scores,
            status: &status,
            matcher: &matcher,
        };
        let band_plan = self.plan_page_bands(&ctx, meta.all_total_count, bands).await?;

        let total_matching = band_plan.total_matching();
        let total_pages = total_matching.max(1).div_ceil(safe_page_size);
        let page_num = requested_page.clamp(1, total_pages);
        let start_idx = page_num.saturating_sub(1).saturating_mul(safe_page_size);
        let end_idx = start_idx.saturating_add(safe_page_size).min(total_matching);

        let page_rows = if start_idx < end_idx {
            self.hydrate_page_rows(&ctx, band_plan, start_idx..end_idx).await?
        } else {
            Vec::new()
        };

        Ok(RankedCollectionPage {
            view: RankedCollectionView {
                collection: meta.collection,
                is_priority_scope: is_priority,
                comparison_count: scores.relevant_comparison_count,
                rows: page_rows,
            },
            can_rank,
            status_filter: status.effective_status,
            default_status_filter: status.default_status,
            total_matching,
            full_total: meta.total_count,
            all_total: meta.all_total_count,
            full_tier_counts: status.full_tier_counts,
            kind_counts: status.display_kind_counts,
            page_num,
            total_pages,
        })
    }

    async fn compute_page_score_context(
        &self,
        scope_snap: &ScopeOrderingsSnapshot,
        meta: &mut CollectionPageMeta,
        is_priority: bool,
    ) -> Result<(PageScoreContext, ZeroSplitBands<ComparedMemberStub>), AppError> {
        let full_total = meta.total_count;
        let compared_members = std::mem::take(&mut meta.compared_members);
        let compared_ids: Vec<String> = compared_members.iter().map(|m| m.id.clone()).collect();
        let relevant_comparison_count =
            count_relevant_comparisons(&compared_ids, &scope_snap.orderings);
        meta.collection.comparison_count = relevant_comparison_count;

        let scope_scores = self.infer_scores_for_targets(scope_snap, &compared_ids).await?;
        let compared_scores = compared_scores_for(compared_ids.iter().cloned(), &scope_scores);
        let uncompared_count = full_total.saturating_sub(compared_members.len());

        let (compared_tiers, uncompared_tier) = if !is_priority && relevant_comparison_count > 0 {
            let q = rescale_to_quantiles_with_uncompared(
                &compared_scores,
                uncompared_count,
                N_QUANTILES,
            );
            let mapped =
                q.compared.into_iter().map(|(id, bucket)| (id, tier_label(bucket))).collect();
            (mapped, q.uncompared.map(tier_label))
        } else {
            (HashMap::new(), None)
        };

        let mut full_tier_counts = [0usize; 5];
        for &t in compared_tiers.values() {
            if let Some(idx) = tier_index(t) {
                full_tier_counts[idx] += 1;
            }
        }
        if let Some(t) = uncompared_tier
            && let Some(idx) = tier_index(t)
        {
            full_tier_counts[idx] += uncompared_count;
        }

        let scale = score_scale(&compared_scores);
        let bands = split_compared_bands_around_zero_by(
            compared_members,
            &compared_scores,
            uncompared_count > 0,
            |e| e.id.as_str(),
            |e| e.title.as_str(),
        );
        let above_band_len = bands.above.len();
        let full_zero_band_total = full_total.saturating_sub(above_band_len + bands.below.len());

        let ctx = PageScoreContext {
            full_total,
            compared_ids,
            relevant_comparison_count,
            compared_scores,
            compared_tiers,
            uncompared_tier,
            uncompared_count,
            full_tier_counts,
            scale,
            above_band_len,
            full_zero_band_total,
        };
        Ok((ctx, bands))
    }

    async fn resolve_page_status_and_facets<'a>(
        &self,
        meta: &mut CollectionPageMeta,
        scores: &PageScoreContext,
        scope_snap: &'a ScopeOrderingsSnapshot,
        requested_status: Option<ListStatusFilter>,
        is_priority: bool,
    ) -> Result<PageStatusContext<'a>, AppError> {
        let default_status = meta.default_status_filter;
        let effective_status = if is_priority {
            ListStatusFilter::All
        } else {
            requested_status.unwrap_or(default_status)
        };
        let is_expanding_to_all = default_status == ListStatusFilter::Engaged
            && effective_status == ListStatusFilter::All;
        let status_narrows_pool = effective_status != default_status && !is_expanding_to_all;
        let pool_status_for_zero =
            if is_expanding_to_all { default_status } else { effective_status };
        let engaged_ids: &'a [String] = if pool_status_for_zero == ListStatusFilter::Engaged
            || default_status == ListStatusFilter::Engaged
        {
            &scope_snap.compared_ids
        } else {
            &[]
        };

        let allowed_compared = if status_narrows_pool {
            Some(
                self.repo
                    .filter_entry_ids_by_status(&scores.compared_ids, effective_status, engaged_ids)
                    .await?,
            )
        } else {
            None
        };

        // Scope tier counts to `effective_status` when the user narrows the ranking pool
        // (e.g. `Finished` or `Started`) so tier filter pills don't advertise counts from other
        // statuses.
        let full_tier_counts =
            if status_narrows_pool && !is_priority && !scores.compared_scores.is_empty() {
                let mut narrowed_tiers = [0usize; 5];
                for (id, &t) in &scores.compared_tiers {
                    if allowed_compared.as_ref().is_none_or(|allowed| allowed.contains(id))
                        && let Some(idx) = tier_index(t)
                    {
                        narrowed_tiers[idx] += 1;
                    }
                }
                if let Some(t) = scores.uncompared_tier
                    && let Some(idx) = tier_index(t)
                    && scores.uncompared_count > 0
                {
                    let all_compared_set: HashSet<String> =
                        scores.compared_ids.iter().cloned().collect();
                    let uncompared_matching = self
                        .repo
                        .count_collection_band_filtered(
                            &meta.collection.id,
                            false,
                            &CollectionBandQuery::ZeroBand {
                                status: effective_status,
                                engaged_compared_ids: engaged_ids,
                                kind_filter: None,
                                search: None,
                                exclude_ids: &all_compared_set,
                            },
                        )
                        .await?;
                    narrowed_tiers[idx] += uncompared_matching;
                }
                narrowed_tiers
            } else {
                scores.full_tier_counts
            };

        let display_kind_counts = if is_expanding_to_all {
            std::mem::take(&mut meta.all_kind_counts)
        } else if status_narrows_pool {
            self.repo
                .load_collection_kind_counts_for_status(
                    &meta.collection.id,
                    is_priority,
                    effective_status,
                    engaged_ids,
                )
                .await?
        } else {
            std::mem::take(&mut meta.kind_counts)
        };

        Ok(PageStatusContext {
            default_status,
            effective_status,
            is_expanding_to_all,
            status_narrows_pool,
            pool_status_for_zero,
            engaged_ids,
            allowed_compared,
            full_tier_counts,
            display_kind_counts,
        })
    }

    async fn prepare_page_search_matcher(
        &self,
        compared_ids: &[String],
        filter: &RankedCollectionFilter<'_>,
        status_narrows_pool: bool,
    ) -> Result<PageSearchMatcher, AppError> {
        let target_tier = filter
            .tier
            .map(|t| t.to_ascii_uppercase())
            .filter(|t| matches!(t, 'S' | 'A' | 'B' | 'C' | 'D'));
        let raw_query = filter.query.map(str::trim).filter(|q| !q.is_empty());
        let search_terms = raw_query.map(crate::db::ItemFilter::tokenize_search_terms);
        let matched_feeds = match search_terms.as_deref() {
            Some(terms) if !terms.is_empty() => self.repo.find_matching_feed_ids(terms).await?,
            _ => MatchedCollectionIds::default(),
        };
        let compared_feed_memberships = if !matched_feeds.any_term.is_empty()
            && !compared_ids.is_empty()
        {
            self.repo.entry_collection_memberships_in(compared_ids, &matched_feeds.any_term).await?
        } else {
            HashMap::new()
        };
        let is_unfiltered = target_tier.is_none()
            && filter.kind.is_none()
            && raw_query.is_none()
            && !status_narrows_pool;

        Ok(PageSearchMatcher {
            target_tier,
            kind: filter.kind,
            search_terms,
            matched_feeds,
            compared_feed_memberships,
            is_unfiltered,
        })
    }

    async fn plan_page_bands(
        &self,
        ctx: &PageBandContext<'_>,
        all_total_count: usize,
        bands: ZeroSplitBands<ComparedMemberStub>,
    ) -> Result<PageBandPlan, AppError> {
        let per_term_feed_sets = ctx.matcher.per_term_feed_sets();
        let stub_matches_filters = |stub: &ComparedMemberStub| -> bool {
            ctx.status.stub_matches_status(&stub.id)
                && stub_matches_kind_and_query(
                    stub,
                    ctx.matcher.kind,
                    ctx.matcher.search_terms.as_deref(),
                    ctx.matcher.compared_feed_memberships.get(&stub.id),
                    &per_term_feed_sets,
                )
                && (ctx.matcher.target_tier.is_none()
                    || ctx.matcher.target_tier == ctx.scores.compared_tiers.get(&stub.id).copied())
        };

        let mut above_filtered: Vec<(usize, String)> = Vec::new();
        for (idx, stub) in bands.above.iter().enumerate() {
            if stub_matches_filters(stub) {
                let rank =
                    if ctx.matcher.is_unfiltered { idx + 1 } else { above_filtered.len() + 1 };
                above_filtered.push((rank, stub.id.clone()));
            }
        }
        let below_candidates: Vec<(usize, String)> = bands
            .below
            .iter()
            .enumerate()
            .filter(|(_, stub)| stub_matches_filters(stub))
            .map(|(idx, stub)| (idx, stub.id.clone()))
            .collect();

        let mut exclude_ids: HashSet<String> =
            HashSet::with_capacity(bands.above.len() + bands.below.len());
        for e in &bands.above {
            exclude_ids.insert(e.id.clone());
        }
        for e in &bands.below {
            exclude_ids.insert(e.id.clone());
        }

        let zero_band = self
            .plan_zero_band(
                ctx,
                bands.zero_compared,
                &mut exclude_ids,
                above_filtered.len(),
                &per_term_feed_sets,
            )
            .await?;

        // 4th band: unengaged & uncompared entries when viewing `status=all` on an engaged-default
        // list.
        let unengaged_total_matching =
            if ctx.status.is_expanding_to_all && ctx.matcher.target_tier.is_none() {
                if ctx.matcher.kind.is_none() && ctx.matcher.search_terms.is_none() {
                    all_total_count.saturating_sub(ctx.scores.full_total)
                } else {
                    let unengaged_query = CollectionBandQuery::Unengaged {
                        engaged_compared_ids: ctx.status.engaged_ids,
                        kind_filter: ctx.matcher.kind,
                        search: ctx.matcher.sql_search(),
                    };
                    self.repo
                        .count_collection_band_filtered(&ctx.collection.id, false, &unengaged_query)
                        .await?
                }
            } else {
                0
            };

        Ok(PageBandPlan {
            above_filtered,
            below_candidates,
            exclude_ids,
            zero_band,
            unengaged_total_matching,
        })
    }

    async fn plan_zero_band(
        &self,
        ctx: &PageBandContext<'_>,
        zero_compared: Vec<ComparedMemberStub>,
        exclude_ids: &mut HashSet<String>,
        above_filtered_len: usize,
        per_term_feed_sets: &[HashSet<&str>],
    ) -> Result<ZeroBandPlan, AppError> {
        if ctx.scores.uncompared_count == 0 {
            return Ok(ZeroBandPlan::NearZeroOnly(Vec::new()));
        }
        let uncompared_matches_tier = ctx.matcher.target_tier.is_none()
            || ctx.matcher.target_tier == ctx.scores.uncompared_tier;
        if uncompared_matches_tier {
            if let Some(t) = ctx.matcher.target_tier {
                for e in &zero_compared {
                    let row_tier = ctx
                        .scores
                        .compared_tiers
                        .get(&e.id)
                        .copied()
                        .or(ctx.scores.uncompared_tier);
                    if row_tier != Some(t) {
                        exclude_ids.insert(e.id.clone());
                    }
                }
            }
            let z_total = if ctx.matcher.kind.is_none()
                && ctx.matcher.search_terms.is_none()
                && !ctx.status.status_narrows_pool
            {
                ctx.scores.full_total.saturating_sub(exclude_ids.len())
            } else {
                self.repo
                    .count_collection_band_filtered(
                        &ctx.collection.id,
                        false,
                        &CollectionBandQuery::ZeroBand {
                            status: ctx.status.pool_status_for_zero,
                            engaged_compared_ids: ctx.status.engaged_ids,
                            kind_filter: ctx.matcher.kind,
                            search: ctx.matcher.sql_search(),
                            exclude_ids,
                        },
                    )
                    .await?
            };
            return Ok(ZeroBandPlan::Sql { total: z_total });
        }

        // Uncompared zero-band entries are excluded by tier filter; sort matching near-zero
        // compared entries BEFORE assigning filtered ordinal ranks.
        let mut matched_stubs: Vec<ComparedMemberStub> = zero_compared
            .into_iter()
            .filter(|e| {
                let row_tier =
                    ctx.scores.compared_tiers.get(&e.id).copied().or(ctx.scores.uncompared_tier);
                row_tier == ctx.matcher.target_tier
                    && ctx.status.stub_matches_status(&e.id)
                    && stub_matches_kind_and_query(
                        e,
                        ctx.matcher.kind,
                        ctx.matcher.search_terms.as_deref(),
                        ctx.matcher.compared_feed_memberships.get(&e.id),
                        per_term_feed_sets,
                    )
            })
            .collect();
        matched_stubs.sort_by(cmp_stub_title_id_ascii);
        let matched_near_zero: Vec<(usize, String)> = matched_stubs
            .into_iter()
            .enumerate()
            .map(|(i, e)| (above_filtered_len + i + 1, e.id))
            .collect();
        Ok(ZeroBandPlan::NearZeroOnly(matched_near_zero))
    }

    async fn slice_page_bands(
        &self,
        ctx: &PageBandContext<'_>,
        mut plan: PageBandPlan,
        window: std::ops::Range<usize>,
    ) -> Result<PageBandSlices, AppError> {
        let above_len = plan.above_filtered.len();
        let above = band_window_overlap(&window, 0, above_len)
            .map_or_else(Vec::new, |(off, lim)| {
                plan.above_filtered.drain(off..(off + lim)).collect()
            });

        let zero_start_global = above_len;
        let zero_total = plan.zero_band.total();
        let mut near_zero: Vec<(usize, String)> = Vec::new();
        let mut zero_sql: Vec<(usize, CatalogEntry, Option<UtcDateTime>)> = Vec::new();
        if let Some((z_offset, z_limit)) =
            band_window_overlap(&window, zero_start_global, zero_total)
        {
            match plan.zero_band {
                ZeroBandPlan::NearZeroOnly(mut near_only) => {
                    let take_end = (z_offset + z_limit).min(near_only.len());
                    if z_offset < take_end {
                        near_zero.extend(near_only.drain(z_offset..take_end));
                    }
                }
                ZeroBandPlan::Sql { .. } => {
                    let zero_entries = self
                        .repo
                        .load_collection_band_slice_with_added_at(
                            &ctx.collection.id,
                            false,
                            &CollectionBandQuery::ZeroBand {
                                status: ctx.status.pool_status_for_zero,
                                engaged_compared_ids: ctx.status.engaged_ids,
                                kind_filter: ctx.matcher.kind,
                                search: ctx.matcher.sql_search(),
                                exclude_ids: &plan.exclude_ids,
                            },
                            z_limit,
                            z_offset,
                        )
                        .await?;
                    for (i, (entry, added_at)) in zero_entries.into_iter().enumerate() {
                        let rank = if ctx.matcher.is_unfiltered {
                            ctx.scores.above_band_len + z_offset + i + 1
                        } else {
                            zero_start_global + z_offset + i + 1
                        };
                        zero_sql.push((rank, entry, added_at));
                    }
                }
            }
        }

        let below_start_global = zero_start_global + zero_total;
        let below_len = plan.below_candidates.len();
        let mut below: Vec<(usize, String)> = Vec::new();
        if let Some((b_offset, b_limit)) =
            band_window_overlap(&window, below_start_global, below_len)
        {
            let take_end = (b_offset + b_limit).min(below_len);
            if b_offset < take_end {
                for (i, (global_idx, id)) in
                    plan.below_candidates.drain(b_offset..take_end).enumerate()
                {
                    let rank = if ctx.matcher.is_unfiltered {
                        ctx.scores.above_band_len + ctx.scores.full_zero_band_total + global_idx + 1
                    } else {
                        below_start_global + b_offset + i + 1
                    };
                    below.push((rank, id));
                }
            }
        }

        let below_end_global = below_start_global + below_len;
        let mut unengaged_sql: Vec<(usize, CatalogEntry, Option<UtcDateTime>)> = Vec::new();
        if let Some((u_offset, u_limit)) =
            band_window_overlap(&window, below_end_global, plan.unengaged_total_matching)
        {
            let unengaged_query = CollectionBandQuery::Unengaged {
                engaged_compared_ids: ctx.status.engaged_ids,
                kind_filter: ctx.matcher.kind,
                search: ctx.matcher.sql_search(),
            };
            let unengaged_entries = self
                .repo
                .load_collection_band_slice_with_added_at(
                    &ctx.collection.id,
                    false,
                    &unengaged_query,
                    u_limit,
                    u_offset,
                )
                .await?;
            for (i, (entry, added_at)) in unengaged_entries.into_iter().enumerate() {
                let rank = below_end_global + u_offset + i + 1;
                unengaged_sql.push((rank, entry, added_at));
            }
        }

        Ok(PageBandSlices { above, near_zero, zero_sql, below, unengaged_sql })
    }

    async fn hydrate_page_rows(
        &self,
        ctx: &PageBandContext<'_>,
        plan: PageBandPlan,
        window: std::ops::Range<usize>,
    ) -> Result<Vec<RankedEntryRow>, AppError> {
        let mut page_rows = Vec::with_capacity(window.end.saturating_sub(window.start));
        let slices = self.slice_page_bands(ctx, plan, window).await?;

        // Hydrate full `CatalogEntry` + `added_at` ONLY for compared members on this page.
        let needed_compared_ids: Vec<String> = slices
            .above
            .iter()
            .chain(slices.near_zero.iter())
            .chain(slices.below.iter())
            .map(|(_, id)| id.clone())
            .collect();
        let manual_col_id = (!ctx.collection.is_dynamic()).then_some(ctx.collection.id.as_str());
        let (mut hydrated_entries, added_at_by_id) = if needed_compared_ids.is_empty() {
            (HashMap::new(), HashMap::new())
        } else {
            self.repo.load_entries_with_added_at_by_ids(manual_col_id, &needed_compared_ids).await?
        };

        for (rank, id) in slices.above {
            if let Some(entry) = hydrated_entries.remove(&id) {
                let added_at = added_at_by_id.get(&entry.id).copied();
                page_rows.push(ctx.scores.make_row(rank, entry, added_at));
            }
        }
        for (rank, id) in slices.near_zero {
            if let Some(entry) = hydrated_entries.remove(&id) {
                let added_at = added_at_by_id.get(&entry.id).copied();
                page_rows.push(ctx.scores.make_row(rank, entry, added_at));
            }
        }
        for (rank, entry, added_at) in slices.zero_sql {
            page_rows.push(ctx.scores.make_row(rank, entry, added_at));
        }
        for (rank, id) in slices.below {
            if let Some(entry) = hydrated_entries.remove(&id) {
                let added_at = added_at_by_id.get(&entry.id).copied();
                page_rows.push(ctx.scores.make_row(rank, entry, added_at));
            }
        }
        for (rank, entry, added_at) in slices.unengaged_sql {
            page_rows.push(RankedEntryRow {
                rank,
                entry,
                score: Score::default(),
                tier: None,
                bar_pct: 50.0,
                added_at,
                is_unranked: true,
            });
        }

        Ok(page_rows)
    }

    /// Loads page 1 of the single canonical `Queue` (`WANT_TO_READ_COLLECTION_ID`) in one
    /// consistent read transaction, returning a populated `RankedCollectionView` even when the
    /// queue is empty.
    pub async fn load_unified_queue_overview(
        &self,
        page_size: usize,
        sort: WantQueueSort,
    ) -> Result<RankedCollectionView, AppError> {
        let safe_page_size = page_size.clamp(1, 2_000);
        let generation = self.ep_cache.map_or(0, EpScoreCache::allocate_generation);
        let batch = self.repo.load_unified_queue_overview_batch(safe_page_size, sort).await?;
        if batch.total_count == 0 {
            return Ok(RankedCollectionView {
                collection: batch.collection,
                is_priority_scope: true,
                comparison_count: 0,
                rows: Vec::new(),
            });
        }
        self.build_unified_queue_view(batch, generation, safe_page_size, sort).await
    }

    async fn build_unified_queue_view(
        &self,
        batch: UnifiedQueueOverviewBatch,
        generation: u64,
        safe_page_size: usize,
        sort: WantQueueSort,
    ) -> Result<RankedCollectionView, AppError> {
        let mut collection = batch.collection;
        let scope_snap = self
            .build_or_reuse_scope_snapshot(
                Some(&collection.id),
                batch.revision,
                generation,
                batch.orderings,
            )
            .await?;
        let compared_ids: Vec<String> =
            batch.compared_members.iter().map(|m| m.id.clone()).collect();
        let relevant_comparison_count =
            count_relevant_comparisons(&compared_ids, &scope_snap.orderings);
        let scope_scores = self.infer_scores_for_targets(&scope_snap, &compared_ids).await?;
        let compared_scores = compared_scores_for(compared_ids, &scope_scores);
        let uncompared_count = batch.total_count.saturating_sub(batch.compared_members.len());
        let scale = score_scale(&compared_scores);
        let added_at_by_id = batch.added_at_by_id;

        let ordered_entries = order_want_queue_entries(
            sort,
            batch.compared_members,
            batch.uncompared_slice,
            &compared_scores,
            uncompared_count,
            &added_at_by_id,
            safe_page_size,
        );

        let rows: Vec<RankedEntryRow> = ordered_entries
            .into_iter()
            .enumerate()
            .map(|(idx, entry)| {
                let score = compared_scores.get(&entry.id).copied().unwrap_or_default();
                let bar_pct = compute_bar_pct(score.mean, scale);
                let added_at = added_at_by_id.get(&entry.id).copied();
                RankedEntryRow {
                    rank: idx + 1,
                    entry,
                    score,
                    tier: None,
                    bar_pct,
                    added_at,
                    is_unranked: false,
                }
            })
            .collect();

        collection.member_count = batch.total_count;
        collection.comparison_count = relevant_comparison_count;
        Ok(RankedCollectionView {
            collection,
            is_priority_scope: true,
            comparison_count: relevant_comparison_count,
            rows,
        })
    }

    /// Computes quality tier letters (`S`..`D`) for a heterogeneous set of entries across their
    /// default kind lists using a single batched `ReadTx`, cached component-level EP inference,
    /// and uncompared quantile folding (without hydrating uncompared catalog entries or solving
    /// unrelated components).
    pub async fn load_tiers_for_entries(&self, entries: &[CatalogEntry]) -> HashMap<String, char> {
        let mut slugs: Vec<&'static str> = entries
            .iter()
            .filter(|e| e.kind != EntryKind::Song)
            .filter_map(|e| e.kind.default_list_slug())
            .collect();
        slugs.sort_unstable();
        slugs.dedup();
        if slugs.is_empty() {
            return HashMap::new();
        }
        let scope = match self.load_scope_orderings(None).await {
            Ok(scope) => scope,
            Err(err) => {
                tracing::warn!(error = %err, "Failed to load global ranking orderings for tiers");
                return HashMap::new();
            }
        };
        let entry_ids_by_slug: HashMap<&'static str, Vec<String>> = {
            let mut map: HashMap<&'static str, Vec<String>> = HashMap::new();
            for e in entries {
                if e.kind != EntryKind::Song
                    && let Some(sl) = e.kind.default_list_slug()
                {
                    map.entry(sl).or_default().push(e.id.clone());
                }
            }
            map
        };
        let slug_targets: Vec<(&str, &[String])> = slugs
            .iter()
            .filter_map(|&slug| entry_ids_by_slug.get(slug).map(|ids| (slug, ids.as_slice())))
            .collect();
        let mut inputs_by_slug = match self
            .repo
            .load_default_kind_list_tier_inputs(&slug_targets, &scope.compared_ids)
            .await
        {
            Ok(inputs) => inputs,
            Err(err) => {
                tracing::warn!(error = %err, "Failed to load default kind list tier inputs");
                return HashMap::new();
            }
        };
        let mut tiers = HashMap::new();
        for slug in slugs {
            let Some(target_ids) = entry_ids_by_slug.get(slug) else {
                continue;
            };
            let Some(input) = inputs_by_slug.remove(slug) else {
                continue;
            };
            if input.total_count == 0
                || count_relevant_comparisons(&input.compared_ids, &scope.orderings) == 0
            {
                continue;
            }
            let scope_scores =
                match self.infer_scores_for_targets(&scope, &input.compared_ids).await {
                    Ok(scores) => scores,
                    Err(err) => {
                        tracing::warn!(
                            slug,
                            error = %err,
                            "Failed to infer ranking scores for default kind list tiers"
                        );
                        continue;
                    }
                };
            let compared_scores = compared_scores_for(input.compared_ids, &scope_scores);
            let uncompared_count = input.total_count.saturating_sub(compared_scores.len());
            let q = rescale_to_quantiles_with_uncompared(
                &compared_scores,
                uncompared_count,
                N_QUANTILES,
            );
            let uncompared_tier = q.uncompared.map(tier_label);
            for eid in target_ids {
                // Only assign a tier to entries that actually belong to the list (e.g. engaged
                // entries for default kind lists), never unengaged discography items.
                if !input.present_member_ids.contains(eid) {
                    continue;
                }
                let letter =
                    q.compared.get(eid.as_str()).copied().map(tier_label).or(uncompared_tier);
                if let Some(t) = letter {
                    tiers.entry(eid.clone()).or_insert(t);
                }
            }
        }
        tiers
    }

    /// Computes an entry's rank, list total, and optional S-D tier across its default kind list
    /// and all parent global lists using a **single** global EP inference pass without hydrating
    /// uncompared list members.
    pub async fn load_entry_ranked_appearances(
        &self,
        detail: &EntryDetailView,
    ) -> Vec<EntryListAppearance> {
        let mut candidate_keys: Vec<String> = Vec::new();
        if let Some(default_slug) = detail.entry.kind.default_list_slug() {
            candidate_keys.push(default_slug.to_owned());
        }
        for parent in &detail.parents {
            if parent.kind == EntryKind::Collection
                && parent.id != roche_core::identity::STARRED_COLLECTION_ID
            {
                candidate_keys.push(parent.id.clone());
            }
        }
        if candidate_keys.is_empty() {
            return Vec::new();
        }

        let Ok(scope) = self.load_scope_orderings(None).await else {
            return Vec::new();
        };

        let mut seen_col_ids: HashSet<String> = HashSet::new();
        let mut out = Vec::new();
        for key in candidate_keys {
            if let Some(appearance) = self
                .compute_entry_appearance_in_collection(detail, &key, &scope, &mut seen_col_ids)
                .await
            {
                out.push(appearance);
            }
        }
        out
    }

    async fn compute_entry_appearance_in_collection(
        &self,
        detail: &EntryDetailView,
        key: &str,
        scope: &ScopeOrderingsSnapshot,
        seen_col_ids: &mut HashSet<String>,
    ) -> Option<EntryListAppearance> {
        // Only show genuine global Lists (`List` / `System`), never `Want`, `Tag`, or `Feed`.
        let meta = self
            .repo
            .load_collection_page_meta(
                key,
                false,
                &scope.compared_ids,
                std::slice::from_ref(&detail.entry.id),
            )
            .await
            .ok()?;
        if !matches!(meta.collection.role, CollectionRole::List | CollectionRole::System)
            || meta.collection.id == roche_core::identity::STARRED_COLLECTION_ID
            || !meta.present_in_full_ids.contains(&detail.entry.id)
            || !seen_col_ids.insert(meta.collection.id.clone())
        {
            return None;
        }

        let total = meta.total_count;
        if !meta.present_member_ids.contains(&detail.entry.id) {
            return Some(EntryListAppearance {
                slug: meta.collection.slug.unwrap_or(meta.collection.id),
                title: meta.collection.title,
                rank: None,
                total,
                tier: None,
            });
        }

        let engaged_ids: &[String] = if meta.default_status_filter == ListStatusFilter::Engaged {
            &scope.compared_ids
        } else {
            &[]
        };
        let compared_ids: Vec<String> =
            meta.compared_members.iter().map(|m| m.id.clone()).collect();
        let has_relevant_comp = count_relevant_comparisons(&compared_ids, &scope.orderings) > 0;
        let global_scores = self.infer_scores_for_targets(scope, &compared_ids).await.ok()?;
        let compared_scores = compared_scores_for(compared_ids, &global_scores);
        let uncompared_count = total.saturating_sub(meta.compared_members.len());
        let tier = if has_relevant_comp {
            let q = rescale_to_quantiles_with_uncompared(
                &compared_scores,
                uncompared_count,
                N_QUANTILES,
            );
            q.compared.get(&detail.entry.id).copied().or(q.uncompared).map(tier_label)
        } else {
            None
        };

        let bands = split_compared_bands_around_zero_by(
            meta.compared_members,
            &compared_scores,
            uncompared_count > 0,
            |e| e.id.as_str(),
            |e| e.title.as_str(),
        );
        let rank = self
            .resolve_entry_rank_in_bands(
                detail,
                key,
                &bands,
                total,
                meta.default_status_filter,
                engaged_ids,
            )
            .await;

        Some(EntryListAppearance {
            slug: meta.collection.slug.unwrap_or(meta.collection.id),
            title: meta.collection.title,
            rank: Some(rank.clamp(1, total.max(1))),
            total,
            tier,
        })
    }

    async fn resolve_entry_rank_in_bands(
        &self,
        detail: &EntryDetailView,
        key: &str,
        bands: &ZeroSplitBands<ComparedMemberStub>,
        total: usize,
        default_status_filter: ListStatusFilter,
        engaged_ids: &[String],
    ) -> usize {
        let zero_band_total = total.saturating_sub(bands.above.len() + bands.below.len());
        if let Some(idx) = bands.above.iter().position(|e| e.id == detail.entry.id) {
            return idx + 1;
        }
        if let Some(idx) = bands.below.iter().position(|e| e.id == detail.entry.id) {
            return bands.above.len() + zero_band_total + idx + 1;
        }
        let all_before = self
            .repo
            .count_collection_entries_alpha_before(
                key,
                false,
                default_status_filter,
                engaged_ids,
                None,
                &detail.entry.title,
                &detail.entry.id,
            )
            .await
            .unwrap_or(0);
        let non_zero_before = bands
            .above
            .iter()
            .chain(bands.below.iter())
            .filter(|e| {
                cmp_title_id_ascii(&e.title, &e.id, &detail.entry.title, &detail.entry.id).is_lt()
            })
            .count();
        bands.above.len() + all_before.saturating_sub(non_zero_before) + 1
    }
}

struct PageScoreContext {
    full_total: usize,
    compared_ids: Vec<String>,
    relevant_comparison_count: usize,
    compared_scores: HashMap<String, Score>,
    compared_tiers: HashMap<String, char>,
    uncompared_tier: Option<char>,
    uncompared_count: usize,
    full_tier_counts: [usize; 5],
    scale: f64,
    above_band_len: usize,
    full_zero_band_total: usize,
}

impl PageScoreContext {
    fn make_row(
        &self,
        rank: usize,
        entry: CatalogEntry,
        added_at: Option<UtcDateTime>,
    ) -> RankedEntryRow {
        let score = self.compared_scores.get(&entry.id).copied().unwrap_or_default();
        let tier = self.compared_tiers.get(&entry.id).copied().or(self.uncompared_tier);
        let bar_pct = compute_bar_pct(score.mean, self.scale);
        RankedEntryRow { rank, entry, score, tier, bar_pct, added_at, is_unranked: false }
    }
}

struct PageStatusContext<'a> {
    default_status: ListStatusFilter,
    effective_status: ListStatusFilter,
    is_expanding_to_all: bool,
    status_narrows_pool: bool,
    pool_status_for_zero: ListStatusFilter,
    engaged_ids: &'a [String],
    allowed_compared: Option<HashSet<String>>,
    full_tier_counts: [usize; 5],
    display_kind_counts: Vec<(EntryKind, usize)>,
}

impl PageStatusContext<'_> {
    fn stub_matches_status(&self, id: &str) -> bool {
        self.allowed_compared.as_ref().is_none_or(|allowed| allowed.contains(id))
    }
}

struct PageSearchMatcher {
    target_tier: Option<char>,
    kind: Option<EntryKind>,
    search_terms: Option<Vec<SearchTerm>>,
    matched_feeds: MatchedCollectionIds,
    compared_feed_memberships: HashMap<String, HashSet<String>>,
    is_unfiltered: bool,
}

impl PageSearchMatcher {
    fn per_term_feed_sets(&self) -> Vec<HashSet<&str>> {
        self.matched_feeds
            .per_term
            .iter()
            .map(|ids| ids.iter().map(String::as_str).collect())
            .collect()
    }

    fn sql_search(&self) -> Option<CollectionSearchFilter<'_>> {
        self.search_terms
            .as_deref()
            .map(|terms| CollectionSearchFilter { terms, matched_feeds: &self.matched_feeds })
    }
}

enum ZeroBandPlan {
    Sql { total: usize },
    NearZeroOnly(Vec<(usize, String)>),
}

impl ZeroBandPlan {
    const fn total(&self) -> usize {
        match self {
            Self::Sql { total } => *total,
            Self::NearZeroOnly(rows) => rows.len(),
        }
    }
}

struct PageBandPlan {
    above_filtered: Vec<(usize, String)>,
    below_candidates: Vec<(usize, String)>,
    exclude_ids: HashSet<String>,
    zero_band: ZeroBandPlan,
    unengaged_total_matching: usize,
}

impl PageBandPlan {
    const fn total_matching(&self) -> usize {
        self.above_filtered.len()
            + self.zero_band.total()
            + self.below_candidates.len()
            + self.unengaged_total_matching
    }
}

struct PageBandContext<'a> {
    collection: &'a CollectionSummary,
    scores: &'a PageScoreContext,
    status: &'a PageStatusContext<'a>,
    matcher: &'a PageSearchMatcher,
}

struct PageBandSlices {
    above: Vec<(usize, String)>,
    near_zero: Vec<(usize, String)>,
    zero_sql: Vec<(usize, CatalogEntry, Option<UtcDateTime>)>,
    below: Vec<(usize, String)>,
    unengaged_sql: Vec<(usize, CatalogEntry, Option<UtcDateTime>)>,
}

const fn band_window_overlap(
    window: &std::ops::Range<usize>,
    band_start: usize,
    band_len: usize,
) -> Option<(usize, usize)> {
    let band_end = band_start.saturating_add(band_len);
    if band_len == 0 || window.end <= band_start || window.start >= band_end {
        return None;
    }
    let offset = window.start.saturating_sub(band_start);
    let overlap_start = if window.start > band_start { window.start } else { band_start };
    let overlap_end = if window.end < band_end { window.end } else { band_end };
    let limit = overlap_end.saturating_sub(overlap_start);
    if limit == 0 { None } else { Some((offset, limit)) }
}

fn score_scale(scores: &HashMap<String, Score>) -> f64 {
    let max_abs =
        scores.values().map(|s| s.mean.abs()).filter(|v| v.is_finite()).fold(0.0_f64, f64::max);
    if max_abs > 0.0 { max_abs } else { 1.0 }
}

fn compute_bar_pct(mean: f64, scale: f64) -> f64 {
    ((mean / scale + 1.0) * 50.0).clamp(2.0, 100.0)
}

fn compared_scores_for(
    ids: impl IntoIterator<Item = String>,
    scope_scores: &HashMap<String, Score>,
) -> HashMap<String, Score> {
    ids.into_iter()
        .map(|id| {
            let score = scope_scores.get(&id).copied().unwrap_or_default();
            (id, score)
        })
        .collect()
}

fn order_want_queue_entries(
    sort: WantQueueSort,
    compared_members: Vec<CatalogEntry>,
    uncompared_slice: Vec<CatalogEntry>,
    compared_scores: &HashMap<String, Score>,
    uncompared_count: usize,
    added_at_by_id: &HashMap<String, UtcDateTime>,
    limit: usize,
) -> Vec<CatalogEntry> {
    match sort {
        WantQueueSort::Priority => {
            let bands = split_compared_bands_around_zero(
                compared_members,
                compared_scores,
                uncompared_count > 0,
            );
            let mut zero_entries = bands.zero_compared;
            zero_entries.extend(uncompared_slice);
            zero_entries.sort_by(cmp_entry_title_id_ascii);
            bands.above.into_iter().chain(zero_entries).chain(bands.below).take(limit).collect()
        }
        WantQueueSort::AddedDesc => {
            let mut combined = compared_members;
            combined.extend(uncompared_slice);
            combined.sort_by(|a, b| {
                cmp_added_desc(
                    a,
                    added_at_by_id.get(&a.id).copied(),
                    b,
                    added_at_by_id.get(&b.id).copied(),
                )
            });
            combined.truncate(limit);
            combined
        }
        WantQueueSort::PublishedDesc => {
            let mut combined = compared_members;
            combined.extend(uncompared_slice);
            combined.sort_by(|a, b| {
                cmp_published_desc(
                    a,
                    added_at_by_id.get(&a.id).copied(),
                    b,
                    added_at_by_id.get(&b.id).copied(),
                )
            });
            combined.truncate(limit);
            combined
        }
        WantQueueSort::TitleAsc => {
            let mut combined = compared_members;
            combined.extend(uncompared_slice);
            combined.sort_by(cmp_entry_title_id_ascii);
            combined.truncate(limit);
            combined
        }
    }
}

pub(super) fn count_relevant_comparisons(
    member_ids: &[String],
    orderings: &[Vec<Vec<String>>],
) -> usize {
    let member_set: HashSet<&str> = member_ids.iter().map(String::as_str).collect();
    count_relevant_comparisons_with_set(&member_set, orderings)
}

pub(super) fn count_relevant_comparisons_with_set(
    member_set: &HashSet<&str>,
    orderings: &[Vec<Vec<String>>],
) -> usize {
    orderings
        .iter()
        .filter(|ord| ord.iter().flat_map(|g| g.iter()).any(|id| member_set.contains(id.as_str())))
        .count()
}

const fn tier_index(tier: char) -> Option<usize> {
    match tier {
        'S' => Some(0),
        'A' => Some(1),
        'B' => Some(2),
        'C' => Some(3),
        'D' => Some(4),
        _ => None,
    }
}

/// Partitions compared members into strictly-above, tied-with-0.0, and strictly-below bands
/// matching the exact descending tie-chaining behavior of [`sort_by_score_with_ties`].
pub(super) fn split_compared_bands_around_zero(
    compared_members: Vec<CatalogEntry>,
    scores: &HashMap<String, Score>,
    has_uncompared: bool,
) -> ZeroSplitBands<CatalogEntry> {
    split_compared_bands_around_zero_by(
        compared_members,
        scores,
        has_uncompared,
        |e| e.id.as_str(),
        |e| e.title.as_str(),
    )
}

pub(super) fn cmp_entry_title_id_ascii(a: &CatalogEntry, b: &CatalogEntry) -> std::cmp::Ordering {
    cmp_title_id_ascii(&a.title, &a.id, &b.title, &b.id)
}

fn cmp_added_desc(
    a: &CatalogEntry,
    a_added: Option<UtcDateTime>,
    b: &CatalogEntry,
    b_added: Option<UtcDateTime>,
) -> std::cmp::Ordering {
    b_added
        .cmp(&a_added)
        .then_with(|| b.created_at.cmp(&a.created_at))
        .then_with(|| b.id.cmp(&a.id))
}

fn cmp_published_desc(
    a: &CatalogEntry,
    a_added: Option<UtcDateTime>,
    b: &CatalogEntry,
    b_added: Option<UtcDateTime>,
) -> std::cmp::Ordering {
    let a_year = a.release_year.or_else(|| a.published_at.map(UtcDateTime::year));
    let b_year = b.release_year.or_else(|| b.published_at.map(UtcDateTime::year));
    b_year
        .cmp(&a_year)
        .then_with(|| b.published_at.cmp(&a.published_at))
        .then_with(|| b_added.cmp(&a_added))
        .then_with(|| b.id.cmp(&a.id))
}

fn cmp_stub_title_id_ascii(a: &ComparedMemberStub, b: &ComparedMemberStub) -> std::cmp::Ordering {
    cmp_title_id_ascii(&a.title, &a.id, &b.title, &b.id)
}

fn stub_matches_kind_and_query(
    entry: &ComparedMemberStub,
    kind: Option<EntryKind>,
    search_terms: Option<&[crate::db::SearchTerm]>,
    entry_feed_ids: Option<&HashSet<String>>,
    per_term_feed_sets: &[HashSet<&str>],
) -> bool {
    if let Some(k) = kind
        && entry.kind != k
    {
        return false;
    }
    let Some(terms) = search_terms else {
        return true;
    };
    if terms.is_empty() {
        return false;
    }
    let mut title_haystacks = Vec::with_capacity(2);
    crate::db::search_sql::push_plain_and_raw_variants(&mut title_haystacks, &entry.title, true);
    let folded_creators: Vec<String> = entry
        .creators
        .iter()
        .map(|c| {
            crate::db::search_sql::normalize_folded_whitespace(
                &roche_core::math::strip_inline_math_delimiters(c),
            )
        })
        .collect();
    let year_str = entry.release_year.map(|y| y.to_string());
    terms.iter().enumerate().all(|(idx, term)| {
        let feed_hit = entry_feed_ids.is_some_and(|fids| {
            per_term_feed_sets
                .get(idx)
                .is_some_and(|pt| fids.iter().any(|fid| pt.contains(fid.as_str())))
        });
        if feed_hit {
            return true;
        }
        let needle = term.folded_token.as_str();
        title_haystacks.iter().any(|h| h.contains(needle))
            || folded_creators.iter().any(|c| c.contains(needle))
            || year_str.as_deref().is_some_and(|y| y.contains(needle))
    })
}

fn compute_collection_page_can_rank(
    collection: &CollectionSummary,
    is_priority: bool,
    active_kind: Option<EntryKind>,
    full_total: usize,
    rankable_kind_counts: &[(EntryKind, usize)],
) -> bool {
    if collection.id == roche_core::identity::STARRED_COLLECTION_ID {
        return false;
    }
    if let Some(kind) = active_kind {
        return rankable_kind_counts
            .iter()
            .find_map(|&(k, count)| (k == kind).then_some(count))
            .unwrap_or(0)
            >= 2;
    }
    if !is_priority && !collection.is_dynamic() {
        return rankable_kind_counts.len() == 1 && full_total >= 2;
    }
    full_total >= 2
}
