use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Datelike, Utc};
use serde::{Deserialize, Serialize};

use super::{CatalogService, ep_cache::EpScoreCache};
pub use crate::db::WantQueueSort;
use crate::{
    db::{CatalogEntry, CollectionSummary, ComparedMemberStub, EntryDetailView},
    domain::{CollectionRole, EntryKind, ListStatusFilter},
    ranking::{
        MEAN_TIE_EPSILON, N_QUANTILES, Score, rescale_to_quantiles,
        rescale_to_quantiles_with_uncompared, sort_by_score_with_ties, tier_label,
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
    pub added_at: Option<DateTime<Utc>>,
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

pub(super) struct ZeroSplitBands<T = CatalogEntry> {
    pub(super) above: Vec<T>,
    pub(super) zero_compared: Vec<T>,
    pub(super) below: Vec<T>,
}

enum BandItem<T> {
    Compared(T),
    UncomparedMarker,
}

impl CatalogService<'_> {
    /// Returns `true` when `slug_or_id` contains at least 2 rankable entries.
    pub async fn can_rank_collection(
        &self,
        slug_or_id: &str,
        want: bool,
    ) -> Result<bool, AppError> {
        Ok(self.repo.count_rankable_members(slug_or_id, want).await? >= 2)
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

    /// Lightweight lookup resolving whether `slug_or_id` ranks in priority (want) scope or global
    /// scope without running EP inference.
    pub async fn resolve_ranking_scope(
        &self,
        slug_or_id: &str,
        want: bool,
    ) -> Result<(bool, Option<String>), AppError> {
        Ok(self.repo.resolve_ranking_scope(slug_or_id, want).await?)
    }

    /// Loads a collection's rankable members, runs (or reuses cached) EP inference for ONLY the
    /// connected components touching this collection, assigns S-D quantile tiers for global lists,
    /// and computes bar widths.
    pub async fn get_ranked_collection(
        &self,
        slug_or_id: &str,
        want: bool,
    ) -> Result<RankedCollectionView, AppError> {
        let mut inputs = self.repo.load_collection_ranking_inputs(slug_or_id, want).await?;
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

        let max_abs =
            scores.values().map(|s| s.mean.abs()).filter(|v| v.is_finite()).fold(0.0_f64, f64::max);
        let scale = if max_abs > 0.0 { max_abs } else { 1.0 };

        let rows: Vec<RankedEntryRow> = sorted_members
            .into_iter()
            .enumerate()
            .map(|(idx, entry)| {
                let score = scores.get(&entry.id).copied().unwrap_or_default();
                let tier = tiers_by_id.get(&entry.id).copied();
                let bar_pct = ((score.mean / scale + 1.0) * 50.0).clamp(2.0, 100.0);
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
    /// connected components touching this collection.
    ///
    /// When `clamp_page` is `true` (Web SSR), out-of-range page numbers clamp to `1..=total_pages`.
    /// When `clamp_page` is `false` (REST API), requesting `page > total_pages` returns empty rows
    /// so clients paging until `rows.is_empty()` terminate cleanly.
    #[allow(clippy::too_many_lines)]
    pub async fn get_ranked_collection_page(
        &self,
        slug_or_id: &str,
        want: bool,
        filter: &RankedCollectionFilter<'_>,
        requested_page: usize,
        page_size: usize,
        clamp_page: bool,
    ) -> Result<RankedCollectionPage, AppError> {
        let safe_page_size = page_size.clamp(1, 2_000);
        let (is_priority, scope_id) = self.repo.resolve_ranking_scope(slug_or_id, want).await?;
        let scope_snap = self.load_scope_orderings(scope_id.as_deref()).await?;

        let mut meta = self
            .repo
            .load_collection_page_meta(slug_or_id, want, &scope_snap.compared_ids, &[])
            .await?;

        let full_total = meta.total_count;
        let compared_ids_in_col: Vec<String> =
            meta.compared_members.iter().map(|m| m.id.clone()).collect();
        let relevant_comparison_count =
            count_relevant_comparisons(&compared_ids_in_col, &scope_snap.orderings);
        meta.collection.comparison_count = relevant_comparison_count;

        let scope_scores = self.infer_scores_for_targets(&scope_snap, &compared_ids_in_col).await?;

        let compared_scores: HashMap<String, Score> = meta
            .compared_members
            .iter()
            .map(|m| (m.id.clone(), scope_scores.get(&m.id).copied().unwrap_or_default()))
            .collect();
        let uncompared_count = full_total.saturating_sub(meta.compared_members.len());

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

        let max_abs = compared_scores
            .values()
            .map(|s| s.mean.abs())
            .filter(|v| v.is_finite())
            .fold(0.0_f64, f64::max);
        let scale = if max_abs > 0.0 { max_abs } else { 1.0 };

        // Partition compared members into exact `sort_by_score_with_ties` bands around 0.0.
        let bands = split_compared_bands_around_zero_by(
            meta.compared_members,
            &compared_scores,
            uncompared_count > 0,
            |e| e.id.as_str(),
            |e| e.title.as_str(),
        );
        let full_zero_band_total = full_total.saturating_sub(bands.above.len() + bands.below.len());

        let default_status = meta.default_status_filter;
        let effective_status = if is_priority {
            ListStatusFilter::All
        } else {
            filter.status.unwrap_or(default_status)
        };
        let is_expanding_to_all = default_status == ListStatusFilter::Engaged
            && effective_status == ListStatusFilter::All;
        let status_narrows_pool = effective_status != default_status && !is_expanding_to_all;
        let pool_status_for_zero =
            if is_expanding_to_all { default_status } else { effective_status };
        let engaged_ids: &[String] = if pool_status_for_zero == ListStatusFilter::Engaged
            || default_status == ListStatusFilter::Engaged
        {
            &scope_snap.compared_ids
        } else {
            &[]
        };

        let allowed_compared: Option<HashSet<String>> = if status_narrows_pool {
            Some(
                self.repo
                    .filter_entry_ids_by_status(&compared_ids_in_col, effective_status, engaged_ids)
                    .await?,
            )
        } else {
            None
        };
        let stub_matches_status =
            |id: &str| allowed_compared.as_ref().is_none_or(|allowed| allowed.contains(id));

        // Scope tier counts to `effective_status` when the user narrows the ranking pool
        // (e.g. `Finished` or `Started`) so tier filter pills don't advertise counts from other
        // statuses.
        if status_narrows_pool && !is_priority && !compared_scores.is_empty() {
            let mut narrowed_tiers = [0usize; 5];
            for (id, &t) in &compared_tiers {
                if stub_matches_status(id)
                    && let Some(idx) = tier_index(t)
                {
                    narrowed_tiers[idx] += 1;
                }
            }
            if let Some(t) = uncompared_tier
                && let Some(idx) = tier_index(t)
                && uncompared_count > 0
            {
                let all_compared_set: HashSet<String> =
                    compared_ids_in_col.iter().cloned().collect();
                let uncompared_matching = self
                    .repo
                    .count_collection_zero_band_filtered(
                        &meta.collection.id,
                        false,
                        effective_status,
                        engaged_ids,
                        None,
                        None,
                        &all_compared_set,
                    )
                    .await?;
                narrowed_tiers[idx] += uncompared_matching;
            }
            full_tier_counts = narrowed_tiers;
        }

        let display_kind_counts = if is_expanding_to_all {
            meta.all_kind_counts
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
            meta.kind_counts
        };

        let target_tier = filter
            .tier
            .map(|t| t.to_ascii_uppercase())
            .filter(|t| matches!(t, 'S' | 'A' | 'B' | 'C' | 'D'));
        let needle = filter
            .query
            .map(str::trim)
            .filter(|q| !q.is_empty())
            .map(|q| q.chars().take(256).collect::<String>().to_lowercase());
        let is_unfiltered = target_tier.is_none()
            && filter.kind.is_none()
            && needle.is_none()
            && !status_narrows_pool;

        let make_row =
            |rank: usize, entry: CatalogEntry, added_at: Option<DateTime<Utc>>| -> RankedEntryRow {
                let score = compared_scores.get(&entry.id).copied().unwrap_or_default();
                let tier = compared_tiers.get(&entry.id).copied().or(uncompared_tier);
                let bar_pct = ((score.mean / scale + 1.0) * 50.0).clamp(2.0, 100.0);
                RankedEntryRow { rank, entry, score, tier, bar_pct, added_at, is_unranked: false }
            };

        let mut above_filtered: Vec<(usize, String)> = Vec::new();
        for (idx, stub) in bands.above.iter().enumerate() {
            if stub_matches_status(&stub.id)
                && stub_matches_kind_and_query(stub, filter.kind, needle.as_deref())
            {
                let row_tier = compared_tiers.get(&stub.id).copied();
                if target_tier.is_none() || target_tier == row_tier {
                    let rank = if is_unfiltered { idx + 1 } else { above_filtered.len() + 1 };
                    above_filtered.push((rank, stub.id.clone()));
                }
            }
        }
        let mut below_candidates: Vec<(usize, String)> = Vec::new();
        for (idx, stub) in bands.below.iter().enumerate() {
            if stub_matches_status(&stub.id)
                && stub_matches_kind_and_query(stub, filter.kind, needle.as_deref())
            {
                let row_tier = compared_tiers.get(&stub.id).copied();
                if target_tier.is_none() || target_tier == row_tier {
                    below_candidates.push((idx, stub.id.clone()));
                }
            }
        }

        let uncompared_matches_tier =
            target_tier.is_none() || (target_tier == uncompared_tier && target_tier.is_some());

        // Determine zero-band matching count & SQL exclusion set directly in SQL (no Rust subtraction).
        let mut exclude_ids: HashSet<String> =
            HashSet::with_capacity(bands.above.len() + bands.below.len());
        for e in &bands.above {
            exclude_ids.insert(e.id.clone());
        }
        for e in &bands.below {
            exclude_ids.insert(e.id.clone());
        }

        let (zero_total_matching, near_zero_only_rows) = if uncompared_count == 0 {
            (0, Some(Vec::new()))
        } else if uncompared_matches_tier {
            if let Some(t) = target_tier {
                for e in &bands.zero_compared {
                    let row_tier = compared_tiers.get(&e.id).copied().or(uncompared_tier);
                    if row_tier != Some(t) {
                        exclude_ids.insert(e.id.clone());
                    }
                }
            }
            let z_total = if filter.kind.is_none() && needle.is_none() && !status_narrows_pool {
                full_total.saturating_sub(exclude_ids.len())
            } else {
                self.repo
                    .count_collection_zero_band_filtered(
                        &meta.collection.id,
                        false,
                        pool_status_for_zero,
                        engaged_ids,
                        filter.kind,
                        filter.query,
                        &exclude_ids,
                    )
                    .await?
            };
            (z_total, None)
        } else {
            // Uncompared zero-band entries are excluded by tier filter; sort matching near-zero
            // compared entries BEFORE assigning filtered ordinal ranks.
            let mut matched_stubs: Vec<ComparedMemberStub> = bands
                .zero_compared
                .into_iter()
                .filter(|e| {
                    let row_tier = compared_tiers.get(&e.id).copied().or(uncompared_tier);
                    row_tier == target_tier
                        && stub_matches_status(&e.id)
                        && stub_matches_kind_and_query(e, filter.kind, needle.as_deref())
                })
                .collect();
            matched_stubs.sort_by(cmp_stub_title_id_ascii);
            let above_len_now = above_filtered.len();
            let matched_near_zero: Vec<(usize, String)> = matched_stubs
                .into_iter()
                .enumerate()
                .map(|(i, e)| (above_len_now + i + 1, e.id))
                .collect();
            let z_total = matched_near_zero.len();
            (z_total, Some(matched_near_zero))
        };

        // 4th band: unengaged & uncompared entries when viewing `status=all` on an engaged-default list.
        let unengaged_total_matching = if is_expanding_to_all && target_tier.is_none() {
            if filter.kind.is_none() && needle.is_none() {
                meta.all_total_count.saturating_sub(full_total)
            } else {
                self.repo
                    .count_collection_unengaged_filtered(
                        &meta.collection.id,
                        false,
                        engaged_ids,
                        filter.kind,
                        filter.query,
                    )
                    .await?
            }
        } else {
            0
        };

        let total_matching = above_filtered.len()
            + zero_total_matching
            + below_candidates.len()
            + unengaged_total_matching;
        let total_pages = total_matching.max(1).div_ceil(safe_page_size);
        let page_num =
            if clamp_page { requested_page.clamp(1, total_pages) } else { requested_page.max(1) };
        let start_idx = page_num.saturating_sub(1).saturating_mul(safe_page_size);
        let end_idx = start_idx.saturating_add(safe_page_size).min(total_matching);

        let mut page_rows: Vec<RankedEntryRow> =
            Vec::with_capacity(end_idx.saturating_sub(start_idx));

        if start_idx < end_idx {
            let above_len = above_filtered.len();
            let above_slice: Vec<(usize, String)> = if start_idx < above_len {
                let take_end = end_idx.min(above_len);
                above_filtered.drain(start_idx..take_end).collect()
            } else {
                Vec::new()
            };

            let zero_start_global = above_len;
            let zero_end_global = above_len + zero_total_matching;
            let mut near_zero_slice: Vec<(usize, String)> = Vec::new();
            let mut zero_sql_slice: Vec<(usize, CatalogEntry, Option<DateTime<Utc>>)> = Vec::new();
            if end_idx > zero_start_global && start_idx < zero_end_global {
                let z_offset = start_idx.saturating_sub(zero_start_global);
                let z_limit = end_idx.min(zero_end_global) - start_idx.max(zero_start_global);
                if let Some(mut near_only) = near_zero_only_rows {
                    let take_end = (z_offset + z_limit).min(near_only.len());
                    if z_offset < take_end {
                        near_zero_slice.extend(near_only.drain(z_offset..take_end));
                    }
                } else if z_limit > 0 {
                    let zero_entries = self
                        .repo
                        .load_collection_zero_band_slice_with_added_at(
                            &meta.collection.id,
                            false,
                            pool_status_for_zero,
                            engaged_ids,
                            filter.kind,
                            filter.query,
                            &exclude_ids,
                            z_limit,
                            z_offset,
                        )
                        .await?;
                    for (i, (entry, added_at)) in zero_entries.into_iter().enumerate() {
                        let rank = if is_unfiltered {
                            bands.above.len() + z_offset + i + 1
                        } else {
                            zero_start_global + z_offset + i + 1
                        };
                        zero_sql_slice.push((rank, entry, added_at));
                    }
                }
            }

            let below_start_global = zero_end_global;
            let below_end_global = below_start_global + below_candidates.len();
            let mut below_slice: Vec<(usize, String)> = Vec::new();
            if end_idx > below_start_global && start_idx < below_end_global {
                let b_offset = start_idx.saturating_sub(below_start_global);
                let b_limit = end_idx.min(below_end_global) - start_idx.max(below_start_global);
                let take_end = (b_offset + b_limit).min(below_candidates.len());
                if b_offset < take_end {
                    for (i, (global_idx, id)) in
                        below_candidates.drain(b_offset..take_end).enumerate()
                    {
                        let rank = if is_unfiltered {
                            bands.above.len() + full_zero_band_total + global_idx + 1
                        } else {
                            below_start_global + b_offset + i + 1
                        };
                        below_slice.push((rank, id));
                    }
                }
            }

            let mut unengaged_sql_slice: Vec<(usize, CatalogEntry, Option<DateTime<Utc>>)> =
                Vec::new();
            if unengaged_total_matching > 0 && end_idx > below_end_global {
                let u_offset = start_idx.saturating_sub(below_end_global);
                let u_limit = end_idx - start_idx.max(below_end_global);
                if u_limit > 0 {
                    let unengaged_entries = self
                        .repo
                        .load_collection_unengaged_slice_with_added_at(
                            &meta.collection.id,
                            false,
                            engaged_ids,
                            filter.kind,
                            filter.query,
                            u_limit,
                            u_offset,
                        )
                        .await?;
                    for (i, (entry, added_at)) in unengaged_entries.into_iter().enumerate() {
                        let rank = below_end_global + u_offset + i + 1;
                        unengaged_sql_slice.push((rank, entry, added_at));
                    }
                }
            }

            // Hydrate full `CatalogEntry` + `added_at` ONLY for compared members on this page.
            let needed_compared_ids: Vec<String> = above_slice
                .iter()
                .chain(near_zero_slice.iter())
                .chain(below_slice.iter())
                .map(|(_, id)| id.clone())
                .collect();
            let manual_col_id =
                (!meta.collection.is_dynamic()).then_some(meta.collection.id.as_str());
            let (mut hydrated_entries, added_at_by_id) = if needed_compared_ids.is_empty() {
                (HashMap::new(), HashMap::new())
            } else {
                self.repo
                    .load_entries_with_added_at_by_ids(manual_col_id, &needed_compared_ids)
                    .await?
            };

            for (rank, id) in above_slice {
                if let Some(entry) = hydrated_entries.remove(&id) {
                    let added_at = added_at_by_id.get(&entry.id).copied();
                    page_rows.push(make_row(rank, entry, added_at));
                }
            }
            for (rank, id) in near_zero_slice {
                if let Some(entry) = hydrated_entries.remove(&id) {
                    let added_at = added_at_by_id.get(&entry.id).copied();
                    page_rows.push(make_row(rank, entry, added_at));
                }
            }
            for (rank, entry, added_at) in zero_sql_slice {
                page_rows.push(make_row(rank, entry, added_at));
            }
            for (rank, id) in below_slice {
                if let Some(entry) = hydrated_entries.remove(&id) {
                    let added_at = added_at_by_id.get(&entry.id).copied();
                    page_rows.push(make_row(rank, entry, added_at));
                }
            }
            for (rank, entry, added_at) in unengaged_sql_slice {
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
        }

        Ok(RankedCollectionPage {
            view: RankedCollectionView {
                collection: meta.collection,
                is_priority_scope: is_priority,
                comparison_count: relevant_comparison_count,
                rows: page_rows,
            },
            status_filter: effective_status,
            default_status_filter: default_status,
            total_matching,
            full_total,
            all_total: meta.all_total_count,
            full_tier_counts,
            kind_counts: display_kind_counts,
            page_num,
            total_pages,
        })
    }

    /// Loads page 1 of all non-empty Want queues in a single batched DB transaction (eliminating
    /// N+1 per-queue queries), ordering rows by `sort` while still computing/caching EP priority
    /// scores and preserving exact total item counts.
    #[allow(clippy::too_many_lines)]
    pub async fn load_want_queues_overview(
        &self,
        want_cols: &[CollectionSummary],
        page_size: usize,
        sort: WantQueueSort,
    ) -> Result<(Vec<RankedCollectionView>, usize), AppError> {
        let safe_page_size = page_size.clamp(1, 2_000);
        if want_cols.is_empty() {
            return Ok((Vec::new(), 0));
        }

        let manual_ids: Vec<String> = want_cols
            .iter()
            .filter(|c| c.role == CollectionRole::Want && !c.is_dynamic() && !c.has_generator)
            .map(|c| c.id.clone())
            .collect();
        let generation = self.ep_cache.map_or(0, EpScoreCache::allocate_generation);
        let mut batched = self
            .repo
            .load_manual_want_queues_overview_batch(&manual_ids, safe_page_size, sort)
            .await?;

        let mut queues = Vec::with_capacity(want_cols.len());
        let mut total_items = 0usize;
        let empty_filter = RankedCollectionFilter::default();

        for col in want_cols {
            if col.role != CollectionRole::Want {
                continue;
            }
            if col.is_dynamic() || col.has_generator {
                let slug = col.slug.as_deref().unwrap_or(&col.id);
                if sort == WantQueueSort::Priority {
                    let page = self
                        .get_ranked_collection_page(
                            slug,
                            true,
                            &empty_filter,
                            1,
                            safe_page_size,
                            false,
                        )
                        .await?;
                    if !page.view.rows.is_empty() {
                        total_items = total_items.saturating_add(page.full_total);
                        queues.push(page.view);
                    }
                } else {
                    let mut view = self.get_ranked_collection(slug, true).await?;
                    if !view.rows.is_empty() {
                        let full_total = view.rows.len();
                        view.collection.member_count = full_total;
                        sort_ranked_rows(&mut view.rows, sort);
                        view.rows.truncate(safe_page_size);
                        total_items = total_items.saturating_add(full_total);
                        queues.push(view);
                    }
                }
                continue;
            }

            let Some(batch) = batched.remove(&col.id) else {
                continue;
            };
            if batch.total_count == 0 {
                continue;
            }
            let scope_snap = self
                .build_or_reuse_scope_snapshot(
                    Some(&col.id),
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
            let compared_scores: HashMap<String, Score> = batch
                .compared_members
                .iter()
                .map(|m| (m.id.clone(), scope_scores.get(&m.id).copied().unwrap_or_default()))
                .collect();
            let uncompared_count = batch.total_count.saturating_sub(batch.compared_members.len());

            let max_abs = compared_scores
                .values()
                .map(|s| s.mean.abs())
                .filter(|v| v.is_finite())
                .fold(0.0_f64, f64::max);
            let scale = if max_abs > 0.0 { max_abs } else { 1.0 };
            let added_at_by_id = batch.added_at_by_id;

            let ordered_entries: Vec<CatalogEntry> = match sort {
                WantQueueSort::Priority => {
                    let bands = split_compared_bands_around_zero(
                        batch.compared_members,
                        &compared_scores,
                        uncompared_count > 0,
                    );
                    let mut zero_entries = bands.zero_compared;
                    zero_entries.extend(batch.uncompared_slice);
                    zero_entries.sort_by(cmp_entry_title_id_ascii);
                    bands
                        .above
                        .into_iter()
                        .chain(zero_entries)
                        .chain(bands.below)
                        .take(safe_page_size)
                        .collect()
                }
                WantQueueSort::AddedDesc => {
                    let mut combined = batch.compared_members;
                    combined.extend(batch.uncompared_slice);
                    combined.sort_by(|a, b| {
                        cmp_added_desc(
                            a,
                            added_at_by_id.get(&a.id).copied(),
                            b,
                            added_at_by_id.get(&b.id).copied(),
                        )
                    });
                    combined.truncate(safe_page_size);
                    combined
                }
                WantQueueSort::PublishedDesc => {
                    let mut combined = batch.compared_members;
                    combined.extend(batch.uncompared_slice);
                    combined.sort_by(|a, b| {
                        cmp_published_desc(
                            a,
                            added_at_by_id.get(&a.id).copied(),
                            b,
                            added_at_by_id.get(&b.id).copied(),
                        )
                    });
                    combined.truncate(safe_page_size);
                    combined
                }
                WantQueueSort::TitleAsc => {
                    let mut combined = batch.compared_members;
                    combined.extend(batch.uncompared_slice);
                    combined.sort_by(cmp_entry_title_id_ascii);
                    combined.truncate(safe_page_size);
                    combined
                }
            };

            let rows: Vec<RankedEntryRow> = ordered_entries
                .into_iter()
                .enumerate()
                .map(|(idx, entry)| {
                    let score = compared_scores.get(&entry.id).copied().unwrap_or_default();
                    let bar_pct = ((score.mean / scale + 1.0) * 50.0).clamp(2.0, 100.0);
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

            if !rows.is_empty() {
                let mut collection = col.clone();
                collection.member_count = batch.total_count;
                collection.comparison_count = relevant_comparison_count;
                total_items = total_items.saturating_add(batch.total_count);
                queues.push(RankedCollectionView {
                    collection,
                    is_priority_scope: true,
                    comparison_count: relevant_comparison_count,
                    rows,
                });
            }
        }

        Ok((queues, total_items))
    }

    /// Computes quality tier letters (`S`..`D`) for a heterogeneous set of entries across their
    /// default kind lists using cached component-level EP inference and uncompared quantile folding
    /// (without hydrating uncompared catalog entries or solving unrelated components).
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
        let Ok(scope) = self.load_scope_orderings(None).await else {
            return HashMap::new();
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
        let mut tiers = HashMap::new();
        for slug in slugs {
            let Some(target_ids) = entry_ids_by_slug.get(slug) else {
                continue;
            };
            let Ok(meta) = self
                .repo
                .load_collection_page_meta(slug, false, &scope.compared_ids, target_ids)
                .await
            else {
                continue;
            };
            if meta.is_priority_scope || meta.total_count == 0 {
                continue;
            }
            let compared_ids: Vec<String> =
                meta.compared_members.iter().map(|m| m.id.clone()).collect();
            if count_relevant_comparisons(&compared_ids, &scope.orderings) == 0 {
                continue;
            }
            let Ok(scope_scores) = self.infer_scores_for_targets(&scope, &compared_ids).await
            else {
                continue;
            };
            let compared_scores: HashMap<String, Score> = compared_ids
                .into_iter()
                .map(|id| {
                    let s = scope_scores.get(&id).copied().unwrap_or_default();
                    (id, s)
                })
                .collect();
            let uncompared_count = meta.total_count.saturating_sub(compared_scores.len());
            let q = rescale_to_quantiles_with_uncompared(
                &compared_scores,
                uncompared_count,
                N_QUANTILES,
            );
            let uncompared_tier = q.uncompared.map(tier_label);
            for eid in target_ids {
                // Only assign a tier to entries that actually belong to the list (e.g. consumed
                // entries for default kind lists), never unconsumed discography items.
                if !meta.present_member_ids.contains(eid) {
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
    #[allow(clippy::too_many_lines)]
    pub async fn load_entry_ranked_appearances(
        &self,
        detail: &EntryDetailView,
    ) -> Vec<EntryListAppearance> {
        let mut candidate_keys: Vec<String> = Vec::new();
        if let Some(default_slug) = detail.entry.kind.default_list_slug() {
            candidate_keys.push(default_slug.to_owned());
        }
        for parent in &detail.parents {
            if parent.kind == EntryKind::Collection {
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
        let target_ascii_lower = detail.entry.title.to_ascii_lowercase();

        for key in candidate_keys {
            // Only show genuine global Lists (`List` / `System`), never `Want`, `Tag`, or `Feed`.
            let Ok(meta) = self
                .repo
                .load_collection_page_meta(
                    &key,
                    false,
                    &scope.compared_ids,
                    std::slice::from_ref(&detail.entry.id),
                )
                .await
            else {
                continue;
            };
            if !matches!(meta.collection.role, CollectionRole::List | CollectionRole::System)
                || !meta.present_in_full_ids.contains(&detail.entry.id)
                || !seen_col_ids.insert(meta.collection.id.clone())
            {
                continue;
            }

            let total = meta.total_count;
            let in_ranking_pool = meta.present_member_ids.contains(&detail.entry.id);
            if !in_ranking_pool {
                out.push(EntryListAppearance {
                    slug: meta.collection.slug.unwrap_or(meta.collection.id),
                    title: meta.collection.title,
                    rank: None,
                    total,
                    tier: None,
                });
                continue;
            }

            let engaged_ids: &[String] = if meta.default_status_filter == ListStatusFilter::Engaged
            {
                &scope.compared_ids
            } else {
                &[]
            };
            let compared_ids: Vec<String> =
                meta.compared_members.iter().map(|m| m.id.clone()).collect();
            let has_relevant_comp = count_relevant_comparisons(&compared_ids, &scope.orderings) > 0;
            let Ok(global_scores) = self.infer_scores_for_targets(&scope, &compared_ids).await
            else {
                continue;
            };

            let compared_scores: HashMap<String, Score> = meta
                .compared_members
                .iter()
                .map(|m| (m.id.clone(), global_scores.get(&m.id).copied().unwrap_or_default()))
                .collect();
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
            let zero_band_total = total.saturating_sub(bands.above.len() + bands.below.len());

            let rank = if let Some(idx) = bands.above.iter().position(|e| e.id == detail.entry.id) {
                idx + 1
            } else if let Some(idx) = bands.below.iter().position(|e| e.id == detail.entry.id) {
                bands.above.len() + zero_band_total + idx + 1
            } else {
                let all_before = self
                    .repo
                    .count_collection_entries_alpha_before(
                        &key,
                        false,
                        meta.default_status_filter,
                        engaged_ids,
                        &target_ascii_lower,
                        &detail.entry.id,
                    )
                    .await
                    .unwrap_or(0);
                let non_zero_before = bands
                    .above
                    .iter()
                    .chain(bands.below.iter())
                    .filter(|e| {
                        let lo = e.title.to_ascii_lowercase();
                        lo < target_ascii_lower
                            || (lo == target_ascii_lower && e.id < detail.entry.id)
                    })
                    .count();
                bands.above.len() + all_before.saturating_sub(non_zero_before) + 1
            };

            out.push(EntryListAppearance {
                slug: meta.collection.slug.unwrap_or(meta.collection.id),
                title: meta.collection.title,
                rank: Some(rank.clamp(1, total.max(1))),
                total,
                tier,
            });
        }
        out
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

pub(super) fn split_compared_bands_around_zero_by<T, IdFn, TitleFn>(
    mut compared_members: Vec<T>,
    scores: &HashMap<String, Score>,
    has_uncompared: bool,
    id_of: IdFn,
    title_of: TitleFn,
) -> ZeroSplitBands<T>
where
    IdFn: Fn(&T) -> &str,
    TitleFn: Fn(&T) -> &str,
{
    let cmp_title_id = |a: &T, b: &T| {
        title_of(a)
            .to_ascii_lowercase()
            .cmp(&title_of(b).to_ascii_lowercase())
            .then_with(|| id_of(a).cmp(id_of(b)))
    };

    if !has_uncompared {
        sort_by_score_with_ties(&mut compared_members, scores, &id_of, cmp_title_id);
        return ZeroSplitBands {
            above: compared_members,
            zero_compared: Vec::new(),
            below: Vec::new(),
        };
    }

    let mean_of = |item: &BandItem<T>| match item {
        BandItem::Compared(e) => scores.get(id_of(e)).copied().unwrap_or_default().mean,
        BandItem::UncomparedMarker => 0.0,
    };

    compared_members.sort_by(|a, b| {
        let ma = scores.get(id_of(a)).copied().unwrap_or_default().mean;
        let mb = scores.get(id_of(b)).copied().unwrap_or_default().mean;
        mb.total_cmp(&ma).then_with(|| cmp_title_id(a, b))
    });

    let mut seq: Vec<BandItem<T>> = Vec::with_capacity(compared_members.len() + 1);
    let mut inserted_marker = false;
    for entry in compared_members {
        let m = scores.get(id_of(&entry)).copied().unwrap_or_default().mean;
        if !inserted_marker && m.total_cmp(&0.0) != std::cmp::Ordering::Greater {
            seq.push(BandItem::UncomparedMarker);
            inserted_marker = true;
        }
        seq.push(BandItem::Compared(entry));
    }
    if !inserted_marker {
        seq.push(BandItem::UncomparedMarker);
    }

    let mut group_sizes: Vec<(usize, bool)> = Vec::new();
    let mut tie_start = 0usize;
    while tie_start < seq.len() {
        let base_mean = mean_of(&seq[tie_start]);
        let mut tie_end = tie_start + 1;
        let mut has_marker = matches!(seq[tie_start], BandItem::UncomparedMarker);
        while tie_end < seq.len() && (mean_of(&seq[tie_end]) - base_mean).abs() <= MEAN_TIE_EPSILON
        {
            if matches!(seq[tie_end], BandItem::UncomparedMarker) {
                has_marker = true;
            }
            tie_end += 1;
        }
        group_sizes.push((tie_end - tie_start, has_marker));
        tie_start = tie_end;
    }

    let mut above = Vec::new();
    let mut zero_compared = Vec::new();
    let mut below = Vec::new();
    let mut seen_marker_group = false;
    let mut seq_iter = seq.into_iter();
    for (count, has_marker) in group_sizes {
        let mut group_entries: Vec<T> = Vec::with_capacity(count);
        for item in seq_iter.by_ref().take(count) {
            if let BandItem::Compared(entry) = item {
                group_entries.push(entry);
            }
        }
        group_entries.sort_by(cmp_title_id);
        if has_marker {
            zero_compared.extend(group_entries);
            seen_marker_group = true;
        } else if seen_marker_group {
            below.extend(group_entries);
        } else {
            above.extend(group_entries);
        }
    }

    ZeroSplitBands { above, zero_compared, below }
}

pub(super) fn cmp_entry_title_id_ascii(a: &CatalogEntry, b: &CatalogEntry) -> std::cmp::Ordering {
    a.title.to_ascii_lowercase().cmp(&b.title.to_ascii_lowercase()).then_with(|| a.id.cmp(&b.id))
}

fn cmp_added_desc(
    a: &CatalogEntry,
    a_added: Option<DateTime<Utc>>,
    b: &CatalogEntry,
    b_added: Option<DateTime<Utc>>,
) -> std::cmp::Ordering {
    b_added
        .cmp(&a_added)
        .then_with(|| b.created_at.cmp(&a.created_at))
        .then_with(|| b.id.cmp(&a.id))
}

fn cmp_published_desc(
    a: &CatalogEntry,
    a_added: Option<DateTime<Utc>>,
    b: &CatalogEntry,
    b_added: Option<DateTime<Utc>>,
) -> std::cmp::Ordering {
    let a_year = a.release_year.or_else(|| a.published_at.map(|dt| dt.year()));
    let b_year = b.release_year.or_else(|| b.published_at.map(|dt| dt.year()));
    b_year
        .cmp(&a_year)
        .then_with(|| b.published_at.cmp(&a.published_at))
        .then_with(|| b_added.cmp(&a_added))
        .then_with(|| b.id.cmp(&a.id))
}

fn sort_ranked_rows(rows: &mut [RankedEntryRow], sort: WantQueueSort) {
    match sort {
        WantQueueSort::Priority => return,
        WantQueueSort::AddedDesc => {
            rows.sort_by(|a, b| cmp_added_desc(&a.entry, a.added_at, &b.entry, b.added_at));
        }
        WantQueueSort::PublishedDesc => {
            rows.sort_by(|a, b| cmp_published_desc(&a.entry, a.added_at, &b.entry, b.added_at));
        }
        WantQueueSort::TitleAsc => {
            rows.sort_by(|a, b| cmp_entry_title_id_ascii(&a.entry, &b.entry));
        }
    }
    for (idx, row) in rows.iter_mut().enumerate() {
        row.rank = idx + 1;
    }
}

fn cmp_stub_title_id_ascii(a: &ComparedMemberStub, b: &ComparedMemberStub) -> std::cmp::Ordering {
    a.title.to_ascii_lowercase().cmp(&b.title.to_ascii_lowercase()).then_with(|| a.id.cmp(&b.id))
}

fn stub_matches_kind_and_query(
    entry: &ComparedMemberStub,
    kind: Option<EntryKind>,
    lower_needle: Option<&str>,
) -> bool {
    if let Some(k) = kind
        && entry.kind != k
    {
        return false;
    }
    if let Some(q) = lower_needle {
        let title_hit = entry.title.to_lowercase().contains(q);
        let creator_hit = entry.creators.iter().any(|c| c.to_lowercase().contains(q));
        let year_hit = entry.release_year.is_some_and(|y| y.to_string().contains(q));
        if !title_hit && !creator_hit && !year_hit {
            return false;
        }
    }
    true
}
