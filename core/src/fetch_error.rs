use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::UtcDateTime;

/// Top-level `entries.metadata_json` key storing the last sanitized article fetch/extraction error.
pub const ENTRY_FETCH_ERROR_META_KEY: &str = "fetch_error";

const MAX_FETCH_ERROR_MESSAGE_CHARS: usize = 280;
const MAX_FETCH_ERROR_PROVIDER_CHARS: usize = 64;

/// Category of an upstream article fetch or extraction failure stored on an entry.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
#[serde(rename_all = "snake_case")]
pub enum ArticleFetchErrorKind {
    BotChallenge,
    HttpStatus,
    Timeout,
    Network,
    Unextractable,
}

/// Sanitized diagnostic record persisted inside `entries.metadata_json.fetch_error`.
///
/// Recorded when fetching or extracting a saved article's web page fails, so readers can explain
/// why an entry has no body text instead of showing a silent empty placeholder.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[cfg_attr(feature = "ts", derive(ts_rs::TS))]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct ArticleFetchError {
    pub kind: ArticleFetchErrorKind,
    pub message: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub status: Option<u16>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub provider: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[cfg_attr(feature = "ts", ts(optional = nullable))]
    pub at: Option<String>,
}

pub(crate) fn clean_single_line_text(raw: &str, max_chars: usize) -> Option<String> {
    let mut out = String::new();
    let mut prev_space = false;
    let mut count = 0usize;
    for ch in raw.chars() {
        if ch.is_control() {
            if matches!(ch, '\n' | '\r' | '\t') && !out.is_empty() && !prev_space {
                if count >= max_chars {
                    break;
                }
                out.push(' ');
                prev_space = true;
                count += 1;
            }
            continue;
        }
        if ch.is_whitespace() {
            if !out.is_empty() && !prev_space {
                if count >= max_chars {
                    break;
                }
                out.push(' ');
                prev_space = true;
                count += 1;
            }
            continue;
        }
        if count >= max_chars {
            break;
        }
        out.push(ch);
        prev_space = false;
        count += 1;
    }
    let trimmed = out.trim();
    (!trimmed.is_empty()).then(|| trimmed.to_owned())
}

impl ArticleFetchError {
    /// Returns a sanitized copy of this fetch error, or `None` when the message is empty.
    #[must_use]
    pub fn normalized(&self) -> Option<Self> {
        let message = clean_single_line_text(&self.message, MAX_FETCH_ERROR_MESSAGE_CHARS)?;
        let status = self.status.filter(|&code| (100..=599).contains(&code));
        let provider = self
            .provider
            .as_deref()
            .and_then(|p| clean_single_line_text(p, MAX_FETCH_ERROR_PROVIDER_CHARS));
        let at = self
            .at
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .and_then(|s| UtcDateTime::parse_rfc3339(s).ok())
            .map(UtcDateTime::to_rfc3339_secs);
        Some(Self { kind: self.kind, message, status, provider, at })
    }
}

/// Detects whether a non-2xx HTTP response is an anti-bot challenge interstitial based on
/// explicit CDN/WAF challenge response headers.
///
/// Only triggers when an explicit challenge header is present on an error status (`403`, `405`,
/// `429`, `503`), avoiding false positives on ordinary origin `403 Forbidden` responses.
#[must_use]
pub fn detect_bot_challenge_provider<'a, I>(status_code: u16, headers: I) -> Option<&'static str>
where
    I: IntoIterator<Item = (&'a str, &'a str)>,
{
    if !matches!(status_code, 403 | 405 | 429 | 503) {
        return None;
    }
    for (name, value) in headers {
        let lower_name = name.trim().to_ascii_lowercase();
        let lower_val = value.trim().to_ascii_lowercase();
        match lower_name.as_str() {
            "cf-mitigated" if lower_val.split(',').any(|token| token.trim() == "challenge") => {
                return Some("Cloudflare");
            }
            "x-amzn-waf-action"
                if lower_val
                    .split(',')
                    .any(|token| matches!(token.trim(), "challenge" | "captcha")) =>
            {
                return Some("AWS WAF");
            }
            "x-datadome" if lower_val.split(',').any(|token| token.trim() == "protected") => {
                return Some("DataDome");
            }
            _ => {}
        }
    }
    None
}

