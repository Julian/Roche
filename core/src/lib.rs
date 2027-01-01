#![cfg_attr(not(feature = "uniffi"), forbid(unsafe_code))]

pub mod album_completion;
pub mod boards;
pub mod catalog_url;
pub mod classify;
pub mod crdt;
#[cfg(test)]
mod cross_stack_tests;
pub mod dearrow;
pub mod discography;
pub mod document_meta;
pub mod domain;
pub mod epub;
pub mod external_links;
pub mod feeds;
pub mod fetch_error;
pub mod found_in;
pub mod hlc;
pub mod hrw;
pub mod html;
pub mod html_escape;
pub mod http_body;
mod http_head;
pub mod identity;
pub mod identity_norm;
pub mod lounge;
pub mod math;
pub mod math_runs;
pub mod media_urls;
pub mod pdf_fonts;
pub mod ranking;
pub mod rebroadcast;
pub mod rebroadcast_match;
pub mod simulcast;
pub mod simulcast_match;
pub mod sort;
pub mod time;
pub mod url_guard;
pub mod xml_util;

pub use time::UtcDateTime;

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
    lower: |dt: UtcDateTime| dt.to_rfc3339_secs(),
    try_lift: |s: String| UtcDateTime::parse_rfc3339(&s).map_err(anyhow::Error::from),
});

#[cfg(test)]
mod utc_datetime_wire_tests {
    use super::*;

    #[test]
    fn to_rfc3339_secs_drops_subseconds_for_lexicographical_order() {
        let whole = UtcDateTime::parse_rfc3339("2026-01-01T00:00:00Z").expect("valid rfc3339");
        let subsec = UtcDateTime::parse_rfc3339("2026-01-01T00:00:00.500Z").expect("valid rfc3339");
        assert_eq!(whole.to_rfc3339_secs(), "2026-01-01T00:00:00Z");
        assert_eq!(subsec.to_rfc3339_secs(), "2026-01-01T00:00:00Z");
        assert!(whole.to_rfc3339_secs() <= subsec.to_rfc3339_secs());
        #[cfg(feature = "uniffi")]
        {
            let buf = <UtcDateTime as uniffi::Lower<crate::UniFfiTag>>::lower(subsec);
            let wire = <String as uniffi::Lift<crate::UniFfiTag>>::try_lift(buf)
                .expect("lowered UtcDateTime lifts as UTF-8 String");
            assert_eq!(wire, "2026-01-01T00:00:00Z");
        }
    }
}
