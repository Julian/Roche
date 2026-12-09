mod cluster;
mod ep_cache;
mod identifiers;
mod ranking;
mod song_dedup;
#[cfg(test)]
mod tests;

use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Utc};
use serde::Serialize;

pub use self::{
    cluster::{ClusterSelectFilter, RankSessionSelection},
    ep_cache::EpScoreCache,
    ranking::{
        EntryListAppearance, RankedCollectionFilter, RankedCollectionView, RankedEntryRow,
        WantQueueSort,
    },
    song_dedup::{
        SongDedupGroupOutcome, SongDedupMemberSummary, SongDedupProgress, SongDeduplicationOptions,
        SongDeduplicationReport, SongMatchReason,
    },
};
use super::AppError;
use crate::{
    db::{
        ActiveStartedEntry, CatalogBatchInput, CatalogBatchResult, CatalogBatchStreamResult,
        CatalogEntry, CatalogRepo, CollectionGeneratorState, CollectionSummary, ComparisonRecord,
        ConsumptionLogView, Db, DiaryKindFilter, EntryDetailView, UpdateEntryInput,
        UpsertEntryInput, WANT_TO_READ_SLUG, WantSearchMatch,
    },
    domain::{CollectionRole, ConsumptionStatus, EntryKind},
};

/// Result of resolving or creating an entry and adding it to a collection.
#[derive(Debug, Clone, Serialize)]
pub struct ResolveAddListEntryOutcome {
    pub entry: CatalogEntry,
    pub linked_existing: bool,
}

/// Result of toggling an entry's membership in a Want queue.
#[derive(Debug, Clone, Serialize)]
pub struct EntryQueueToggleOutcome {
    pub in_queue: bool,
    pub queue_slug: String,
    pub queue_title: String,
}

/// Input parameters for the Quick Log / Quick Want workflow.
#[derive(Debug, Clone)]
pub struct QuickLogInput {
    pub title: String,
    pub kind: String,
    pub action: String,
    pub creators: Vec<String>,
    pub release_year: Option<i32>,
    pub identifier: Option<String>,
    pub notes: Option<String>,
    pub rank_after: bool,
}

/// Outcome of the Quick Log / Quick Want workflow.
#[derive(Debug, Clone, Serialize)]
pub struct QuickLogOutcome {
    pub action: String,
    pub entry: CatalogEntry,
    pub queue_title: Option<String>,
    pub rank_slug: Option<String>,
    pub rank_want: bool,
}

/// Domain service wrapping [`CatalogRepo`] with explicit methods, EP ranking orchestration,
/// and shared cross-surface workflows used identically by the REST API, SSR Web UI, and CLI/TUI.
#[derive(Clone, Copy)]
pub struct CatalogService<'a> {
    db: &'a Db,
    repo: CatalogRepo<'a>,
    ep_cache: Option<&'a EpScoreCache>,
}

impl<'a> CatalogService<'a> {
    #[must_use]
    pub const fn new(db: &'a Db) -> Self {
        Self { db, repo: db.catalog(), ep_cache: None }
    }

    #[must_use]
    pub const fn with_cache(db: &'a Db, ep_cache: &'a EpScoreCache) -> Self {
        Self { db, repo: db.catalog(), ep_cache: Some(ep_cache) }
    }

    /// Returns `true` when `input` carries explicit identifying or descriptive metadata beyond
    /// a bare `kind` + `title` lookup query.
    #[must_use]
    pub fn has_explicit_metadata(input: &UpsertEntryInput) -> bool {
        input.id.as_deref().map(str::trim).is_some_and(|s| !s.is_empty())
            || input.url.as_deref().map(str::trim).is_some_and(|s| !s.is_empty())
            || !input.identifiers.is_empty()
            || input.creators.iter().any(|c| !c.trim().is_empty())
            || input.release_year.is_some()
            || input.published_at.is_some()
            || input.summary.as_deref().map(str::trim).is_some_and(|s| !s.is_empty())
            || input.thumbnail_url.as_deref().map(str::trim).is_some_and(|s| !s.is_empty())
            || input.parent_collection_id.as_deref().map(str::trim).is_some_and(|s| !s.is_empty())
    }

