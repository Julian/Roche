use roche_core::domain::AudioQueuePlacement;

use super::{AppError, RocheService};
use crate::db::{AudioQueueError, AudioQueueResponse};

impl From<AudioQueueError> for AppError {
    fn from(err: AudioQueueError) -> Self {
        match err {
            AudioQueueError::NotFound(msg) => Self::not_found(format!("Entry not found: {msg}")),
            AudioQueueError::NotPlayable(msg)
            | AudioQueueError::ArchivedOrFinished(msg)
            | AudioQueueError::InvalidInput(msg) => Self::bad_request(msg),
            AudioQueueError::Database(e) => Self::Database(e),
        }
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
