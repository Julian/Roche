use thiserror::Error;

use crate::{db::DbError, util::url_guard::SsrfBlockedError};

/// Transport-agnostic application error returned by all `service::*` operations.
///
/// Normalizes `DbError`, `SsrfBlockedError`, and `sqlx` unique-constraint violations in one place
/// so `api::error::ApiError` can wrap [`AppError`] directly without re-downcasting inner error
/// chains or mirroring domain variants.
#[derive(Debug, Error)]
pub enum AppError {
    #[error("Bad request: {0}")]
    BadRequest(String),

    #[error("Forbidden: {0}")]
    Forbidden(String),

    #[error("Invalid bearer token: {0}")]
    TokenInvalid(String),

    #[error("Invalid pairing code: {0}")]
    PairingCodeInvalid(String),

    #[error("Pairing rate limited: {detail}")]
    PairingRateLimited { detail: String, retry_after_seconds: u64 },

    #[error("Not found: {0}")]
    NotFound(String),

    #[error("Conflict: {0}")]
    Conflict(String),

    #[error("Ambiguous lookup: {detail}")]
    AmbiguousLookup { detail: String, candidates: Vec<String> },

    #[error("Immutable collection: {0}")]
    ImmutableCollection(String),

    #[error("SSRF blocked: {0}")]
    SsrfBlocked(String),

    #[error("Payload too large: {detail}")]
    PayloadTooLarge { detail: String, max_bytes: Option<u64> },

    #[error("Upstream fetch failed: {0}")]
    BadGateway(String),

    #[error("Database error: {0}")]
    Database(sqlx::Error),

    #[error("Internal error: {0}")]
    Internal(anyhow::Error),
}

impl AppError {
    pub fn bad_request(message: impl Into<String>) -> Self {
        Self::BadRequest(message.into())
    }

    pub fn forbidden(message: impl Into<String>) -> Self {
        Self::Forbidden(message.into())
    }

    pub fn token_invalid(message: impl Into<String>) -> Self {
        Self::TokenInvalid(message.into())
    }

    pub fn pairing_code_invalid(message: impl Into<String>) -> Self {
        Self::PairingCodeInvalid(message.into())
    }

    pub fn pairing_rate_limited(detail: impl Into<String>, retry_after_seconds: u64) -> Self {
        Self::PairingRateLimited { detail: detail.into(), retry_after_seconds }
    }

    pub fn not_found(message: impl Into<String>) -> Self {
        Self::NotFound(message.into())
    }

    pub fn conflict(message: impl Into<String>) -> Self {
        Self::Conflict(message.into())
    }

    pub fn ambiguous_lookup(detail: impl Into<String>, candidates: Vec<String>) -> Self {
        Self::AmbiguousLookup { detail: detail.into(), candidates }
    }

    pub fn immutable_collection(message: impl Into<String>) -> Self {
        Self::ImmutableCollection(message.into())
    }

    pub fn ssrf_blocked(message: impl Into<String>) -> Self {
        Self::SsrfBlocked(message.into())
    }

    pub fn payload_too_large(detail: impl Into<String>) -> Self {
        Self::PayloadTooLarge { detail: detail.into(), max_bytes: None }
    }

    pub fn payload_too_large_with_limit(detail: impl Into<String>, max_bytes: u64) -> Self {
        Self::PayloadTooLarge { detail: detail.into(), max_bytes: Some(max_bytes) }
    }

    pub fn bad_gateway(message: impl Into<String>) -> Self {
        Self::BadGateway(message.into())
    }

    fn is_unique_sqlx_error(err: &sqlx::Error) -> bool {
        matches!(
            err,
            sqlx::Error::Database(db_err)
                if db_err.is_unique_violation()
                    || db_err.message().contains("UNIQUE constraint failed")
        )
    }

    fn from_db_error_ref(err: &DbError) -> Option<Self> {
        match err {
            DbError::Db(db_err) => {
                if Self::is_unique_sqlx_error(db_err) {
                    Some(Self::conflict(
                        "A resource with the same unique identifier already exists",
                    ))
                } else {
                    None
                }
            }
            DbError::NotFound(msg) => Some(Self::not_found(msg.clone())),
            DbError::Conflict(msg) => Some(Self::conflict(msg.clone())),
            DbError::AmbiguousLookup { candidates, .. } => {
                Some(Self::ambiguous_lookup(err.to_string(), candidates.clone()))
            }
            DbError::ImmutableCollection { .. } => {
                Some(Self::immutable_collection(err.to_string()))
            }
            DbError::InvalidInput(_) => Some(Self::bad_request(err.to_string())),
            DbError::Internal(_) => None,
        }
    }
}

impl From<sqlx::Error> for AppError {
    fn from(err: sqlx::Error) -> Self {
        if Self::is_unique_sqlx_error(&err) {
            Self::conflict("A resource with the same unique identifier already exists")
        } else {
            Self::Database(err)
        }
    }
}

impl From<DbError> for AppError {
    fn from(err: DbError) -> Self {
        match err {
            DbError::Db(db_err) => Self::from(db_err),
            DbError::NotFound(msg) => Self::not_found(msg),
            DbError::Conflict(msg) => Self::conflict(msg),
            DbError::AmbiguousLookup { ref candidates, .. } => {
                Self::ambiguous_lookup(err.to_string(), candidates.clone())
            }
            DbError::ImmutableCollection { .. } => Self::immutable_collection(err.to_string()),
            DbError::InvalidInput(_) => Self::bad_request(err.to_string()),
            DbError::Internal(msg) => Self::Internal(anyhow::anyhow!("{msg}")),
        }
    }
}

impl From<SsrfBlockedError> for AppError {
    fn from(err: SsrfBlockedError) -> Self {
        Self::ssrf_blocked(err.0)
    }
}

impl From<anyhow::Error> for AppError {
    fn from(err: anyhow::Error) -> Self {
        for cause in err.chain() {
            if let Some(ssrf) = cause.downcast_ref::<SsrfBlockedError>() {
                return Self::ssrf_blocked(ssrf.0.clone());
            }
            if let Some(db_err) = cause.downcast_ref::<DbError>()
                && let Some(mapped) = Self::from_db_error_ref(db_err)
            {
                return mapped;
            }
            if let Some(sqlx_err) = cause.downcast_ref::<sqlx::Error>()
                && Self::is_unique_sqlx_error(sqlx_err)
            {
                return Self::conflict("A resource with the same unique identifier already exists");
            }
        }
        Self::Internal(err)
    }
}