    pub async fn list_collections(
        &self,
        include_want: bool,
        include_system: bool,
    ) -> Result<Vec<CollectionSummary>, AppError> {
        Ok(self.repo.list_collections(include_want, include_system).await?)
    }

    pub async fn load_collection_preview_thumbnails(
        &self,
        collections: &[CollectionSummary],
        max_per_collection: usize,
    ) -> Result<HashMap<String, Vec<(String, String)>>, AppError> {
        Ok(self.repo.load_collection_preview_thumbnails(collections, max_per_collection).await?)
    }

    pub async fn create_manual_collection(
        &self,
        title: &str,
        slug: Option<&str>,
        role: CollectionRole,
        summary: Option<&str>,
        color: Option<&str>,
    ) -> Result<CollectionSummary, AppError> {
        Ok(self.repo.create_manual_collection(title, slug, role, summary, color).await?)
    }

    pub async fn get_or_create_want_collection(
        &self,
        slug_or_name: &str,
    ) -> Result<CollectionSummary, AppError> {
        Ok(self.repo.get_or_create_want_collection(slug_or_name).await?)
    }

    pub async fn add_collection_entry(
        &self,
        slug_or_id: &str,
        entry_id: &str,
        position: Option<f64>,
    ) -> Result<(), AppError> {
        Ok(self.repo.add_collection_entry(slug_or_id, entry_id, position).await?)
    }

    pub async fn remove_collection_entry(
        &self,
        slug_or_id: &str,
        entry_id: &str,
    ) -> Result<bool, AppError> {
        Ok(self.repo.remove_collection_entry(slug_or_id, entry_id).await?)
    }

    /// Resolves an existing entry (by explicit ID/URL/identifier or bare title when no creators or
    /// release year were supplied) or creates a new one using the requested/dominant collection
    /// kind, then adds it to `slug_or_id`.
    pub async fn resolve_or_create_and_add_to_collection(
        &self,
        slug_or_id: &str,
        title_or_id: &str,
        raw_kind: Option<&str>,
        raw_creators: Vec<String>,
        release_year: Option<i32>,
    ) -> Result<ResolveAddListEntryOutcome, AppError> {
        let query = title_or_id.trim();
        if query.is_empty() {
            return Err(AppError::bad_request("Title cannot be empty"));
        }
        let parsed_kind = raw_kind
            .map(str::trim)
            .filter(|k| !k.is_empty())
            .and_then(|k| EntryKind::parse_flexible(k).ok());
        let creators: Vec<String> = raw_creators
            .into_iter()
            .map(|c| c.trim().to_owned())
            .filter(|c| !c.is_empty())
            .collect();
        let is_explicit_ref = uuid::Uuid::parse_str(query).is_ok()
            || query.contains("://")
            || query.contains(':')
            || query.contains('=');
        let can_fuzzy_resolve = is_explicit_ref || (creators.is_empty() && release_year.is_none());

        let (entry, linked_existing) = if can_fuzzy_resolve
            && let Ok(existing) = self.resolve_entry(query, parsed_kind, None).await
        {
            (existing, true)
        } else {
            let kind = match parsed_kind {
                Some(k) => k,
                None => self
                    .infer_dominant_kind_in_collection(slug_or_id)
                    .await
                    .ok()
                    .flatten()
                    .unwrap_or(EntryKind::Movie),
            };
            let input = UpsertEntryInput {
                kind: Some(kind),
                title: query.to_owned(),
                creators,
                release_year,
                ..UpsertEntryInput::default()
            };
            (self.upsert_entry(&input).await?, false)
        };

        self.add_collection_entry(slug_or_id, &entry.id, None).await?;
        Ok(ResolveAddListEntryOutcome { entry, linked_existing })
    }

