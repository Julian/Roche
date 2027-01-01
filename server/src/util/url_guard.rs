pub use roche_core::url_guard::{
    SsrfBlockedError, bracket_ipv6_host, decode_percent_utf8, is_global_resolved_ip,
    parse_public_url, sanitize_public_http_href, validate_public_url,
};

/// Sanitizes an upstream fetch/parse error before returning it to HTTP clients or persisting it
/// in `feeds.last_error`, preventing internal DNS IP oracle leaks from `SafeDnsResolver` or
/// `reqwest` socket errors while leaving full details in server `tracing` logs.
#[must_use]
pub fn sanitize_upstream_error(err: &anyhow::Error) -> String {
    // Check the entire error chain for `SafeDnsResolver` `PermissionDenied` rejections first,
    // because `reqwest::Error` wraps DNS failures as inner causes that would otherwise be
    // classified as generic `is_connect()` errors.
    for cause in err.chain() {
        if let Some(io_err) = cause.downcast_ref::<std::io::Error>()
            && io_err.kind() == std::io::ErrorKind::PermissionDenied
        {
            return "Upstream host resolved to a disallowed network address".to_owned();
        }
    }
    for cause in err.chain() {
        if let Some(fetch_err) = cause.downcast_ref::<crate::content::HttpFetchError>() {
            match fetch_err {
                crate::content::HttpFetchError::OfflineModeBlocked { .. } => {
                    return "Outbound HTTP request blocked in offline mode".to_owned();
                }
                crate::content::HttpFetchError::DisallowedContentType { .. } => {
                    return "Upstream server returned an unsupported content type".to_owned();
                }
                crate::content::HttpFetchError::InvalidPdfMagic { .. } => {
                    return "Upstream response is not a valid PDF document".to_owned();
                }
                crate::content::HttpFetchError::InvalidEpubMagic { .. } => {
                    return "Upstream response is not a valid EPUB archive".to_owned();
                }
                crate::content::HttpFetchError::BinaryHtmlResponse { .. } => {
                    return "Upstream response is binary, not HTML".to_owned();
                }
                crate::content::HttpFetchError::UnsupportedContentEncoding { encoding } => {
                    return format!("Unsupported HTTP Content-Encoding: {encoding}");
                }
                crate::content::HttpFetchError::DecompressionFailed { .. } => {
                    return "Upstream response decompression or decoding failed".to_owned();
                }
                crate::content::HttpFetchError::BotChallenge { provider, .. } => {
                    return roche_core::fetch_error::format_bot_challenge_message(
                        provider.as_deref(),
                    );
                }
                crate::content::HttpFetchError::HttpStatus { status } => {
                    return format!("Upstream server returned HTTP {}", status.as_u16());
                }
                crate::content::HttpFetchError::ContentLengthExceeded { .. }
                | crate::content::HttpFetchError::BodyLimitExceeded { .. } => {
                    return "Upstream response exceeded maximum allowed size".to_owned();
                }
                crate::content::HttpFetchError::InvalidHeader { .. } => {
                    return "Invalid outbound HTTP request header".to_owned();
                }
                crate::content::HttpFetchError::RedirectFailed { .. } => {
                    return "Upstream redirect blocked or exceeded redirect limit".to_owned();
                }
                crate::content::HttpFetchError::TimedOut => {
                    return "Upstream request timed out".to_owned();
                }
                crate::content::HttpFetchError::BlockedUrl(_)
                | crate::content::HttpFetchError::Transport(_) => {}
            }
        }
        if let Some(ssrf) = cause.downcast_ref::<SsrfBlockedError>() {
            return ssrf.0.clone();
        }
        if let Some(req_err) = cause.downcast_ref::<reqwest::Error>() {
            if req_err.is_timeout() {
                return "Upstream request timed out".to_owned();
            }
            if let Some(status) = req_err.status() {
                return format!("Upstream server returned HTTP {}", status.as_u16());
            }
            if req_err.is_redirect() {
                return "Upstream redirect blocked or exceeded redirect limit".to_owned();
            }
            if req_err.is_connect() {
                return "Unable to connect to upstream host".to_owned();
            }
            if req_err.is_decode() {
                return "Upstream response decompression or decoding failed".to_owned();
            }
            return "Upstream HTTP request failed".to_owned();
        }
    }
    let rendered = err.to_string();
    if rendered.contains("disallowed IP address") {
        return "Upstream host resolved to a disallowed network address".to_owned();
    }
    rendered
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_sanitize_upstream_error_scrubs_resolved_internal_ips() {
        let io_err = std::io::Error::new(
            std::io::ErrorKind::PermissionDenied,
            "Host 'rebind.example' resolved to disallowed IP address 100.64.0.42",
        );
        let err = anyhow::Error::new(io_err).context("GET https://rebind.example/feed");
        let safe = sanitize_upstream_error(&err);
        assert!(!safe.contains("100.64.0.42"));
        assert!(safe.contains("disallowed network address"));
    }

    #[test]
    fn test_sanitize_upstream_error_scrubs_offline_blocked_url_query_secrets() {
        let offline_err = crate::content::HttpFetchError::OfflineModeBlocked {
            url: "https://www.youtube.com/api/lounge/bc/bind?loungeIdToken=TOPSECRET&SID=S123&gsessionid=G456"
                .to_owned(),
        };
        let safe = sanitize_upstream_error(&anyhow::Error::from(offline_err));
        assert_eq!(safe, "Outbound HTTP request blocked in offline mode");
        assert!(!safe.contains("TOPSECRET"));
        assert!(!safe.contains("S123"));
        assert!(!safe.contains("G456"));
    }

    #[test]
    fn test_sanitize_upstream_error_scrubs_http_fetch_urls_headers_and_codec_details() {
        let secret_url = "https://feeds.example.com/private?token=SECRET_TOKEN_123&key=K999";

        let disallowed_ct = crate::content::HttpFetchError::DisallowedContentType {
            url: secret_url.to_owned(),
            mime: "application/x-evil-raw-header".to_owned(),
        };
        let safe_ct = sanitize_upstream_error(&anyhow::Error::from(disallowed_ct));
        assert_eq!(safe_ct, "Upstream server returned an unsupported content type");
        assert!(!safe_ct.contains("SECRET_TOKEN_123"));
        assert!(!safe_ct.contains("x-evil-raw-header"));

        let invalid_pdf =
            crate::content::HttpFetchError::InvalidPdfMagic { url: secret_url.to_owned() };
        let safe_pdf = sanitize_upstream_error(&anyhow::Error::from(invalid_pdf));
        assert_eq!(safe_pdf, "Upstream response is not a valid PDF document");
        assert!(!safe_pdf.contains("SECRET_TOKEN_123"));

        let binary_html =
            crate::content::HttpFetchError::BinaryHtmlResponse { url: secret_url.to_owned() };
        let safe_html = sanitize_upstream_error(&anyhow::Error::from(binary_html));
        assert_eq!(safe_html, "Upstream response is binary, not HTML");
        assert!(!safe_html.contains("SECRET_TOKEN_123"));

        let unsupported_enc = crate::content::HttpFetchError::UnsupportedContentEncoding {
            encoding: "zstd".to_owned(),
        };
        assert_eq!(
            sanitize_upstream_error(&anyhow::Error::from(unsupported_enc)),
            "Unsupported HTTP Content-Encoding: zstd"
        );

        let decomp_failed = crate::content::HttpFetchError::DecompressionFailed {
            reason: "corrupt deflate block at byte 42 from internal decoder".to_owned(),
        };
        let safe_decomp = sanitize_upstream_error(&anyhow::Error::from(decomp_failed));
        assert_eq!(safe_decomp, "Upstream response decompression or decoding failed");
        assert!(!safe_decomp.contains("byte 42"));

        let wrapped_status = anyhow::Error::from(crate::content::HttpFetchError::HttpStatus {
            status: reqwest::StatusCode::FORBIDDEN,
        })
        .context(format!("GET {secret_url}"));
        let safe_status = sanitize_upstream_error(&wrapped_status);
        assert_eq!(safe_status, "Upstream server returned HTTP 403");
        assert!(!safe_status.contains("SECRET_TOKEN_123"));

        let wrapped_size = anyhow::Error::from(crate::content::HttpFetchError::BodyLimitExceeded {
            max_bytes: 1024,
        })
        .context(format!("GET {secret_url}"));
        let safe_size = sanitize_upstream_error(&wrapped_size);
        assert_eq!(safe_size, "Upstream response exceeded maximum allowed size");
        assert!(!safe_size.contains("SECRET_TOKEN_123"));
    }
}
