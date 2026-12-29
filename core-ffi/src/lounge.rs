// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `String`, `Option<String>`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::lounge::{
    ParsedLoungeBindState, ParsedLoungeScreen, ParsedLoungeTokenRefresh, ParsedYouTubeOembed,
    compute_resume_start_seconds, parse_availability_response, parse_get_screen_response,
    parse_lounge_bind_chunks, parse_lounge_token_batch_response, parse_pairing_code,
    parse_youtube_oembed_response, youtube_oembed_url,
};

#[uniffi::export]
#[must_use]
pub fn lounge_parse_pairing_code(raw: String) -> Option<String> {
    parse_pairing_code(&raw)
}

#[uniffi::export]
#[must_use]
pub fn lounge_compute_resume_start_seconds(
    read_progress: f64,
    duration_seconds: Option<i64>,
) -> f64 {
    compute_resume_start_seconds(read_progress, duration_seconds)
}

#[uniffi::export]
#[must_use]
pub fn lounge_parse_get_screen_response(body: String, now_ms: i64) -> Option<ParsedLoungeScreen> {
    parse_get_screen_response(&body, now_ms)
}

#[uniffi::export]
#[must_use]
pub fn lounge_parse_token_batch_response(
    body: String,
    expected_screen_id: Option<String>,
    now_ms: i64,
) -> Option<ParsedLoungeTokenRefresh> {
    parse_lounge_token_batch_response(&body, expected_screen_id.as_deref(), now_ms)
}

#[uniffi::export]
#[must_use]
pub fn lounge_parse_availability_response(
    body: String,
    expected_screen_id: Option<String>,
) -> bool {
    parse_availability_response(&body, expected_screen_id.as_deref())
}

#[uniffi::export]
#[must_use]
pub fn lounge_parse_bind_chunks(body: String) -> ParsedLoungeBindState {
    parse_lounge_bind_chunks(&body)
}

#[uniffi::export]
#[must_use]
pub fn lounge_youtube_oembed_url(video_id: String) -> Option<String> {
    youtube_oembed_url(&video_id)
}

#[uniffi::export]
#[must_use]
pub fn lounge_parse_youtube_oembed_response(body: String) -> Option<ParsedYouTubeOembed> {
    parse_youtube_oembed_response(&body)
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use roche_core::lounge::LoungePlayerStatus;

    use super::*;

    #[test]
    fn ffi_lounge_protocol_roundtrip() {
        assert_eq!(
            lounge_parse_pairing_code("123 456\u{00A0}789-012".to_owned()).as_deref(),
            Some("123456789012")
        );
        assert_eq!(lounge_parse_pairing_code("1234".to_owned()), None);

        assert!((lounge_compute_resume_start_seconds(0.5, Some(600)) - 300.0).abs() < 1e-6);
        assert!(lounge_compute_resume_start_seconds(0.0, Some(600)).abs() < 1e-9);

        let screen = lounge_parse_get_screen_response(
            r#"{"screen":{"screenId":"scr-1","loungeToken":"tok-1","name":"TV","expiration":1800000000000}}"#
                .to_owned(),
            1_000,
        )
        .unwrap();
        assert_eq!(screen.screen_id, "scr-1");
        assert_eq!(screen.name, "TV");

        let refreshed = lounge_parse_token_batch_response(
            r#"{"screens":[{"screenId":"scr-1","loungeToken":"tok-2","expiration":1900000000000}]}"#
                .to_owned(),
            Some("scr-1".to_owned()),
            1_000,
        )
        .unwrap();
        assert_eq!(refreshed.lounge_token, "tok-2");

        assert!(lounge_parse_availability_response(
            r#"{"screens":[{"screenId":"scr-1","status":"online"}]}"#.to_owned(),
            Some("scr-1".to_owned()),
        ));

        let chunk = r#"[[0,["c","SID_1","",8]],[1,["S","GS_1"]],[2,["nowPlaying",{"videoId":"dQw4w9WgXcQ","currentTime":"42.5","duration":"213.0","state":"1"}]],[3,["onVolumeChanged",{"volume":"65"}]]]"#;
        let state = lounge_parse_bind_chunks(format!("{}\n{chunk}", chunk.len()));
        assert_eq!(state.sid.as_deref(), Some("SID_1"));
        assert_eq!(state.gsessionid.as_deref(), Some("GS_1"));
        assert_eq!(state.video_id.as_deref(), Some("dQw4w9WgXcQ"));
        assert_eq!(state.player_status, Some(LoungePlayerStatus::Playing));
        assert_eq!(state.volume, Some(65));

        assert_eq!(
            lounge_youtube_oembed_url("dQw4w9WgXcQ".to_owned()).as_deref(),
            Some(
                "https://www.youtube.com/oembed?url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3DdQw4w9WgXcQ&format=json"
            )
        );
        let oembed = lounge_parse_youtube_oembed_response(
            r#"{"title":"Test Talk","author_name":"Channel Name"}"#.to_owned(),
        )
        .unwrap();
        assert_eq!(oembed.title, "Test Talk");
        assert_eq!(oembed.author_name.as_deref(), Some("Channel Name"));
    }
}
