use std::sync::Arc;

use axum::{Json, extract::State};

use super::error::ApiError;
use crate::service::RocheService;

pub(super) async fn tags_list(
    State(service): State<Arc<RocheService>>,
) -> Result<Json<serde_json::Value>, ApiError> {
    let tags = service.db().tags().list().await?;
    Ok(Json(serde_json::json!({ "tags": tags })))
}