/// Formats a concise, user-actionable explanation for an upstream anti-bot challenge response.
#[must_use]
pub fn format_bot_challenge_message(provider: Option<&str>) -> String {
    provider.and_then(|p| clean_single_line_text(p, MAX_FETCH_ERROR_PROVIDER_CHARS)).map_or_else(
        || "Blocked by site anti-bot challenge. Open in browser or subscribe via RSS.".to_owned(),
        |p| format!("Blocked by {p} anti-bot challenge. Open in browser or subscribe via RSS."),
    )
}

/// Extracts and sanitizes `fetch_error` from a parsed `entries.metadata_json` JSON value.
#[must_use]
pub fn extract_fetch_error_from_value(meta: Option<&Value>) -> Option<ArticleFetchError> {
    let raw = meta?.as_object()?.get(ENTRY_FETCH_ERROR_META_KEY)?;
    let parsed: ArticleFetchError = serde_json::from_value(raw.clone()).ok()?;
    parsed.normalized()
}

/// Extracts and sanitizes `fetch_error` from a serialized `entries.metadata_json` string.
#[must_use]
pub fn extract_fetch_error_from_metadata_json(metadata_json: &str) -> Option<ArticleFetchError> {
    let val = serde_json::from_str::<Value>(metadata_json).ok()?;
    extract_fetch_error_from_value(Some(&val))
}

/// Inserts or replaces a sanitized `fetch_error` object inside `entries.metadata_json`,
/// preserving all unrelated metadata keys.
#[must_use]
pub fn set_fetch_error_in_metadata_json(metadata_json: &str, error: &ArticleFetchError) -> String {
    let Some(clean) = error.normalized() else {
        return clear_fetch_error_in_metadata_json(metadata_json).0;
    };
    let mut obj = serde_json::from_str::<Value>(metadata_json)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();
    if let Ok(val) = serde_json::to_value(&clean) {
        obj.insert(ENTRY_FETCH_ERROR_META_KEY.to_owned(), val);
    }
    Value::Object(obj).to_string()
}

/// Removes `fetch_error` from `entries.metadata_json`, returning `(updated_json, changed)`.
#[must_use]
pub fn clear_fetch_error_in_metadata_json(metadata_json: &str) -> (String, bool) {
    let Ok(mut val) = serde_json::from_str::<Value>(metadata_json) else {
        return (metadata_json.to_owned(), false);
    };
    let Some(obj) = val.as_object_mut() else {
        return (metadata_json.to_owned(), false);
    };
    if obj.remove(ENTRY_FETCH_ERROR_META_KEY).is_some() {
        (val.to_string(), true)
    } else {
        (metadata_json.to_owned(), false)
    }
}

/// Sanitizes `fetch_error` in place inside a mutable `entries.metadata_json` object, dropping
/// malformed or null entries while leaving unrelated keys untouched.
pub(crate) fn sanitize_entry_metadata_fetch_error(val: &mut Value) {
    let Some(obj) = val.as_object_mut() else {
        return;
    };
    let Some(raw) = obj.get(ENTRY_FETCH_ERROR_META_KEY) else {
        return;
    };
    match serde_json::from_value::<ArticleFetchError>(raw.clone())
        .ok()
        .and_then(|err| err.normalized())
        .and_then(|clean| serde_json::to_value(clean).ok())
    {
        Some(sanitized) => {
            obj.insert(ENTRY_FETCH_ERROR_META_KEY.to_owned(), sanitized);
        }
        None => {
            obj.remove(ENTRY_FETCH_ERROR_META_KEY);
        }
    }
}

