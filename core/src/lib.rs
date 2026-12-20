#![cfg_attr(not(feature = "uniffi"), forbid(unsafe_code))]

pub mod boards;
pub mod classify;
pub mod crdt;
#[cfg(test)]
mod cross_stack_tests;
pub mod discography;
pub mod document_meta;
pub mod domain;
pub mod external_links;
pub mod feeds;
pub mod hlc;
pub mod hrw;
pub mod html;
pub mod html_escape;
pub mod http_body;
pub mod identity;
pub mod identity_norm;
pub mod lounge;
pub mod math;
pub mod math_runs;
pub mod media_urls;
pub mod pdf_fonts;
pub mod ranking;
pub mod url_guard;
pub mod xml_util;

/// Transparent alias for UTC timestamps so `UniFFI` custom-type macros can bind `DateTime<Utc>`
/// as canonical whole-second RFC 3339 UTC strings (`YYYY-MM-DDTHH:MM:SSZ`).
pub type UtcDateTime = chrono::DateTime<chrono::Utc>;

/// Formats a UTC timestamp into canonical whole-second RFC 3339 (`YYYY-MM-DDTHH:MM:SSZ`) so
/// SQLite ASCII lexicographical ordering stays monotonic across Rust and Android.
#[cfg(any(feature = "uniffi", test))]
#[must_use]
pub fn format_utc_datetime_secs(dt: UtcDateTime) -> String {
    dt.to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
}

#[cfg(feature = "uniffi")]
use url::Url;

#[cfg(feature = "uniffi")]
uniffi::setup_scaffolding!();

#[cfg(feature = "uniffi")]
uniffi::custom_type!(Url, String, {
    remote,
    lower: |u: Url| u.into(),
    try_lift: |s: String| Url::parse(&s).map_err(anyhow::Error::from),
});

#[cfg(feature = "uniffi")]
uniffi::custom_type!(UtcDateTime, String, {
    remote,
    lower: |dt: UtcDateTime| format_utc_datetime_secs(dt),
    try_lift: |s: String| {
        chrono::DateTime::parse_from_rfc3339(&s)
            .map(|dt| dt.with_timezone(&chrono::Utc))
            .map_err(anyhow::Error::from)
    },
});

#[cfg(test)]
mod utc_datetime_wire_tests {
    use super::*;

    #[test]
    fn format_utc_datetime_secs_drops_subseconds_for_lexicographical_order() {
        let whole = chrono::DateTime::parse_from_rfc3339("2026-01-01T00:00:00Z")
            .expect("valid rfc3339")
            .with_timezone(&chrono::Utc);
        let subsec = chrono::DateTime::parse_from_rfc3339("2026-01-01T00:00:00.500Z")
            .expect("valid rfc3339")
            .with_timezone(&chrono::Utc);
        assert_eq!(format_utc_datetime_secs(whole), "2026-01-01T00:00:00Z");
        assert_eq!(format_utc_datetime_secs(subsec), "2026-01-01T00:00:00Z");
        assert!(format_utc_datetime_secs(whole) <= format_utc_datetime_secs(subsec));
        #[cfg(feature = "uniffi")]
        {
            let buf = <UtcDateTime as uniffi::Lower<crate::UniFfiTag>>::lower(subsec);
            let wire = <String as uniffi::Lift<crate::UniFfiTag>>::try_lift(buf)
                .expect("lowered UtcDateTime lifts as UTF-8 String");
            assert_eq!(wire, "2026-01-01T00:00:00Z");
        }
    }
}
