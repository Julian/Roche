use std::sync::Arc;

use axum::{Json, extract::State};
use serde::Serialize;

use super::error::ApiError;
use crate::{db::Tag, service::RocheService};

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct TagsListResponse {
    tags: Vec<Tag>,
}

pub(super) async fn tags_list(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<TagsListResponse>, ApiError> {
    let tags = service.db().tags().list().await?;
    Ok(Json(TagsListResponse { tags }))
}
