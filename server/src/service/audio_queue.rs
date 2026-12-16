use std::collections::HashMap;

use roche_core::{
    domain::{AudioQueuePlacement, compute_remaining_duration_secs},
    math::render_inline_math_html,
};
use serde::{Deserialize, Serialize};

use super::{AppError, RocheService};
use crate::db::Item;

/// Summary payload returned by all `/api/v1/audio-queue*` endpoints.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub struct AudioQueueResponse {
    pub items: Vec<Item>,
    #[serde(default)]
    #[cfg_attr(test, ts(as = "Option<_>", optional))]
    pub title_html: HashMap<String, String>,
    pub total_count: usize,
    pub total_duration_secs: i64,
    pub remaining_duration_secs: i64,
}

impl AudioQueueResponse {
    #[must_use]
    pub fn from_items(items: Vec<Item>) -> Self {
        let mut total_duration_secs = 0_i64;
        let mut remaining_duration_secs = 0_i64;
        let mut title_html = HashMap::with_capacity(items.len());
        for item in &items {
            title_html.insert(item.id.clone(), render_inline_math_html(&item.title));
            if let Some(dur) = item.duration.filter(|&d| d > 0) {
                total_duration_secs = total_duration_secs.saturating_add(dur);
                remaining_duration_secs = remaining_duration_secs
                    .saturating_add(compute_remaining_duration_secs(Some(dur), item.read_progress));
            }
        }
        let total_count = items.len();
        Self { items, title_html, total_count, total_duration_secs, remaining_duration_secs }
    }
}

pub struct AudioQueueService<'a> {
    pub(super) service: &'a RocheService,
}

impl AudioQueueService<'_> {
    pub async fn list(&self) -> Result<AudioQueueResponse, AppError> {
        let items = self.service.db.audio_queue().list_audio_queue().await?;
        Ok(AudioQueueResponse::from_items(items))
    }

    pub async fn add_item(
        &self,
        entry_id: &str,
        placement: AudioQueuePlacement,
        active_entry_id: Option<&str>,
    ) -> Result<AudioQueueResponse, AppError> {
        let items = self
            .service
            .db
            .audio_queue()
            .add_to_audio_queue(entry_id, placement, active_entry_id)
            .await?;
        Ok(AudioQueueResponse::from_items(items))
    }

    pub async fn reorder(&self, entry_ids: &[String]) -> Result<AudioQueueResponse, AppError> {
        let items = self.service.db.audio_queue().reorder_audio_queue(entry_ids).await?;
        Ok(AudioQueueResponse::from_items(items))
    }

    pub async fn remove_item(&self, entry_id: &str) -> Result<AudioQueueResponse, AppError> {
        let items = self.service.db.audio_queue().remove_from_audio_queue(entry_id).await?;
        Ok(AudioQueueResponse::from_items(items))
    }

    pub async fn clear(&self) -> Result<AudioQueueResponse, AppError> {
        let items = self.service.db.audio_queue().clear_audio_queue().await?;
        Ok(AudioQueueResponse::from_items(items))
    }
}
