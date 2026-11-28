use thiserror::Error;

/// Unified structured error returned by all `db::*` repositories.
#[derive(Debug, Error)]
pub enum DbError {
    #[error("Database error: {0}")]
    Db(#[from] sqlx::Error),

    #[error("{0} not found")]
    NotFound(String),

    #[error("Ambiguous lookup for '{query}': matches {}", .candidates.join(", "))]
    AmbiguousLookup { query: String, candidates: Vec<String> },

    #[error("Cannot manually modify entries of {reason} collection '{title}'")]
    ImmutableCollection { title: String, reason: &'static str },

    #[error("Invalid input: {0}")]
    InvalidInput(String),

    #[error("Conflict: {0}")]
    Conflict(String),

    #[error("Internal database error: {0}")]
    Internal(String),
}

pub type DbResult<T> = std::result::Result<T, DbError>;