#[cfg(test)]
#[expect(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn detect_bot_challenge_provider_recognizes_explicit_cdn_challenge_headers() {
        assert_eq!(
            detect_bot_challenge_provider(
                403,
                [("server", "cloudflare"), ("cf-mitigated", "challenge")]
            ),
            Some("Cloudflare")
        );
        assert_eq!(
            detect_bot_challenge_provider(503, [("CF-Mitigated", "other, Challenge")]),
            Some("Cloudflare")
        );
        assert_eq!(
            detect_bot_challenge_provider(405, [("x-amzn-waf-action", "captcha")]),
            Some("AWS WAF")
        );
        assert_eq!(
            detect_bot_challenge_provider(403, [("x-datadome", "protected")]),
            Some("DataDome")
        );
        // Ordinary origin 403 behind Cloudflare without `cf-mitigated: challenge` is NOT flagged.
        assert_eq!(detect_bot_challenge_provider(403, [("server", "cloudflare")]), None);
        // 200 OK never triggers challenge detection.
        assert_eq!(detect_bot_challenge_provider(200, [("cf-mitigated", "challenge")]), None);
    }

    #[test]
    fn fetch_error_round_trip_sanitization_and_clear_preserves_other_keys() {
        let raw_err = ArticleFetchError {
            kind: ArticleFetchErrorKind::BotChallenge,
            message: "  Blocked by Cloudflare\n\tanti-bot\x00 challenge.  ".to_owned(),
            status: Some(403),
            provider: Some(" Cloudflare ".to_owned()),
            at: Some("2026-12-21T07:30:00.500Z".to_owned()),
        };
        let meta = set_fetch_error_in_metadata_json(r#"{"want_notes":"read later"}"#, &raw_err);
        let parsed: Value = serde_json::from_str(&meta).unwrap();
        assert_eq!(parsed["want_notes"], "read later");

        let extracted = extract_fetch_error_from_metadata_json(&meta).unwrap();
        assert_eq!(extracted.kind, ArticleFetchErrorKind::BotChallenge);
        assert_eq!(extracted.message, "Blocked by Cloudflare anti-bot challenge.");
        assert_eq!(extracted.status, Some(403));
        assert_eq!(extracted.provider.as_deref(), Some("Cloudflare"));
        assert_eq!(extracted.at.as_deref(), Some("2026-12-21T07:30:00Z"));

        let (cleared, changed) = clear_fetch_error_in_metadata_json(&meta);
        assert!(changed);
        assert!(extract_fetch_error_from_metadata_json(&cleared).is_none());
        let cleared_val: Value = serde_json::from_str(&cleared).unwrap();
        assert_eq!(cleared_val["want_notes"], "read later");

        let (_, changed_again) = clear_fetch_error_in_metadata_json(&cleared);
        assert!(!changed_again);
    }

    #[test]
    fn sanitize_entry_metadata_fetch_error_drops_invalid_payloads() {
        let mut bad = serde_json::json!({
            "want_notes": "keep me",
            "fetch_error": { "kind": "bot_challenge", "message": "   " }
        });
        sanitize_entry_metadata_fetch_error(&mut bad);
        assert!(bad.get(ENTRY_FETCH_ERROR_META_KEY).is_none());
        assert_eq!(bad["want_notes"], "keep me");

        let mut bad_status_and_at = serde_json::json!({
            "fetch_error": {
                "kind": "http_status",
                "message": "Upstream server returned HTTP 403",
                "status": 999,
                "at": "not-a-timestamp"
            }
        });
        sanitize_entry_metadata_fetch_error(&mut bad_status_and_at);
        let cleaned = extract_fetch_error_from_value(Some(&bad_status_and_at)).unwrap();
        assert_eq!(cleaned.status, None);
        assert_eq!(cleaned.at, None);
    }
}
