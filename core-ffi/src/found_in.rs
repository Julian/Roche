// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::found_in::{
    FoundInSource, extract_found_in_from_metadata_json, is_self_reference,
    merge_found_in_into_metadata_json,
};

#[uniffi::export]
#[must_use]
pub fn found_in_extract_for_entry(metadata_json: String) -> Vec<FoundInSource> {
    extract_found_in_from_metadata_json(&metadata_json)
}

#[uniffi::export]
#[must_use]
pub fn found_in_merge_into_metadata(metadata_json: String, source: FoundInSource) -> String {
    merge_found_in_into_metadata_json(&metadata_json, &[source])
}

#[uniffi::export]
#[must_use]
pub fn found_in_is_self_reference(
    source: FoundInSource,
    target_entry_id: Option<String>,
    target_url: Option<String>,
) -> bool {
    is_self_reference(&source, target_entry_id.as_deref(), target_url.as_deref())
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn found_in_ffi_extract_merge_and_self_reference_round_trip() {
        let board_story = FoundInSource {
            entry_id: None,
            title: "Why Software Takes So Long".to_owned(),
            url: Some("https://example.com/software".to_owned()),
            source_name: Some("Hacker News".to_owned()),
            saved_at: Some("2026-12-28T16:25:00Z".to_owned()),
        };
        let promoted = FoundInSource {
            entry_id: Some("entry-1".to_owned()),
            title: "Why Software Takes So Long".to_owned(),
            url: Some("HTTPS://EXAMPLE.COM:443/software".to_owned()),
            source_name: None,
            saved_at: Some("2026-12-28T16:20:00Z".to_owned()),
        };

        let meta_1 = found_in_merge_into_metadata(
            r#"{"edited_hlc":"001780315200000-0001-peer-a"}"#.to_owned(),
            board_story.clone(),
        );
        let meta_2 = found_in_merge_into_metadata(meta_1, promoted.clone());
        let extracted = found_in_extract_for_entry(meta_2);
        assert_eq!(extracted.len(), 1);
        assert_eq!(extracted[0].entry_id.as_deref(), Some("entry-1"));
        assert_eq!(extracted[0].url.as_deref(), Some("https://example.com/software"));
        assert_eq!(extracted[0].source_name.as_deref(), Some("Hacker News"));
        assert_eq!(extracted[0].saved_at.as_deref(), Some("2026-12-28T16:20:00Z"));

        // Local PDF URL is dropped while retaining entry_id.
        let local_pdf = FoundInSource {
            entry_id: Some("pdf-entry-1".to_owned()),
            title: "Local PDF Paper".to_owned(),
            url: Some("localpdf://doc-1".to_owned()),
            source_name: None,
            saved_at: None,
        };
        let pdf_meta = found_in_merge_into_metadata(String::new(), local_pdf);
        let pdf_extracted = found_in_extract_for_entry(pdf_meta);
        assert_eq!(pdf_extracted.len(), 1);
        assert_eq!(pdf_extracted[0].entry_id.as_deref(), Some("pdf-entry-1"));
        assert_eq!(pdf_extracted[0].url, None);

        // Self-reference check by entry_id and URL match key (fallback only when an entry_id is absent).
        assert!(found_in_is_self_reference(
            promoted.clone(),
            Some("entry-1".to_owned()),
            Some("https://other.example.org/x".to_owned()),
        ));
        assert!(found_in_is_self_reference(
            promoted.clone(),
            None,
            Some("http://www.example.com/software/?utm_source=rss#top".to_owned()),
        ));
        assert!(found_in_is_self_reference(
            board_story,
            Some("entry-2".to_owned()),
            Some("http://www.example.com/software/?utm_source=rss#top".to_owned()),
        ));
        assert!(!found_in_is_self_reference(
            promoted.clone(),
            Some("entry-2".to_owned()),
            Some("http://www.example.com/software/?utm_source=rss#top".to_owned()),
        ));
        assert!(!found_in_is_self_reference(
            promoted,
            Some("entry-2".to_owned()),
            Some("https://example.com/different".to_owned()),
        ));
    }
}