    /// Toggles `entry_id`'s membership in its active/target Want queue, creating the queue if
    /// needed when adding.
    pub async fn toggle_entry_want_queue(
        &self,
        entry_id: &str,
        queue_override: Option<&str>,
    ) -> Result<EntryQueueToggleOutcome, AppError> {
        let detail = self
            .get_entry_detail(entry_id)
            .await?
            .ok_or_else(|| AppError::not_found(format!("Entry '{entry_id}' not found")))?;
        let all_lists = self.list_collections(true, false).await?;
        let list_by_id: HashMap<&str, &CollectionSummary> =
            all_lists.iter().map(|c| (c.id.as_str(), c)).collect();

        let existing_want =
            detail.parents.iter().filter(|p| p.kind == EntryKind::Collection).find_map(|p| {
                let col = list_by_id.get(p.id.as_str())?;
                (col.role == CollectionRole::Want).then_some(*col)
            });

        if let Some(col) = existing_want
            && queue_override.is_none_or(|q| {
                let slug = col.slug.as_deref().unwrap_or(&col.id);
                q.eq_ignore_ascii_case(slug) || q == col.id
            })
        {
            let slug = col.slug.clone().unwrap_or_else(|| col.id.clone());
            let _ = self.unwant_entry(&slug, entry_id).await?;
            return Ok(EntryQueueToggleOutcome {
                in_queue: false,
                queue_slug: slug,
                queue_title: col.title.clone(),
            });
        }

        let target_queue_slug =
            queue_override.map(str::trim).filter(|s| !s.is_empty()).map_or_else(
                || detail.entry.kind.default_want_slug().unwrap_or(WANT_TO_READ_SLUG).to_owned(),
                ToOwned::to_owned,
            );
        let queue_col = self.get_or_create_want_collection(&target_queue_slug).await?;
        self.add_collection_entry(&queue_col.id, entry_id, None).await?;
        Ok(EntryQueueToggleOutcome {
            in_queue: true,
            queue_slug: queue_col.slug.unwrap_or(queue_col.id),
            queue_title: queue_col.title,
        })
    }

    /// Handles the Quick Log / Quick Want workflow across UI and API callers.
    pub async fn quick_log_entry(&self, req: QuickLogInput) -> Result<QuickLogOutcome, AppError> {
        let title = req.title.trim();
        if title.is_empty() {
            return Err(AppError::bad_request("Title cannot be empty"));
        }
        let kind = EntryKind::parse_flexible(&req.kind)
            .map_err(|e| AppError::bad_request(e.to_string()))?;
        let creators: Vec<String> = req
            .creators
            .into_iter()
            .map(|c| c.trim().to_owned())
            .filter(|c| !c.is_empty())
            .collect();
        let (url, identifiers) = Self::parse_smart_identifier(req.identifier.as_deref());
        let input = UpsertEntryInput {
            kind: Some(kind),
            title: title.to_owned(),
            creators,
            url,
            release_year: req.release_year,
            identifiers,
            ..UpsertEntryInput::default()
        };

        if req.action.eq_ignore_ascii_case("want") {
            let (queue, entry) =
                self.want_resolved_or_upsert(&input, req.notes.as_deref(), None).await?;
            let rank_slug = if req.rank_after && queue.member_count >= 2 {
                let q_slug = queue.slug.as_deref().unwrap_or(&queue.id);
                Some(q_slug.strip_prefix("want:").unwrap_or(q_slug).to_owned())
            } else {
                None
            };
            Ok(QuickLogOutcome {
                action: "want".to_owned(),
                entry,
                queue_title: Some(queue.title),
                rank_slug,
                rank_want: true,
            })
        } else {
            let status: ConsumptionStatus = req
                .action
                .parse()
                .map_err(|e: anyhow::Error| AppError::bad_request(e.to_string()))?;
            let logged = self
                .log_entry_resolved_or_upsert(
                    None,
                    Some(&input),
                    status,
                    req.notes.as_deref(),
                    None,
                )
                .await?;
            let rank_slug = if status == ConsumptionStatus::Consumed && req.rank_after {
                self.rank_target_after_consumption(&logged.entry).await.ok().flatten()
            } else {
                None
            };
            Ok(QuickLogOutcome {
                action: status.as_str().to_owned(),
                entry: logged.entry,
                queue_title: None,
                rank_slug,
                rank_want: false,
            })
        }
    }

