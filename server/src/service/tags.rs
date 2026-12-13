use super::{AppError, RocheService};
use crate::db::Tag;

pub struct TagService<'a> {
    pub(super) service: &'a RocheService,
}

impl TagService<'_> {
    pub async fn list(&self) -> Result<Vec<Tag>, AppError> {
        Ok(self.service.db.tags().list().await?)
    }

    pub async fn get(&self, id: &str) -> Result<Tag, AppError> {
        self.service.db.tags().get(id).await?.ok_or_else(|| AppError::not_found("Tag not found"))
    }
}
