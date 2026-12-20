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
/// as canonical RFC 3339 UTC strings (`YYYY-MM-DDTHH:MM:SS[.fff]Z`).
pub type UtcDateTime = chrono::DateTime<chrono::Utc>;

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
    lower: |dt: UtcDateTime| dt.to_rfc3339_opts(chrono::SecondsFormat::AutoSi, true),
    try_lift: |s: String| {
        chrono::DateTime::parse_from_rfc3339(&s)
            .map(|dt| dt.with_timezone(&chrono::Utc))
            .map_err(anyhow::Error::from)
    },
});