    /// Validates that `queue` refers to an existing Want collection, logs `entry_id` as
    /// `Consumed`, and optionally resolves the post-consumption ranking list slug.
    pub async fn complete_want_queue_entry(
        &self,
        queue: &str,
        entry_id: &str,
        rank_after: bool,
    ) -> Result<(ConsumptionLogView, Option<String>), AppError> {
        let trimmed_queue = queue.trim();
        if trimmed_queue.is_empty() {
            return Err(AppError::bad_request("Queue slug cannot be empty"));
        }
        let normalized_queue = if trimmed_queue.starts_with("want:") {
            trimmed_queue.to_owned()
        } else {
            format!("want:{trimmed_queue}")
        };
        let queues = self.list_collections(true, false).await?;
        let queue_exists = queues.iter().any(|c| {
            c.role == CollectionRole::Want
                && (c.id == trimmed_queue
                    || c.slug.as_deref() == Some(trimmed_queue)
                    || c.slug.as_deref() == Some(normalized_queue.as_str()))
        });
        if !queue_exists {
            return Err(AppError::not_found(format!("Want queue '{trimmed_queue}' not found")));
        }

        let logged =
            self.log_consumption(entry_id, ConsumptionStatus::Consumed, None, None).await?;
        let rank_slug = if rank_after {
            self.rank_target_after_consumption(&logged.entry).await.ok().flatten()
        } else {
            None
        };
        Ok((logged, rank_slug))
    }

    pub async fn get_entry_detail(&self, id: &str) -> Result<Option<EntryDetailView>, AppError> {
        Ok(self.repo.get_entry_detail(id).await?)
    }

    pub async fn find_artist_ids_by_names(
        &self,
        names: &[String],
    ) -> Result<HashMap<String, String>, AppError> {
        Ok(self.repo.find_artist_ids_by_names(names).await?)
    }

    pub async fn resolve_entry(
        &self,
        query: &str,
        kind: Option<EntryKind>,
        only_collection_id: Option<&str>,
    ) -> Result<CatalogEntry, AppError> {
        Ok(self.repo.resolve_entry(query, kind, only_collection_id).await?)
    }

    pub async fn search_entries(
        &self,
        query: Option<&str>,
        kind: Option<EntryKind>,
        limit: usize,
    ) -> Result<Vec<CatalogEntry>, AppError> {
        Ok(self.repo.search_entries(query, kind, limit).await?)
    }

    pub async fn upsert_entry(&self, input: &UpsertEntryInput) -> Result<CatalogEntry, AppError> {
        Ok(self.repo.upsert_entry(input).await?)
    }

    pub async fn update_entry(
        &self,
        id: &str,
        input: &UpdateEntryInput,
    ) -> Result<EntryDetailView, AppError> {
        Ok(self.repo.update_entry(id, input).await?)
    }

    pub async fn replace_entry_metadata_keys(
        &self,
        id: &str,
        patch: &serde_json::Map<String, serde_json::Value>,
    ) -> Result<bool, AppError> {
        Ok(self.repo.replace_entry_metadata_keys(id, patch).await?)
    }

    pub async fn merge_entries(
        &self,
        duplicate_id: &str,
        canonical_id: &str,
    ) -> Result<CatalogEntry, AppError> {
        Ok(self.repo.merge_entries(duplicate_id, canonical_id).await?)
    }

    pub async fn infer_dominant_kind_in_collection(
        &self,
        slug_or_id: &str,
    ) -> Result<Option<EntryKind>, AppError> {
        Ok(self.repo.infer_dominant_kind_in_collection(slug_or_id).await?)
    }

    pub async fn list_diary(
        &self,
        year: Option<i32>,
        status: Option<ConsumptionStatus>,
        limit: usize,
    ) -> Result<Vec<ConsumptionLogView>, AppError> {
        Ok(self.repo.list_diary(year, status, limit).await?)
    }

    pub async fn list_diary_with_kind(
        &self,
        year: Option<i32>,
        status: Option<ConsumptionStatus>,
        kind_filter: DiaryKindFilter,
        limit: usize,
    ) -> Result<Vec<ConsumptionLogView>, AppError> {
        Ok(self.repo.list_diary_with_kind(year, status, kind_filter, limit).await?)
    }

    pub async fn list_diary_page_with_kind(
        &self,
        year: Option<i32>,
        status: Option<ConsumptionStatus>,
        kind_filter: DiaryKindFilter,
        limit: usize,
        offset: usize,
    ) -> Result<Vec<ConsumptionLogView>, AppError> {
        Ok(self.repo.list_diary_page_with_kind(year, status, kind_filter, limit, offset).await?)
    }

