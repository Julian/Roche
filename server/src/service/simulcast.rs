use roche_core::simulcast::{EntryLinkOrigin, FeedLinkOrigin};

use super::{
    AppError, FeedLinkSuggestionView, RocheService, SimulcastScanOptions, SimulcastScanReport,
    simulcast_scan::{list_feed_link_suggestions, match_entries_for_feed_pair, scan_simulcasts},
};
use crate::db::{
    FeedLinkView, LinkCandidateRow, LinkEntriesOutcome, LinkedEntrySummary, SplitEntryOutcome,
};

pub struct SimulcastService<'a> {
    pub(super) service: &'a RocheService,
}

impl SimulcastService<'_> {
    pub async fn link_entries(
        &self,
        entry_id: &str,
        target_entry_id: &str,
    ) -> Result<LinkEntriesOutcome, AppError> {
        let a = entry_id.trim();
        let b = target_entry_id.trim();
        if a.is_empty() || b.is_empty() {
            return Err(AppError::bad_request("Entry IDs must be non-empty"));
        }
        Ok(self.service.db.simulcast().link_entries(a, b, EntryLinkOrigin::Manual, None).await?)
    }

    pub async fn unlink_entry_pair(
        &self,
        entry_id: &str,
        target_entry_id: &str,
    ) -> Result<String, AppError> {
        let a = entry_id.trim();
        let b = target_entry_id.trim();
        if a.is_empty() || b.is_empty() {
            return Err(AppError::bad_request("Entry IDs must be non-empty"));
        }
        Ok(self.service.db.simulcast().unlink_entry_pair(a, b).await?)
    }

    pub async fn split_entry(&self, entry_id: &str) -> Result<SplitEntryOutcome, AppError> {
        let trimmed = entry_id.trim();
        if trimmed.is_empty() {
            return Err(AppError::bad_request("Entry ID must be non-empty"));
        }
        Ok(self.service.db.simulcast().split_entry_from_group(trimmed).await?)
    }

    pub async fn list_linked_entries(
        &self,
        entry_id: &str,
    ) -> Result<Vec<LinkedEntrySummary>, AppError> {
        Ok(self.service.db.simulcast().list_linked_entries(entry_id).await?)
    }

    pub async fn search_link_candidates(
        &self,
        entry_id: &str,
        query: Option<&str>,
        limit: Option<usize>,
    ) -> Result<Vec<LinkCandidateRow>, AppError> {
        let cap = limit.unwrap_or(20).clamp(1, 50);
        Ok(self.service.db.simulcast().search_link_candidates(entry_id, query, cap).await?)
    }

    pub async fn list_feed_links(&self) -> Result<Vec<FeedLinkView>, AppError> {
        Ok(self.service.db.simulcast().list_feed_links().await?)
    }

    pub async fn list_feed_link_suggestions(
        &self,
    ) -> Result<Vec<FeedLinkSuggestionView>, AppError> {
        Ok(list_feed_link_suggestions(&self.service.db).await?)
    }

    pub async fn scan(&self, opts: SimulcastScanOptions) -> Result<SimulcastScanReport, AppError> {
        let _permit = self.service.simulcast_scan_semaphore.try_acquire().map_err(|_| {
            AppError::Conflict("A simulcast scan is already in progress".to_owned())
        })?;
        Ok(scan_simulcasts(&self.service.db, opts).await?)
    }

    pub async fn create_feed_link(
        &self,
        first_feed_id: &str,
        second_feed_id: &str,
        static_video_feed_id: Option<&str>,
    ) -> Result<FeedLinkView, AppError> {
        let first = first_feed_id.trim();
        let second = second_feed_id.trim();
        if first.is_empty() || second.is_empty() {
            return Err(AppError::bad_request("Feed IDs must be non-empty"));
        }
        let mut view = self
            .service
            .db
            .simulcast()
            .link_feeds(first, second, FeedLinkOrigin::Manual, static_video_feed_id)
            .await?;
        let matched =
            match match_entries_for_feed_pair(&self.service.db, &view.feed_a_id, &view.feed_b_id)
                .await
            {
                Ok(count) => count,
                Err(err) => {
                    tracing::warn!(
                        feed_a_id = %view.feed_a_id,
                        feed_b_id = %view.feed_b_id,
                        error = %err,
                        "Failed to run initial Tier-2 simulcast matching for newly linked feed pair"
                    );
                    0
                }
            };
        view.newly_linked_entries = Some(matched);
        Ok(view)
    }

    pub async fn update_feed_link(
        &self,
        first_feed_id: &str,
        second_feed_id: &str,
        static_video_feed_id: Option<&str>,
    ) -> Result<FeedLinkView, AppError> {
        let first = first_feed_id.trim();
        let second = second_feed_id.trim();
        if first.is_empty() || second.is_empty() {
            return Err(AppError::bad_request("Feed IDs must be non-empty"));
        }
        Ok(self
            .service
            .db
            .simulcast()
            .update_feed_link(first, second, static_video_feed_id)
            .await?)
    }

    pub async fn delete_feed_link(
        &self,
        first_feed_id: &str,
        second_feed_id: &str,
    ) -> Result<(), AppError> {
        let first = first_feed_id.trim();
        let second = second_feed_id.trim();
        if first.is_empty() || second.is_empty() {
            return Err(AppError::bad_request("Feed IDs must be non-empty"));
        }
        let _ = self.service.db.simulcast().unlink_feeds(first, second).await?;
        Ok(())
    }

    pub async fn is_feed_marked_static_video_for_group(
        &self,
        feed_id: &str,
        linked_feed_ids: &[String],
    ) -> Result<bool, AppError> {
        Ok(self
            .service
            .db
            .simulcast()
            .is_feed_marked_static_video_for_group(feed_id, linked_feed_ids)
            .await?)
    }
}
