use std::sync::Arc;

use axum::{Json, extract::State};
use serde::Serialize;

use super::error::ApiError;
use crate::{db::Tag, service::RocheService};

#[derive(Debug, Serialize)]
#[cfg_attr(test, derive(ts_rs::TS))]
pub(super) struct TagsListResponse {
    #[cfg_attr(test, ts(as = "Vec<Tag>"))]
    tags: Arc<Vec<Tag>>,
}

pub(super) async fn tags_list(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<TagsListResponse>, ApiError> {
    let tags = service.db().tags().list_shared().await?;
    Ok(Json(TagsListResponse { tags }))
}