    pub async fn list_diary_year_counts_with_kind(
        &self,
        status: Option<ConsumptionStatus>,
        kind_filter: DiaryKindFilter,
    ) -> Result<Vec<(i32, i64)>, AppError> {
        Ok(self.repo.list_diary_year_counts_with_kind(status, kind_filter).await?)
    }

    pub async fn diary_month_counts_for_year(
        &self,
        year: i32,
        status: Option<ConsumptionStatus>,
        kind_filter: DiaryKindFilter,
    ) -> Result<Vec<(u32, usize)>, AppError> {
        Ok(self.repo.diary_month_counts_for_year(year, status, kind_filter).await?)
    }

    pub async fn list_diary_kind_summary(
        &self,
        year: Option<i32>,
        status: Option<ConsumptionStatus>,
    ) -> Result<(Vec<(EntryKind, usize)>, bool), AppError> {
        Ok(self.repo.list_diary_kind_summary(year, status).await?)
    }

    pub async fn search_diary_logs(
        &self,
        query: &str,
        limit: usize,
    ) -> Result<Vec<ConsumptionLogView>, AppError> {
        Ok(self.repo.search_diary_logs(query, limit).await?)
    }

    pub async fn list_active_started_entries(
        &self,
        limit: Option<usize>,
    ) -> Result<Vec<ActiveStartedEntry>, AppError> {
        Ok(self.repo.list_active_started_entries(limit).await?)
    }

    pub async fn want_entry_ids_in(
        &self,
        entry_ids: &[String],
    ) -> Result<HashSet<String>, AppError> {
        Ok(self.repo.want_entry_ids_in(entry_ids).await?)
    }

    pub async fn search_want_entries(
        &self,
        query: &str,
        limit: usize,
    ) -> Result<Vec<WantSearchMatch>, AppError> {
        Ok(self.repo.search_want_entries(query, limit).await?)
    }

    pub async fn log_consumption(
        &self,
        entry_id: &str,
        status: ConsumptionStatus,
        notes: Option<&str>,
        ts: Option<DateTime<Utc>>,
    ) -> Result<ConsumptionLogView, AppError> {
        Ok(self.repo.log_consumption(entry_id, status, notes, ts).await?)
    }

    #[allow(clippy::option_option)]
    pub async fn update_consumption_log(
        &self,
        log_id: &str,
        status: Option<ConsumptionStatus>,
        notes: Option<Option<&str>>,
        ts: Option<DateTime<Utc>>,
    ) -> Result<ConsumptionLogView, AppError> {
        Ok(self.repo.update_consumption_log(log_id, status, notes, ts).await?)
    }

    pub async fn delete_consumption_log(&self, log_id: &str) -> Result<bool, AppError> {
        Ok(self.repo.delete_consumption_log(log_id).await?)
    }

    #[cfg(test)]
    pub async fn delete_comparison(&self, comparison_id: &str) -> Result<bool, AppError> {
        Ok(self.repo.delete_comparison(comparison_id).await?)
    }

    pub async fn delete_comparison_returning_scope(
        &self,
        comparison_id: &str,
    ) -> Result<Option<Option<String>>, AppError> {
        Ok(self.repo.delete_comparison_returning_scope(comparison_id).await?)
    }

    /// Logs a consumption event for either an existing `entry_id` or an inline `UpsertEntryInput`.
    ///
    /// When logging an inline entry without explicit metadata (e.g. a bare title or external ID),
    /// attempts to resolve an existing catalog entry first; otherwise atomically upserts the
    /// entry and records the consumption log in a single SQLite write transaction.
    pub async fn log_entry_resolved_or_upsert(
        &self,
        entry_id: Option<&str>,
        entry: Option<&UpsertEntryInput>,
        status: ConsumptionStatus,
        notes: Option<&str>,
        ts: Option<DateTime<Utc>>,
    ) -> Result<ConsumptionLogView, AppError> {
        if let Some(eid) = entry_id.map(str::trim).filter(|s| !s.is_empty()) {
            return Ok(self.repo.log_consumption(eid, status, notes, ts).await?);
        }
        let Some(input) = entry else {
            return Err(AppError::bad_request(
                "Provide either `entry_id` or inline `entry` to log consumption",
            ));
        };
        if !Self::has_explicit_metadata(input)
            && let Ok(existing) = self.repo.resolve_entry(&input.title, input.kind, None).await
        {
            return Ok(self.repo.log_consumption(&existing.id, status, notes, ts).await?);
        }
        Ok(self.repo.upsert_and_log_consumption(input, status, notes, ts).await?)
    }

