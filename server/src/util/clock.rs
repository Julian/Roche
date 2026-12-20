use roche_core::UtcDateTime;

/// Returns the current UTC timestamp truncated to milliseconds (`YYYY-MM-DDTHH:MM:SS.sss+00:00`).
#[must_use]
pub fn now_utc() -> UtcDateTime {
    UtcDateTime::now().trunc_millis()
}
