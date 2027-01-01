pub mod code_highlight;
pub mod document;
pub mod http;
pub mod pdf_reflow;
mod process;
pub mod reader_html;
pub mod retry;

pub use http::{
    ConditionalTextResponse, HtmlHeadPrefix, HttpFetchError, SafeHttpClient, TextFetchError,
    TextFetcher,
};
pub use pdf_reflow::extract_reflowed_pdf_html;
pub use process::{BoundedCommandError, BoundedCommandOutput, run_bounded_command_output};
pub use reader_html::{
    estimate_html_reading_minutes, render_summary_paragraphs_html, sanitize_and_harden_reader_html,
    with_code_highlighter,
};
pub use retry::{retry_async, retry_with_delays};
pub use roche_core::{
    classify::{self, classify_url, is_valid_pdf_bytes, resolve_epub_url, resolve_pdf_url},
    html::{dom as html_dom, policy as html_policy},
    xml_util,
};
