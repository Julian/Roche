use super::{
    AppError, RebroadcastScanOptions, RebroadcastScanReport, RocheService,
    rebroadcast_scan::scan_rebroadcasts,
};
use crate::db::{LinkCandidateRow, RebroadcastLink};

pub struct RebroadcastService<'a> {
    pub(super) service: &'a RocheService,
}

fn require_non_empty_id<'a>(raw: &'a str, label: &str) -> Result<&'a str, AppError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(AppError::bad_request(format!("{label} ID must be non-empty")));
    }
    Ok(trimmed)
}

impl RebroadcastService<'_> {
    pub async fn scan(
        &self,
        opts: RebroadcastScanOptions,
    ) -> Result<RebroadcastScanReport, AppError> {
        let _permit = self.service.rebroadcast_scan_semaphore.try_acquire().map_err(|_| {
            AppError::Conflict("A rebroadcast scan is already in progress".to_owned())
        })?;
        Ok(scan_rebroadcasts(&self.service.db, opts).await?)
    }

    pub async fn link_entries(
        &self,
        entry_id: &str,
        target_entry_id: &str,
        has_updates: bool,
    ) -> Result<RebroadcastLink, AppError> {
        let a = require_non_empty_id(entry_id, "Entry")?;
        let b = require_non_empty_id(target_entry_id, "Target entry")?;
        Ok(self.service.db.rebroadcast().link_entries_manual(a, b, has_updates).await?)
    }

    pub async fn unlink_entry(&self, entry_id: &str) -> Result<(String, usize), AppError> {
        let id = require_non_empty_id(entry_id, "Entry")?;
        Ok(self.service.db.rebroadcast().unlink_entry_from_chain(id).await?)
    }

    pub async fn unlink_pair(
        &self,
        entry_id: &str,
        target_id: &str,
    ) -> Result<(String, bool), AppError> {
        let a = require_non_empty_id(entry_id, "Entry")?;
        let b = require_non_empty_id(target_id, "Target entry")?;
        Ok(self.service.db.rebroadcast().unlink_pair(a, b).await?)
    }

    pub async fn dismiss_standalone_cue(&self, entry_id: &str) -> Result<(String, bool), AppError> {
        let id = require_non_empty_id(entry_id, "Entry")?;
        Ok(self.service.db.rebroadcast().dismiss_standalone_cue(id).await?)
    }

    pub async fn search_candidates(
        &self,
        entry_id: &str,
        query: Option<&str>,
        limit: Option<usize>,
    ) -> Result<Vec<LinkCandidateRow>, AppError> {
        let id = require_non_empty_id(entry_id, "Entry")?;
        let cap = limit.unwrap_or(20).clamp(1, 50);
        Ok(self.service.db.rebroadcast().search_rebroadcast_candidates(id, query, cap).await?)
    }
}
