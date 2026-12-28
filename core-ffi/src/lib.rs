pub mod boards;
pub mod dearrow;
pub mod documents;
pub mod feeds;
pub mod html;
pub mod http;
pub mod identity;
pub mod lounge;
pub mod math;
pub mod ranking;
pub mod rebroadcast;
pub mod simulcast;
pub mod sync;
pub mod urls;

use roche_core::UtcDateTime;

pub(crate) fn epoch_millis_to_utc(ms: i64) -> UtcDateTime {
    let fallback = if ms < 0 { UtcDateTime::MIN } else { UtcDateTime::MAX };
    UtcDateTime::from_unix_millis(ms).unwrap_or(fallback)
}

uniffi::setup_scaffolding!();
roche_core::uniffi_reexport_scaffolding!();
