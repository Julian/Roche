use std::sync::Arc;

use axum::{extract::State, http::HeaderMap, response::Response};

use super::{
    error::{ApiError, ProblemPath},
    http_media::serve_media_stream,
};
use crate::service::RocheService;

pub(super) async fn media_get(
    State(service): State<Arc<RocheService>>,
    ProblemPath(id): ProblemPath<String>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    Ok(serve_media_stream(&service, &id, &headers).await?)
}
