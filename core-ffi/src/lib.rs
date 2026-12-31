pub mod boards;
pub mod dearrow;
pub mod documents;
pub mod epub;
pub mod feeds;
pub mod found_in;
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

use std::cmp::Ordering;

use roche_core::UtcDateTime;

pub(crate) fn epoch_millis_to_utc(ms: i64) -> UtcDateTime {
    let fallback = if ms < 0 { UtcDateTime::MIN } else { UtcDateTime::MAX };
    UtcDateTime::from_unix_millis(ms).unwrap_or(fallback)
}

pub(crate) const fn ordering_to_i32(ord: Ordering) -> i32 {
    match ord {
        Ordering::Less => -1,
        Ordering::Equal => 0,
        Ordering::Greater => 1,
    }
}

uniffi::setup_scaffolding!();
roche_core::uniffi_reexport_scaffolding!();
