// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use std::sync::Mutex;

use roche_core::{
    fetch_error::{detect_bot_challenge_provider, format_bot_challenge_message},
    http_body::{
        HeadEndScanner, HttpBodyError, decode_http_text_body_owned, decode_http_text_prefix,
        decode_xml_or_text_owned, looks_like_binary_payload,
    },
};

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiHttpHeader {
    pub name: String,
    pub value: String,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum FfiHttpBodyError {
    #[error("HTTP response body exceeded maximum allowed size of {max_bytes} bytes")]
    ResponseTooLarge { max_bytes: u64 },
    #[error("Unsupported HTTP Content-Encoding: {encoding}")]
    UnsupportedEncoding { encoding: String },
    #[error("{reason}")]
    InvalidCompressedStream { reason: String },
}

impl From<HttpBodyError> for FfiHttpBodyError {
    fn from(err: HttpBodyError) -> Self {
        match err {
            HttpBodyError::ResponseTooLarge { max_bytes } => {
                Self::ResponseTooLarge { max_bytes: u64::try_from(max_bytes).unwrap_or(u64::MAX) }
            }
            HttpBodyError::UnsupportedEncoding { encoding } => {
                Self::UnsupportedEncoding { encoding }
            }
            HttpBodyError::TooManyEncodings { .. }
            | HttpBodyError::InvalidCompressedStream { .. } => {
                Self::InvalidCompressedStream { reason: err.to_string() }
            }
        }
    }
}

fn clamp_max_bytes(max_bytes: u64) -> usize {
    usize::try_from(max_bytes).unwrap_or(usize::MAX)
}

/// Decodes raw XML, HTML, JSON, or plain-text HTTP body bytes into UTF-8 text.
#[uniffi::export]
#[must_use]
pub fn http_decode_text_bytes(bytes: Vec<u8>, content_type: Option<String>) -> String {
    decode_xml_or_text_owned(bytes, content_type.as_deref())
}

/// Decompresses an HTTP response body within `max_bytes` and decodes the result to UTF-8 text.
#[uniffi::export]
pub fn http_decode_text_body(
    wire_bytes: Vec<u8>,
    content_encoding: Option<String>,
    content_type: Option<String>,
    max_bytes: u64,
) -> Result<String, FfiHttpBodyError> {
    decode_http_text_body_owned(
        wire_bytes,
        content_encoding.as_deref(),
        content_type.as_deref(),
        clamp_max_bytes(max_bytes),
    )
    .map_err(FfiHttpBodyError::from)
}

/// Decompresses a potentially truncated HTTP response body prefix up to `max_bytes` and decodes
/// the result to UTF-8 text.
#[uniffi::export]
pub fn http_decode_text_prefix(
    wire_bytes: Vec<u8>,
    content_encoding: Option<String>,
    content_type: Option<String>,
    max_bytes: u64,
) -> Result<String, FfiHttpBodyError> {
    decode_http_text_prefix(
        &wire_bytes,
        content_encoding.as_deref(),
        content_type.as_deref(),
        clamp_max_bytes(max_bytes),
    )
    .map_err(FfiHttpBodyError::from)
}

/// Detects whether a non-2xx HTTP response carries an explicit anti-bot challenge header.
///
/// Recognizes Cloudflare (`cf-mitigated: challenge`), AWS WAF (`x-amzn-waf-action`), and
/// `DataDome` (`x-datadome: protected`), returning the normalized provider name if matched.
#[uniffi::export]
#[must_use]
pub fn http_detect_bot_challenge_provider(
    status_code: u16,
    headers: Vec<FfiHttpHeader>,
) -> Option<String> {
    detect_bot_challenge_provider(
        status_code,
        headers.iter().map(|h| (h.name.as_str(), h.value.as_str())),
    )
    .map(str::to_owned)
}

/// Formats a concise, user-actionable explanation for an upstream anti-bot challenge response.
#[uniffi::export]
#[must_use]
pub fn http_format_bot_challenge_message(provider: Option<String>) -> String {
    format_bot_challenge_message(provider.as_deref())
}

/// Returns `true` when `bytes` appears to be a non-text binary payload.
///
/// Matches known binary magic signatures (PDF within the first 1,024 bytes, raster images,
/// archives, audio/video containers, ELF, and `WebAssembly`) or any NUL byte within the first
/// 4 KiB outside likely `UTF-16` text.
#[uniffi::export]
#[must_use]
pub fn http_looks_like_binary_prefix(bytes: Vec<u8>) -> bool {
    looks_like_binary_payload(&bytes)
}

/// Incremental HTML `<head>` end scanner backed by [`HeadEndScanner`].
///
/// Stops at `</head>` (returning the byte offset immediately after `>`) or at an
/// implicit-head-closing `<body>` (returning the byte offset of `<`) across chunk boundaries.
/// Callers should close the handle promptly (e.g. via Kotlin `.use {}`) when scanning finishes.
#[derive(Debug, Default, uniffi::Object)]
pub struct FfiHtmlHeadEndScanner {
    inner: Mutex<HeadEndScanner>,
}

#[uniffi::export]
impl FfiHtmlHeadEndScanner {
    /// Creates a fresh incremental HTML `<head>` end scanner.
    #[uniffi::constructor]
    #[must_use]
    pub const fn new() -> Self {
        Self { inner: Mutex::new(HeadEndScanner::new()) }
    }

    /// Feeds the next consecutive chunk of bytes from an HTML stream.
    ///
    /// Returns `Some(offset)` (total stream bytes from the start of the stream) once `</head>` or
    /// `<body>` is reached, or `None` when more bytes are required.
    #[must_use]
    pub fn feed_chunk(&self, chunk: Vec<u8>) -> Option<u32> {
        let mut guard = self.inner.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        guard.feed(&chunk).map(|offset| u32::try_from(offset).unwrap_or(u32::MAX))
    }
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    /// Valid RFC 7932 Brotli encoding of:
    /// `\xEF\xBB\xBF<?xml version="1.0" encoding="utf-8"?><rss><title>Café — Brotli</title></rss>`
    const BROTLI_XML_WITH_BOM: &[u8] = &[
        0x1F, 0x52, 0x00, 0x00, 0x8D, 0xC3, 0x38, 0x46, 0x1C, 0x3F, 0xED, 0xC6, 0x54, 0xCA, 0xBD,
        0xBC, 0xEB, 0xC9, 0x72, 0xF9, 0x04, 0x52, 0x52, 0x6C, 0x36, 0x9B, 0x40, 0x2D, 0x42, 0x16,
        0x04, 0x8E, 0x71, 0xC0, 0x7E, 0x2D, 0x8B, 0x2F, 0xD7, 0x42, 0xA3, 0x0C, 0x3B, 0x60, 0xEB,
        0xF1, 0xD0, 0xE2, 0xF7, 0x90, 0x5F, 0x96, 0x14, 0x33, 0xB7, 0x90, 0x51, 0xA8, 0x22, 0x57,
        0x44, 0xED, 0x07, 0x35, 0x87, 0x65, 0x87, 0x9F, 0x0B, 0x94, 0x00,
    ];

    /// Valid RFC 7932 Brotli decompression bomb: 14 compressed bytes expand to 131,072 bytes of `'A'`.
    const BROTLI_BOMB_128K: &[u8] =
        &[0x5F, 0xFF, 0xFF, 0x81, 0x5F, 0x22, 0x28, 0x1E, 0x0B, 0x04, 0x72, 0xEF, 0x03, 0x00];

    #[test]
    fn ffi_http_decode_text_body_and_bytes() {
        let text = http_decode_text_body(
            BROTLI_XML_WITH_BOM.to_vec(),
            Some("br".to_owned()),
            Some("application/rss+xml".to_owned()),
            1024,
        )
        .unwrap();
        assert_eq!(
            text,
            r#"<?xml version="1.0" encoding="utf-8"?><rss><title>Café — Brotli</title></rss>"#
        );

        // Windows-1252 via Content-Type header
        let latin1 = b"Caf\xE9 \x97 Roche".to_vec();
        assert_eq!(
            http_decode_text_bytes(latin1, Some("text/plain; charset=ISO-8859-1".to_owned())),
            "Café — Roche"
        );

        // MIME-aware JSON & text/plain preserve UTF-8 and leading whitespace without HTML sniffing.
        let json = r#"{"snippet":"<meta charset='shift_jis'>","text":"Café — \"ok\""}"#;
        assert_eq!(
            http_decode_text_body(
                json.as_bytes().to_vec(),
                None,
                Some("application/json".to_owned()),
                1024
            )
            .unwrap(),
            json
        );
        let plain = "\n  indented\n<meta charset='latin1'>\nCafé";
        assert_eq!(
            http_decode_text_bytes(plain.as_bytes().to_vec(), Some("text/plain".to_owned())),
            plain
        );

        // Huge max_bytes (u64::MAX) is clamped safely without panicking.
        assert_eq!(
            http_decode_text_body(b"ok".to_vec(), Some("identity".to_owned()), None, u64::MAX)
                .unwrap(),
            "ok"
        );
    }

    #[test]
    fn ffi_http_error_mapping_covers_size_encoding_layers_and_corrupt_streams() {
        let too_large =
            http_decode_text_body(BROTLI_BOMB_128K.to_vec(), Some("br".to_owned()), None, 1024)
                .unwrap_err();
        assert!(matches!(too_large, FfiHttpBodyError::ResponseTooLarge { max_bytes: 1024 }));

        let unsupported = http_decode_text_body(
            b"abc".to_vec(),
            Some("bad\u{001b}[31m\nenc".to_owned()),
            None,
            1024,
        )
        .unwrap_err();
        assert!(matches!(
            unsupported,
            FfiHttpBodyError::UnsupportedEncoding { ref encoding } if encoding == "bad[31menc"
        ));

        let too_many = http_decode_text_body(
            b"abc".to_vec(),
            Some("gzip, gzip, gzip, gzip, gzip".to_owned()),
            None,
            1024,
        )
        .unwrap_err();
        assert!(matches!(
            too_many,
            FfiHttpBodyError::InvalidCompressedStream { ref reason } if reason.contains("Too many")
        ));

        let corrupt =
            http_decode_text_body(b"corrupt".to_vec(), Some("gzip".to_owned()), None, 1024)
                .unwrap_err();
        assert!(matches!(corrupt, FfiHttpBodyError::InvalidCompressedStream { .. }));

        // 0-byte compressed streams map cleanly to InvalidCompressedStream.
        for coding in ["gzip", "deflate", "br"] {
            let empty =
                http_decode_text_body(Vec::new(), Some(coding.to_owned()), None, 1024).unwrap_err();
            assert!(matches!(empty, FfiHttpBodyError::InvalidCompressedStream { .. }));
        }
    }

    #[test]
    fn ffi_http_bot_challenge_detection_and_message() {
        let provider = http_detect_bot_challenge_provider(
            403,
            vec![
                FfiHttpHeader { name: "server".to_owned(), value: "cloudflare".to_owned() },
                FfiHttpHeader { name: "cf-mitigated".to_owned(), value: "challenge".to_owned() },
            ],
        );
        assert_eq!(provider.as_deref(), Some("Cloudflare"));
        assert_eq!(
            http_format_bot_challenge_message(provider),
            "Blocked by Cloudflare anti-bot challenge. Open in browser or subscribe via RSS."
        );
        assert_eq!(
            http_detect_bot_challenge_provider(
                403,
                vec![FfiHttpHeader { name: "server".to_owned(), value: "cloudflare".to_owned() }],
            ),
            None
        );
    }

    #[test]
    fn ffi_http_decode_text_prefix_handles_truncated_brotli_bombs_and_errors() {
        // Truncated Brotli prefix decodes cleanly without failing on UnexpectedEof/EOF
        let trunc = http_decode_text_prefix(
            BROTLI_XML_WITH_BOM[..BROTLI_XML_WITH_BOM.len() - 10].to_vec(),
            Some("br".to_owned()),
            Some("application/xml".to_owned()),
            1024,
        )
        .unwrap();
        assert!(trunc.contains("<?xml"), "got: {trunc}");

        // Brotli bomb is capped at max_bytes instead of returning ResponseTooLarge
        let capped = http_decode_text_prefix(
            BROTLI_BOMB_128K.to_vec(),
            Some("br".to_owned()),
            Some("text/html".to_owned()),
            256,
        )
        .unwrap();
        assert_eq!(capped.len(), 256);

        // Unsupported encoding and corrupt stream still fail closed
        assert!(matches!(
            http_decode_text_prefix(b"abc".to_vec(), Some("zstd".to_owned()), None, 1024),
            Err(FfiHttpBodyError::UnsupportedEncoding { .. })
        ));
        assert!(matches!(
            http_decode_text_prefix(b"corrupt".to_vec(), Some("gzip".to_owned()), None, 1024),
            Err(FfiHttpBodyError::InvalidCompressedStream { .. })
        ));
    }

    #[test]
    fn ffi_http_binary_prefix_and_incremental_head_end_scanner() {
        assert!(http_looks_like_binary_prefix(b"\x89PNG\r\n\x1A\nIHDR".to_vec()));
        assert!(http_looks_like_binary_prefix(b"   %PDF-1.7".to_vec()));
        assert!(!http_looks_like_binary_prefix(
            b"<!doctype html><html><head></head></html>".to_vec()
        ));
        assert!(!http_looks_like_binary_prefix(vec![0xFF, 0xFE, b'<', 0, b'h', 0]));

        let html = concat!(
            "<html><head>",
            "<!-- </head> -->",
            r#"<script>const x = "</head>";</script>"#,
            r#"<meta property="og:image" content="a </head> b">"#,
            "</head><body>tail</body></html>",
        );
        let expected = u32::try_from(html.find("<body>").unwrap()).unwrap();
        let scanner = FfiHtmlHeadEndScanner::new();
        let mut found = None;
        for chunk in html.as_bytes().chunks(5) {
            if let Some(offset) = scanner.feed_chunk(chunk.to_vec()) {
                found = Some(offset);
                break;
            }
        }
        assert_eq!(found, Some(expected));
        assert_eq!(scanner.feed_chunk(b"more".to_vec()), Some(expected));

        // Implicit <body> cutoff when </head> is omitted.
        let body_only = b"<html><head><meta property='og:image' content='/a.jpg'><body>hi</body>";
        let expected_body =
            u32::try_from(std::str::from_utf8(body_only).unwrap().find("<body>").unwrap()).unwrap();
        let body_scanner = FfiHtmlHeadEndScanner::new();
        assert_eq!(body_scanner.feed_chunk(body_only.to_vec()), Some(expected_body));
    }
}
