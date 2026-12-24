// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use std::collections::HashMap;

use roche_core::dearrow::{
    DeArrowBranding, DeArrowPresentation, dearrow_branding_prefix_url, dearrow_hash_prefix,
    dearrow_thumbnail_url, extract_dearrow_video_id, format_dearrow_fallback_title,
    is_valid_dearrow_video_id, parse_dearrow_branding_prefix_response,
    resolve_dearrow_presentation,
};

#[uniffi::export]
#[must_use]
pub fn dearrow_is_valid_video_id(candidate: String) -> bool {
    is_valid_dearrow_video_id(&candidate)
}

#[uniffi::export]
#[must_use]
pub fn dearrow_extract_video_id(raw_url: String) -> Option<String> {
    extract_dearrow_video_id(&raw_url)
}

#[uniffi::export]
#[must_use]
pub fn dearrow_video_hash_prefix(video_id: String) -> Option<String> {
    dearrow_hash_prefix(&video_id)
}

#[uniffi::export]
#[must_use]
pub fn dearrow_prefix_api_url(prefix: String) -> Option<String> {
    dearrow_branding_prefix_url(&prefix).map(String::from)
}

#[uniffi::export]
#[must_use]
pub fn dearrow_build_thumbnail_url(video_id: String, timestamp: Option<f64>) -> Option<String> {
    dearrow_thumbnail_url(&video_id, timestamp)
}

#[uniffi::export]
#[must_use]
pub fn dearrow_parse_prefix_branding_json(
    json_body: String,
    expected_prefix: Option<String>,
) -> Option<HashMap<String, DeArrowBranding>> {
    parse_dearrow_branding_prefix_response(&json_body, expected_prefix.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn dearrow_format_fallback_title(raw_title: String) -> String {
    format_dearrow_fallback_title(&raw_title)
}

#[uniffi::export]
#[must_use]
pub fn dearrow_resolve_video_presentation(
    video_id: String,
    original_title: String,
    original_thumbnail_url: Option<String>,
    branding_loaded: bool,
    branding: Option<DeArrowBranding>,
    show_original: bool,
) -> DeArrowPresentation {
    resolve_dearrow_presentation(
        &video_id,
        &original_title,
        original_thumbnail_url.as_deref(),
        branding_loaded,
        branding.as_ref(),
        show_original,
    )
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn ffi_dearrow_roundtrip_and_resolution() {
        let vid = "dQw4w9WgXcQ".to_owned();
        assert!(dearrow_is_valid_video_id(vid.clone()));
        assert_eq!(
            dearrow_extract_video_id("https://youtu.be/dQw4w9WgXcQ?t=42".to_owned()),
            Some(vid.clone())
        );
        let prefix = dearrow_video_hash_prefix(vid.clone()).unwrap();
        assert_eq!(
            dearrow_prefix_api_url(prefix.clone()).unwrap(),
            format!("https://sponsor.ajay.app/api/branding/{prefix}")
        );
        let json = format!(
            r#"{{"{vid}": {{"titles": [{{"title": "Clean Video Title", "original": false, "votes": 2, "locked": false}}], "thumbnails": [{{"timestamp": 42.5, "original": false, "votes": 3, "locked": false}}]}}}}"#
        );
        let map = dearrow_parse_prefix_branding_json(json, Some(prefix)).unwrap();
        let branding = map.get(&vid).cloned().unwrap();
        assert!(dearrow_parse_prefix_branding_json("<html>502</html>".to_owned(), None).is_none());
        assert!(
            dearrow_parse_prefix_branding_json("{}".to_owned(), Some("zzzz".to_owned())).is_none()
        );
        let resolved = dearrow_resolve_video_presentation(
            vid,
            "SHOCKING TITLE!!!".to_owned(),
            Some("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg".to_owned()),
            true,
            Some(branding),
            false,
        );
        assert_eq!(resolved.display_title, "Clean Video Title");
        assert_eq!(
            resolved.primary_thumbnail_url.as_deref(),
            Some(
                "https://dearrow-thumb.ajay.app/api/v1/getThumbnail?videoID=dQw4w9WgXcQ&time=42.5"
            )
        );
        assert!(resolved.has_override);
        assert_eq!(
            dearrow_format_fallback_title("WHY RUST IS FAST!!!".to_owned()),
            "Why Rust Is Fast"
        );
    }
}
