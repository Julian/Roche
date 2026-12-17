// UniFFI `#[uniffi::export]` requires concrete owned types (e.g. `Vec`, `String`).
#![allow(clippy::needless_pass_by_value)]

use roche_core::http_body::{
    HttpBodyError, decode_http_text_body_owned, decode_xml_or_text_owned,
    decompress_http_body_owned,
};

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

/// Decompresses an HTTP response body according to `content_encoding` while enforcing `max_bytes`.
#[uniffi::export]
pub fn http_decompress_body(
    wire_bytes: Vec<u8>,
    content_encoding: Option<String>,
    max_bytes: u64,
) -> Result<Vec<u8>, FfiHttpBodyError> {
    decompress_http_body_owned(wire_bytes, content_encoding.as_deref(), clamp_max_bytes(max_bytes))
        .map_err(FfiHttpBodyError::from)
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
    fn ffi_http_decompress_and_decode_text_body() {
        let decompressed =
            http_decompress_body(BROTLI_XML_WITH_BOM.to_vec(), Some("br".to_owned()), 1024)
                .unwrap();
        assert!(decompressed.starts_with(&[0xEF, 0xBB, 0xBF]));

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
            http_decompress_body(b"ok".to_vec(), Some("identity".to_owned()), u64::MAX).unwrap(),
            b"ok"
        );
    }

    #[test]
    fn ffi_http_error_mapping_covers_size_encoding_layers_and_corrupt_streams() {
        let too_large =
            http_decompress_body(BROTLI_BOMB_128K.to_vec(), Some("br".to_owned()), 1024)
                .unwrap_err();
        assert!(matches!(too_large, FfiHttpBodyError::ResponseTooLarge { max_bytes: 1024 }));

        let unsupported =
            http_decompress_body(b"abc".to_vec(), Some("bad\u{001b}[31m\nenc".to_owned()), 1024)
                .unwrap_err();
        assert!(matches!(
            unsupported,
            FfiHttpBodyError::UnsupportedEncoding { ref encoding } if encoding == "bad[31menc"
        ));

        let too_many = http_decompress_body(
            b"abc".to_vec(),
            Some("gzip, gzip, gzip, gzip, gzip".to_owned()),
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
                http_decompress_body(Vec::new(), Some(coding.to_owned()), 1024).unwrap_err();
            assert!(matches!(empty, FfiHttpBodyError::InvalidCompressedStream { .. }));
        }
    }
}
