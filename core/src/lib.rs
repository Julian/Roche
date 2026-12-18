#![cfg_attr(not(feature = "uniffi"), forbid(unsafe_code))]

pub mod boards;
pub mod classify;
pub mod crdt;
#[cfg(test)]
mod cross_stack_tests;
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

#[cfg(feature = "uniffi")]
uniffi::setup_scaffolding!();