    /// Adds an entry to a Want queue, first attempting to resolve an existing catalog entry
    /// when `input` has no explicit metadata so `roche want movie <id_or_title>` reuses
    /// existing entries instead of creating duplicate title-keyed placeholders.
    pub async fn want_resolved_or_upsert(
        &self,
        input: &UpsertEntryInput,
        notes: Option<&str>,
        queue: Option<&str>,
    ) -> Result<(CollectionSummary, CatalogEntry), AppError> {
        let try_resolve = !Self::has_explicit_metadata(input);
        Ok(self.repo.want_resolved_or_upsert(input, notes, queue, try_resolve).await?)
    }

    pub async fn unwant_entry(
        &self,
        queue_slug_or_id: &str,
        entry_id_or_query: &str,
    ) -> Result<CatalogEntry, AppError> {
        Ok(self.repo.unwant_entry(queue_slug_or_id, entry_id_or_query).await?)
    }

    pub async fn append_comparison(
        &self,
        scope_collection_id: Option<&str>,
        ordering: &[Vec<String>],
        ts: Option<DateTime<Utc>>,
    ) -> Result<ComparisonRecord, AppError> {
        Ok(self.repo.append_comparison(scope_collection_id, ordering, ts).await?)
    }

    pub async fn apply_batch(
        &self,
        batch: &CatalogBatchInput,
    ) -> Result<CatalogBatchResult, AppError> {
        Ok(self.repo.apply_batch(batch).await?)
    }

    pub async fn apply_batch_ndjson<R, F>(
        &self,
        reader: R,
        dry_run: bool,
        on_batch: F,
    ) -> Result<CatalogBatchStreamResult, AppError>
    where
        R: tokio::io::AsyncBufRead + Unpin,
        F: FnMut(usize, &CatalogBatchResult),
    {
        Ok(self.repo.apply_batch_ndjson(reader, dry_run, on_batch).await?)
    }

    pub async fn list_collection_generators(
        &self,
        enabled_only: bool,
    ) -> Result<Vec<CollectionGeneratorState>, AppError> {
        Ok(self.repo.list_collection_generators(enabled_only).await?)
    }

    pub async fn get_collection_generator(
        &self,
        slug_or_id: &str,
    ) -> Result<CollectionGeneratorState, AppError> {
        Ok(self.repo.get_collection_generator(slug_or_id).await?)
    }

    pub async fn set_collection_generator_enabled(
        &self,
        slug_or_id: &str,
        enabled: bool,
    ) -> Result<CollectionGeneratorState, AppError> {
        Ok(self.repo.set_collection_generator_enabled(slug_or_id, enabled).await?)
    }

    pub async fn update_collection_generator(
        &self,
        slug_or_id: &str,
        enabled: Option<bool>,
        explicit_entry_id: Option<&str>,
        explicit_drawn_at: Option<DateTime<Utc>>,
    ) -> Result<CollectionGeneratorState, AppError> {
        Ok(self
            .repo
            .update_collection_generator(slug_or_id, enabled, explicit_entry_id, explicit_drawn_at)
            .await?)
    }

    pub async fn remove_collection_generator(&self, slug_or_id: &str) -> Result<bool, AppError> {
        Ok(self.repo.remove_collection_generator(slug_or_id).await?)
    }

    pub async fn finish_active_generator_entry(
        &self,
        slug_or_id: &str,
        notes: Option<&str>,
    ) -> Result<(CatalogEntry, CollectionGeneratorState), AppError> {
        Ok(self.repo.finish_active_generator_entry(slug_or_id, notes).await?)
    }

    pub async fn abandon_active_generator_entry(
        &self,
        slug_or_id: &str,
        notes: Option<&str>,
    ) -> Result<(CatalogEntry, CollectionGeneratorState), AppError> {
        Ok(self.repo.abandon_active_generator_entry(slug_or_id, notes).await?)
    }
}
