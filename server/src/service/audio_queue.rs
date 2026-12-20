use roche_core::domain::AudioQueuePlacement;

use super::{AppError, RocheService};
use crate::db::Item;

pub struct AudioQueueService<'a> {
    pub(super) service: &'a RocheService,
}

impl AudioQueueService<'_> {
    pub async fn list(&self) -> Result<Vec<Item>, AppError> {
        Ok(self.service.db.audio_queue().list_audio_queue().await?)
    }

    pub async fn add_item(
        &self,
        entry_id: &str,
        placement: AudioQueuePlacement,
        active_entry_id: Option<&str>,
    ) -> Result<Vec<Item>, AppError> {
        Ok(self
            .service
            .db
            .audio_queue()
            .add_to_audio_queue(entry_id, placement, active_entry_id)
            .await?)
    }

    pub async fn reorder(&self, entry_ids: &[String]) -> Result<Vec<Item>, AppError> {
        Ok(self.service.db.audio_queue().reorder_audio_queue(entry_ids).await?)
    }

    pub async fn remove_item(&self, entry_id: &str) -> Result<Vec<Item>, AppError> {
        Ok(self.service.db.audio_queue().remove_from_audio_queue(entry_id).await?)
    }

    pub async fn clear(&self) -> Result<Vec<Item>, AppError> {
        Ok(self.service.db.audio_queue().clear_audio_queue().await?)
    }
}
